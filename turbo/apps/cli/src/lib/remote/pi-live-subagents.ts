import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import {
  open,
  readFile,
  readdir,
  stat,
  type FileHandle,
} from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { normalizeSubagentLabel } from "../pi-subagents";

const ID_PATTERN = /^[1-9]\d*$/u;
const MAX_AGENTS = 32;
const MAX_RESULT_CHARS = 512;
const MAX_LINE_BYTES = 16 * 1024 * 1024;
const DEFAULT_POLL_MS = 250;

export type LiveSubagents = NonNullable<LiveRunDiagnostics["subagents"]>;
type LiveSubagent = LiveSubagents[number];
type SubagentStatus = LiveSubagent["status"];
type SubagentActivity = NonNullable<LiveSubagent["activity"]>;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function hasErrorCode(error: unknown, code: string): boolean {
  return isRecord(error) && error.code === code;
}

function mapToolActivity(toolName: string): SubagentActivity {
  switch (toolName) {
    case "bash":
    case "powershell": {
      return "command";
    }
    case "edit":
    case "write": {
      return "editing";
    }
    case "read":
    case "grep":
    case "find":
    case "ls": {
      return "search";
    }
    default: {
      return "tool";
    }
  }
}

function parseSubagentIndex(dirName: string): number | undefined {
  if (!ID_PATTERN.test(dirName)) return undefined;
  const numeric = BigInt(dirName) - 1n;
  if (numeric < 0n || numeric > BigInt(Number.MAX_SAFE_INTEGER)) {
    return undefined;
  }
  return Number(numeric);
}

// Only the final assistant text is eligible for the separate Pi control feed.
function finalText(content: unknown): string | undefined {
  if (!Array.isArray(content)) return undefined;
  const visible: string[] = [];
  for (const block of content) {
    if (
      !isRecord(block) ||
      block.type !== "text" ||
      typeof block.text !== "string"
    )
      continue;
    const text = block.text.trim();
    if (!text) continue;
    if (visible.length) visible.push(" ");
    for (const char of text) {
      if (visible.length >= MAX_RESULT_CHARS) {
        return visible.slice(0, MAX_RESULT_CHARS - 1).join("") + "…";
      }
      visible.push(char);
    }
  }
  return visible.join("") || undefined;
}

class TrackedSubagent {
  readonly id: number;
  readonly directory: string;
  readonly startedAt: number;
  name: string | null = null;
  task: string | null = null;
  metadataLoaded = false;
  status: SubagentStatus = "running";
  finishedElapsed?: number;
  sawAgentStart = false;
  lastAssistantStopReason?: string;
  private answer?: string;

  streamActivity: SubagentActivity | null = null;
  readonly activeTools = new Map<string, SubagentActivity>();
  stdout?: FileHandle;
  stdoutClosed = false;
  private readonly decoder = new TextDecoder();
  private tail = "";
  private discardingOversizedLine = false;

  constructor(id: number, directory: string, now: number) {
    this.id = id;
    this.directory = directory;
    this.startedAt = now;
  }

  result(): string | undefined {
    if (this.status === "failed") return "Subagent failed.";
    return this.status === "completed" ? this.answer : undefined;
  }

  activity(): SubagentActivity | null {
    if (this.status !== "running") return null;
    let latestTool: SubagentActivity | null = null;
    for (const kind of this.activeTools.values()) latestTool = kind;
    return latestTool ?? this.streamActivity;
  }

  elapsed(now: number): number {
    if (this.finishedElapsed !== undefined) return this.finishedElapsed;
    return Math.max(0, Math.floor((now - this.startedAt) / 1000));
  }

  snapshot(now: number): LiveSubagent {
    return {
      id: this.id,
      name: this.name,
      task: this.task,
      status: this.status,
      activity: this.activity(),
      elapsed: this.elapsed(now),
    };
  }

  stateKey(): string {
    return JSON.stringify([
      this.id,
      this.name,
      this.task,
      this.status,
      this.activity(),
      this.result(),
    ]);
  }

  finish(status: Exclude<SubagentStatus, "running">, now: number): void {
    if (this.status === "running") {
      this.finishedElapsed = Math.max(
        0,
        Math.floor((now - this.startedAt) / 1000),
      );
      this.status = status;
      this.activeTools.clear();
      this.streamActivity = null;
    } else if (status === "interrupted" && this.status === "completed") {
      // `agent_settled` with `aborted: true` can follow `agent_end`.
      this.status = "interrupted";
    }
  }

  private resolveTerminalStatus(
    aborted = false,
  ): Exclude<SubagentStatus, "running"> {
    if (aborted || this.lastAssistantStopReason === "aborted") {
      return "interrupted";
    }
    if (this.lastAssistantStopReason === "error") {
      return "failed";
    }
    return "completed";
  }

  ingestChunk(chunk: Buffer, now: number): void {
    const text = this.decoder.decode(chunk, { stream: true });
    let start = 0;
    for (;;) {
      const newline = text.indexOf("\n", start);
      if (newline === -1) {
        const rest = text.slice(start);
        if (!this.discardingOversizedLine) {
          if (this.tail.length + rest.length > MAX_LINE_BYTES) {
            this.tail = "";
            this.discardingOversizedLine = true;
          } else {
            this.tail += rest;
          }
        }
        return;
      }
      const segment = text.slice(start, newline);
      start = newline + 1;
      if (this.discardingOversizedLine) {
        this.discardingOversizedLine = false;
        this.tail = "";
        continue;
      }
      const line = this.tail + segment;
      this.tail = "";
      if (line.length > 0 && line.length <= MAX_LINE_BYTES) {
        this.ingestLine(line, now);
      }
    }
  }

  flushTail(now: number): void {
    const remainder = this.tail + this.decoder.decode();
    this.tail = "";
    this.discardingOversizedLine = false;
    if (remainder.trim().length > 0 && remainder.length <= MAX_LINE_BYTES) {
      this.ingestLine(remainder, now);
    }
  }

  private ingestAssistantMessageEvent(inner: Record<string, unknown>): void {
    switch (inner.type) {
      case "thinking_start":
      case "thinking_delta": {
        this.streamActivity = "thinking";
        break;
      }
      case "thinking_end": {
        if (this.streamActivity === "thinking") this.streamActivity = null;
        break;
      }
      case "text_start":
      case "text_delta": {
        this.streamActivity = "writing";
        break;
      }
      case "text_end": {
        if (this.streamActivity === "writing") this.streamActivity = null;
        break;
      }
      case "toolcall_start":
      case "toolcall_delta": {
        this.streamActivity = "tool";
        break;
      }
      case "toolcall_end": {
        if (this.streamActivity === "tool") this.streamActivity = null;
        break;
      }
      case "done":
      case "error": {
        this.streamActivity = null;
        if (typeof inner.reason === "string") {
          this.lastAssistantStopReason = inner.reason;
        }
        break;
      }
      default: {
        break;
      }
    }
  }

  private ingestMessageEnd(message: unknown): void {
    if (!isRecord(message) || message.role !== "assistant") return;
    this.streamActivity = null;
    this.answer =
      message.stopReason === "stop" ? finalText(message.content) : undefined;
    if (typeof message.stopReason === "string") {
      this.lastAssistantStopReason = message.stopReason;
    }
  }

  private ingestToolExecutionStart(event: Record<string, unknown>): void {
    this.sawAgentStart = true;
    if (
      typeof event.toolCallId !== "string" ||
      typeof event.toolName !== "string"
    ) {
      return;
    }
    this.activeTools.set(event.toolCallId, mapToolActivity(event.toolName));
    this.streamActivity = null;
  }

  private ingestLine(line: string, now: number): void {
    let event: unknown;
    try {
      event = JSON.parse(line);
    } catch {
      return;
    }
    if (!isRecord(event) || typeof event.type !== "string") return;

    // Never forward raw message content, reasoning text or tool payloads.
    switch (event.type) {
      case "agent_start": {
        this.sawAgentStart = true;
        break;
      }
      case "turn_start": {
        this.sawAgentStart = true;
        this.streamActivity = null;
        this.answer = undefined;
        this.lastAssistantStopReason = undefined;
        break;
      }
      case "message_update": {
        this.sawAgentStart = true;
        const inner = event.assistantMessageEvent;
        if (isRecord(inner) && typeof inner.type === "string") {
          this.ingestAssistantMessageEvent(inner);
        }
        break;
      }
      case "message_end": {
        this.ingestMessageEnd(event.message);
        break;
      }
      case "tool_execution_start": {
        this.ingestToolExecutionStart(event);
        break;
      }
      case "tool_execution_end": {
        if (typeof event.toolCallId === "string") {
          this.activeTools.delete(event.toolCallId);
        }
        break;
      }
      case "agent_end": {
        if (event.willRetry === true) {
          this.activeTools.clear();
          this.streamActivity = null;
          this.answer = undefined;
          this.lastAssistantStopReason = undefined;
          break;
        }
        this.finish(this.resolveTerminalStatus(false), now);
        break;
      }
      case "agent_settled": {
        this.finish(this.resolveTerminalStatus(event.aborted === true), now);
        break;
      }
      default: {
        break;
      }
    }
  }

  finalizeAfterDirectoryRemoval(now: number): void {
    this.flushTail(now);
    if (this.status !== "running") return;
    if (this.lastAssistantStopReason === "error") {
      this.finish("failed", now);
    } else if (this.lastAssistantStopReason === "aborted") {
      this.finish("interrupted", now);
    } else if (this.lastAssistantStopReason === "stop") {
      this.finish("completed", now);
    } else if (this.sawAgentStart) {
      this.finish("interrupted", now);
    } else {
      this.finish("failed", now);
    }
  }

  async closeStdout(): Promise<void> {
    if (this.stdoutClosed) return;
    this.stdoutClosed = true;
    const handle = this.stdout;
    this.stdout = undefined;
    await handle?.close().catch(() => {});
  }
}

async function directoryExists(path: string): Promise<boolean> {
  try {
    await stat(path);
    return true;
  } catch (error) {
    if (hasErrorCode(error, "ENOENT") || hasErrorCode(error, "ENOTDIR")) {
      return false;
    }
    throw error;
  }
}

async function loadMetadata(agent: TrackedSubagent): Promise<void> {
  if (agent.metadataLoaded) return;
  let raw: string;
  try {
    raw = await readFile(join(agent.directory, "task"), "utf8");
  } catch (error) {
    if (hasErrorCode(error, "ENOENT")) return;
    throw error;
  }
  agent.metadataLoaded = true;
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!isRecord(parsed)) return;
    agent.name =
      typeof parsed.name === "string"
        ? (normalizeSubagentLabel(parsed.name) ?? null)
        : null;
    agent.task =
      typeof parsed.task === "string"
        ? (normalizeSubagentLabel(parsed.task) ?? null)
        : null;
  } catch {
    // Ignore malformed optional metadata rather than blocking status updates.
  }
}

async function drainStdout(
  agent: TrackedSubagent,
  buffer: Buffer,
  now: number,
): Promise<void> {
  if (!agent.stdout) return;
  for (;;) {
    const { bytesRead } = await agent.stdout.read(
      buffer,
      0,
      buffer.length,
      null,
    );
    if (!bytesRead) return;
    agent.ingestChunk(buffer.subarray(0, bytesRead), now);
  }
}

/**
 * Watch a Pi Run's disposable subagent directories and project each child's
 * JSONL stdout stream into the bounded live diagnostics `subagents` snapshot.
 */
export async function streamPiSubagents(
  runDirectory: string,
  signal: AbortSignal,
  update: (
    progress: { subagents: LiveSubagents },
    results: ReadonlyMap<number, string>,
  ) => void,
  pollIntervalMs = DEFAULT_POLL_MS,
): Promise<void> {
  const agents = new Map<string, TrackedSubagent>();
  const buffer = Buffer.alloc(65536);
  let lastKey = "";

  try {
    while (!signal.aborted) {
      const now = performance.now();

      // 1. Discover newly launched numeric subagent directories.
      let entries: string[] = [];
      try {
        entries = await readdir(runDirectory);
      } catch (error) {
        if (!hasErrorCode(error, "ENOENT")) throw error;
      }
      const numericNames = entries
        .filter((name) => {
          return ID_PATTERN.test(name);
        })
        .sort((a, b) => {
          if (a === b) return 0;
          return BigInt(a) < BigInt(b) ? -1 : 1;
        });

      for (const dirName of numericNames) {
        if (agents.has(dirName)) continue;
        if (agents.size >= MAX_AGENTS) break;
        const id = parseSubagentIndex(dirName);
        if (id === undefined) continue;
        agents.set(
          dirName,
          new TrackedSubagent(id, join(runDirectory, dirName), now),
        );
      }

      // 2. Load optional task metadata, open stdout handles, drain JSONL lines, and finalize removed dirs.
      for (const agent of agents.values()) {
        if (agent.stdoutClosed) continue;

        await loadMetadata(agent);

        if (!agent.stdout) {
          try {
            agent.stdout = await open(join(agent.directory, "stdout"), "r");
          } catch (error) {
            if (!hasErrorCode(error, "ENOENT")) throw error;
          }
        }

        if (agent.stdout) {
          await drainStdout(agent, buffer, now);
        }

        const exists = await directoryExists(agent.directory);
        if (!exists) {
          // Linux preserves unlinked file descriptors until closed; drain once
          // more so trailing lines written right before removal are never lost.
          if (agent.stdout) {
            await drainStdout(agent, buffer, now);
          }
          agent.finalizeAfterDirectoryRemoval(now);
          await agent.closeStdout();
        }
      }

      // 3. Emit only when subagent membership, status or activity changes.
      if (agents.size > 0) {
        const list = [...agents.values()];
        const key = list
          .map((agent) => {
            return agent.stateKey();
          })
          .join("|");
        if (key !== lastKey) {
          lastKey = key;
          const results = new Map<number, string>();
          const subagents = list.map((agent) => {
            const result = agent.result();
            if (result) results.set(agent.id, result);
            return agent.snapshot(now);
          });
          update({ subagents }, results);
        }
      }

      await delay(pollIntervalMs, undefined, { signal });
    }
  } finally {
    await Promise.all(
      [...agents.values()].map((agent) => {
        return agent.closeStdout();
      }),
    );
  }
}
