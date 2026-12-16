import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import { constants as fsConstants } from "node:fs";
import { lstat, open, readdir, type FileHandle } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { normalizeSubagentLabel } from "../pi-subagents";

const SAFE_ID_PATTERN = /^[a-zA-Z0-9_-]{1,128}$/u;
const MAX_AGENTS = 32;
const MAX_SUBAGENT_SCAN_CANDIDATES = 256;
const MAX_METADATA_BYTES = 256 * 1024;
const MAX_LINE_BYTES = 16 * 1024 * 1024;
const MAX_PROCESSED_MESSAGES = 4096;
const DEFAULT_POLL_MS = 250;

const SUBAGENT_ERROR_PATTERN =
  /\bwith id "([a-zA-Z0-9_-]{1,128})" encountered an error\b/u;
const SUBAGENT_IDLE_PATTERN =
  /^Subagent ([a-zA-Z0-9_-]{1,128}) has gone idle\b/u;

export type LiveSubagents = NonNullable<LiveRunDiagnostics["subagents"]>;
type LiveSubagent = LiveSubagents[number];
type SubagentStatus = LiveSubagent["status"];
type SubagentActivity = NonNullable<LiveSubagent["activity"]>;

export interface AntigravitySubagentOptions {
  readonly dataDir: string;
  readonly sessionId: string;
  readonly sinceMs?: number;
  readonly pollIntervalMs?: number;
}

export interface AntigravitySubagentStream {
  readonly run: (
    signal: AbortSignal,
    update: (subagents: LiveSubagents) => void,
  ) => Promise<void>;
  readonly snapshot: () => LiveSubagents;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function hasErrorCode(error: unknown, code: string): boolean {
  return isRecord(error) && error.code === code;
}

function isIgnorableFsError(error: unknown): boolean {
  return (
    hasErrorCode(error, "ENOENT") ||
    hasErrorCode(error, "ENOTDIR") ||
    hasErrorCode(error, "ELOOP")
  );
}

function mapAntigravityToolActivity(toolName: string): SubagentActivity {
  switch (toolName) {
    case "run_command":
    case "send_command_input":
    case "manage_task": {
      return "command";
    }
    case "edit_file":
    case "write_file":
    case "replace_file_content":
    case "multi_replace_file_content": {
      return "editing";
    }
    case "read_file":
    case "search_web":
    case "read_url_content":
    case "view_content_chunk":
    case "grep_search":
    case "find_by_name":
    case "list_dir":
    case "view_file":
    case "view_file_outline":
    case "view_code_item": {
      return "search";
    }
    default: {
      return "tool";
    }
  }
}

async function readBoundedJsonFile(path: string): Promise<
  | {
      readonly data: Record<string, unknown>;
      readonly mtimeMs: number;
      readonly size: number;
    }
  | undefined
> {
  let handle: FileHandle | undefined;
  try {
    handle = await open(path, fsConstants.O_RDONLY | fsConstants.O_NOFOLLOW);
    const info = await handle.stat();
    if (!info.isFile() || info.size > MAX_METADATA_BYTES) return undefined;
    const buffer = Buffer.alloc(info.size);
    let offset = 0;
    while (offset < buffer.length) {
      const { bytesRead } = await handle.read(
        buffer,
        offset,
        buffer.length - offset,
        offset,
      );
      if (bytesRead === 0) break;
      offset += bytesRead;
    }
    const parsed: unknown = JSON.parse(
      buffer.subarray(0, offset).toString("utf8"),
    );
    if (!isRecord(parsed)) return undefined;
    return { data: parsed, mtimeMs: info.mtimeMs, size: info.size };
  } catch (error) {
    if (isIgnorableFsError(error) || error instanceof SyntaxError) {
      return undefined;
    }
    return undefined;
  } finally {
    await handle?.close().catch(() => {});
  }
}

interface SubagentRecord {
  readonly conversationId: string;
  readonly name: string | null;
  readonly task: string | null;
  readonly killed: boolean;
  readonly spawnStepIndex: number;
  readonly mtimeMs: number;
  readonly size: number;
}

function parseSubagentRecord(
  stem: string,
  loaded: {
    readonly data: Record<string, unknown>;
    readonly mtimeMs: number;
    readonly size: number;
  },
): SubagentRecord | undefined {
  const { data, mtimeMs, size } = loaded;
  if (
    typeof data.conversationId !== "string" ||
    data.conversationId !== stem ||
    !SAFE_ID_PATTERN.test(data.conversationId)
  ) {
    return undefined;
  }
  const descriptor = isRecord(data.subagentDescriptor)
    ? data.subagentDescriptor
    : undefined;
  const name =
    typeof descriptor?.role === "string"
      ? (normalizeSubagentLabel(descriptor.role) ?? null)
      : null;
  const task =
    typeof descriptor?.typeName === "string"
      ? (normalizeSubagentLabel(descriptor.typeName) ?? null)
      : null;
  const killed = data.state === "SUBAGENT_STATE_KILLED";
  const spawnStepIndex =
    typeof data.spawnStepIndex === "number" &&
    Number.isSafeInteger(data.spawnStepIndex) &&
    data.spawnStepIndex >= 0
      ? data.spawnStepIndex
      : Number.MAX_SAFE_INTEGER;
  return {
    conversationId: data.conversationId,
    name,
    task,
    killed,
    spawnStepIndex,
    mtimeMs,
    size,
  };
}

class TrackedAntigravitySubagent {
  readonly id: number;
  readonly conversationId: string;
  readonly recordPath: string;
  readonly transcriptPath: string;
  startedAt: number;
  name: string | null;
  task: string | null;
  killed: boolean;
  recordMtimeMs: number;
  recordSize: number;
  status: SubagentStatus;
  finishedElapsed?: number;
  activity: SubagentActivity | null = null;
  lastWakeupWallMs = 0;
  transcript?: FileHandle;
  transcriptOffset: number;
  private readonly decoder = new TextDecoder();
  private tail = "";
  private discardingOversizedLine = false;

  constructor(
    id: number,
    record: SubagentRecord,
    recordPath: string,
    transcriptPath: string,
    now: number,
    initialTranscriptOffset = 0,
  ) {
    this.id = id;
    this.conversationId = record.conversationId;
    this.recordPath = recordPath;
    this.transcriptPath = transcriptPath;
    this.startedAt = now;
    this.name = record.name;
    this.task = record.task;
    this.killed = record.killed;
    this.recordMtimeMs = record.mtimeMs;
    this.recordSize = record.size;
    this.transcriptOffset = initialTranscriptOffset;
    if (record.killed) {
      this.status = "interrupted";
      this.finishedElapsed = 0;
    } else {
      this.status = "running";
    }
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
      activity: this.status === "running" ? this.activity : null,
      elapsed: this.elapsed(now),
    };
  }

  stateKey(): string {
    return JSON.stringify([
      this.id,
      this.name,
      this.task,
      this.status,
      this.status === "running" ? this.activity : null,
    ]);
  }

  applyRecord(record: SubagentRecord, now: number): void {
    this.recordMtimeMs = record.mtimeMs;
    this.recordSize = record.size;
    if (record.name !== null) this.name = record.name;
    if (record.task !== null) this.task = record.task;
    if (record.killed) {
      this.killed = true;
      this.finish("interrupted", now);
    }
  }

  finish(status: Exclude<SubagentStatus, "running">, now: number): void {
    if (this.status === "running") {
      this.finishedElapsed = Math.max(
        0,
        Math.floor((now - this.startedAt) / 1000),
      );
      this.status = status;
      this.activity = null;
    } else if (status === "interrupted" && this.killed) {
      this.status = "interrupted";
      this.activity = null;
    }
  }

  private restart(now: number, wallMs: number): void {
    if (this.killed) return;
    this.status = "running";
    this.startedAt = now;
    this.finishedElapsed = undefined;
    this.activity = null;
    if (Number.isFinite(wallMs) && wallMs > this.lastWakeupWallMs) {
      this.lastWakeupWallMs = wallMs;
    }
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

  private ingestPlannerResponse(
    event: Record<string, unknown>,
    status: string | undefined,
    createdAtMs: number,
    now: number,
  ): void {
    const lastTool = lastToolCallName(event.tool_calls);
    if (lastTool !== undefined) {
      if (this.killed) return;
      if (this.status !== "running") {
        this.restart(
          now,
          Number.isFinite(createdAtMs) ? createdAtMs : Date.now(),
        );
      }
      this.activity = mapAntigravityToolActivity(lastTool);
      return;
    }
    if (status === "DONE") {
      this.finish("completed", now);
    }
  }

  private ingestWakeup(createdAtMs: number, now: number): void {
    if (this.status !== "running") {
      this.restart(
        now,
        Number.isFinite(createdAtMs) ? createdAtMs : Date.now(),
      );
    } else if (
      Number.isFinite(createdAtMs) &&
      createdAtMs > this.lastWakeupWallMs
    ) {
      this.lastWakeupWallMs = createdAtMs;
    }
  }

  private ingestLine(line: string, now: number): void {
    const event = parseJsonRecord(line);
    if (!event) return;
    const type = typeof event.type === "string" ? event.type : undefined;
    const status = typeof event.status === "string" ? event.status : undefined;
    const createdAtMs =
      typeof event.created_at === "string" ? Date.parse(event.created_at) : NaN;

    // Never forward raw message content, reasoning text or tool payloads.
    if (type === "ERROR_MESSAGE" || status === "ERROR") {
      this.finish("failed", now);
      return;
    }
    if (status === "CANCELED" || status === "INTERRUPTED") {
      this.finish("interrupted", now);
      return;
    }
    if (type === "SYSTEM_MESSAGE" || type === "USER_INPUT") {
      this.ingestWakeup(createdAtMs, now);
      return;
    }
    if (type === "PLANNER_RESPONSE") {
      this.ingestPlannerResponse(event, status, createdAtMs, now);
      return;
    }
    if (type === "GENERIC" && status === "DONE" && this.status === "running") {
      this.activity = null;
    }
  }

  async closeTranscript(): Promise<void> {
    const handle = this.transcript;
    this.transcript = undefined;
    await handle?.close().catch(() => {});
  }
}

async function drainTranscript(
  agent: TrackedAntigravitySubagent,
  buffer: Buffer,
  now: number,
): Promise<void> {
  if (!agent.transcript) {
    try {
      const handle = await open(
        agent.transcriptPath,
        fsConstants.O_RDONLY | fsConstants.O_NOFOLLOW,
      );
      const info = await handle.stat();
      if (!info.isFile()) {
        await handle.close().catch(() => {});
        return;
      }
      agent.transcript = handle;
      if (agent.transcriptOffset > info.size) {
        agent.transcriptOffset = 0;
      }
    } catch (error) {
      if (isIgnorableFsError(error)) return;
      return;
    }
  }

  for (;;) {
    const { bytesRead } = await agent.transcript.read(
      buffer,
      0,
      buffer.length,
      agent.transcriptOffset,
    );
    if (!bytesRead) return;
    agent.transcriptOffset += bytesRead;
    agent.ingestChunk(buffer.subarray(0, bytesRead), now);
  }
}

function parseJsonRecord(line: string): Record<string, unknown> | undefined {
  try {
    const parsed: unknown = JSON.parse(line);
    return isRecord(parsed) ? parsed : undefined;
  } catch {
    return undefined;
  }
}

function lastToolCallName(toolCalls: unknown): string | undefined {
  if (!Array.isArray(toolCalls)) return undefined;
  let lastTool: string | undefined;
  for (const call of toolCalls) {
    if (isRecord(call) && typeof call.name === "string") {
      lastTool = call.name;
    }
  }
  return lastTool;
}

async function listDirectoryEntries(path: string): Promise<string[]> {
  try {
    return await readdir(path);
  } catch (error) {
    if (isIgnorableFsError(error)) return [];
    throw error;
  }
}

async function regularFileStat(
  path: string,
): Promise<{ readonly mtimeMs: number; readonly size: number } | undefined> {
  try {
    const info = await lstat(path);
    if (!info.isFile() || info.isSymbolicLink()) return undefined;
    return { mtimeMs: info.mtimeMs, size: info.size };
  } catch {
    return undefined;
  }
}

async function refreshExistingSubagent(
  agent: TrackedAntigravitySubagent,
  stem: string,
  recordPath: string,
  now: number,
): Promise<void> {
  const info = await regularFileStat(recordPath);
  if (
    !info ||
    (info.mtimeMs === agent.recordMtimeMs && info.size === agent.recordSize)
  ) {
    return;
  }
  const loaded = await readBoundedJsonFile(recordPath);
  if (!loaded) return;
  const parsed = parseSubagentRecord(stem, loaded);
  if (parsed) agent.applyRecord(parsed, now);
}

interface DiscoveredSubagent {
  readonly record: SubagentRecord;
  readonly recordPath: string;
  readonly transcriptPath: string;
  readonly initialOffset: number;
}

async function checkDormantResumedSubagent(
  stem: string,
  recordPath: string,
  transcriptPath: string,
  sinceMs: number,
  dormantTranscriptOffsets: Map<string, number>,
): Promise<number | undefined> {
  const recordInfo = await regularFileStat(recordPath);
  if (!recordInfo) return undefined;
  if (recordInfo.mtimeMs >= sinceMs) return 0;

  // On a resumed session, skip pre-existing dormant subagents until their
  // transcript or metadata changes during this Run.
  const transcriptInfo = await regularFileStat(transcriptPath);
  if (!transcriptInfo || transcriptInfo.mtimeMs < sinceMs) {
    if (!dormantTranscriptOffsets.has(stem)) {
      dormantTranscriptOffsets.set(stem, transcriptInfo?.size ?? 0);
    }
    return undefined;
  }
  const offset = dormantTranscriptOffsets.get(stem) ?? 0;
  dormantTranscriptOffsets.delete(stem);
  return offset;
}

async function scanSubagents(
  subagentsDir: string,
  brainDir: string,
  sinceMs: number,
  agents: Map<string, TrackedAntigravitySubagent>,
  dormantTranscriptOffsets: Map<string, number>,
  now: number,
): Promise<void> {
  const entries = (await listDirectoryEntries(subagentsDir)).sort();
  const discovered: DiscoveredSubagent[] = [];

  for (const entry of entries) {
    if (!entry.endsWith(".json")) continue;
    const stem = entry.slice(0, -".json".length);
    if (!SAFE_ID_PATTERN.test(stem)) continue;
    const recordPath = join(subagentsDir, entry);

    const existing = agents.get(stem);
    if (existing) {
      await refreshExistingSubagent(existing, stem, recordPath, now);
      continue;
    }
    if (
      agents.size >= MAX_AGENTS ||
      discovered.length >= MAX_SUBAGENT_SCAN_CANDIDATES
    ) {
      continue;
    }

    const transcriptPath = join(
      brainDir,
      stem,
      ".system_generated",
      "logs",
      "transcript.jsonl",
    );
    const initialOffset =
      sinceMs > 0
        ? await checkDormantResumedSubagent(
            stem,
            recordPath,
            transcriptPath,
            sinceMs,
            dormantTranscriptOffsets,
          )
        : 0;
    if (initialOffset === undefined) continue;

    const loaded = await readBoundedJsonFile(recordPath);
    if (!loaded) continue;
    const parsed = parseSubagentRecord(stem, loaded);
    if (parsed) {
      discovered.push({
        record: parsed,
        recordPath,
        transcriptPath,
        initialOffset,
      });
    }
  }

  discovered.sort((a, b) => {
    if (a.record.spawnStepIndex !== b.record.spawnStepIndex) {
      return a.record.spawnStepIndex - b.record.spawnStepIndex;
    }
    return a.record.conversationId.localeCompare(b.record.conversationId);
  });

  for (const item of discovered) {
    if (agents.size >= MAX_AGENTS) break;
    agents.set(
      item.record.conversationId,
      new TrackedAntigravitySubagent(
        agents.size,
        item.record,
        item.recordPath,
        item.transcriptPath,
        now,
        item.initialOffset,
      ),
    );
  }
}

function applyParentSystemMessage(
  data: Record<string, unknown>,
  agents: Map<string, TrackedAntigravitySubagent>,
  now: number,
): void {
  if (data.sender !== "system" || typeof data.content !== "string") return;
  const messageWallMs =
    typeof data.timestamp === "string" ? Date.parse(data.timestamp) : NaN;

  const errorMatch = SUBAGENT_ERROR_PATTERN.exec(data.content);
  const idleMatch = errorMatch
    ? null
    : SUBAGENT_IDLE_PATTERN.exec(data.content);
  const subagentId = errorMatch?.[1] ?? idleMatch?.[1];
  if (!subagentId) return;

  const target = agents.get(subagentId);
  if (!target || target.status !== "running") return;
  if (
    Number.isFinite(messageWallMs) &&
    target.lastWakeupWallMs > 0 &&
    messageWallMs < target.lastWakeupWallMs
  ) {
    return;
  }
  target.finish(errorMatch ? "failed" : "completed", now);
}

async function scanParentMessages(
  messagesDir: string,
  sinceMs: number,
  agents: Map<string, TrackedAntigravitySubagent>,
  processedMessages: Set<string>,
  now: number,
): Promise<void> {
  if (agents.size === 0 || processedMessages.size >= MAX_PROCESSED_MESSAGES) {
    return;
  }
  const entries = await listDirectoryEntries(messagesDir);
  for (const entry of entries) {
    if (
      entry === "read.json" ||
      !entry.endsWith(".json") ||
      processedMessages.has(entry)
    ) {
      continue;
    }
    if (processedMessages.size >= MAX_PROCESSED_MESSAGES) break;
    const messagePath = join(messagesDir, entry);
    if (sinceMs > 0) {
      const info = await regularFileStat(messagePath);
      if (!info || info.mtimeMs < sinceMs) {
        processedMessages.add(entry);
        continue;
      }
    }
    const loaded = await readBoundedJsonFile(messagePath);
    if (!loaded) continue;
    processedMessages.add(entry);
    applyParentSystemMessage(loaded.data, agents, now);
  }
}

/**
 * Watch an Antigravity session's direct subagent metadata, child transcripts,
 * and system notifications, projecting them into the bounded `subagents` list.
 */
export function createAntigravitySubagentStream(
  options: AntigravitySubagentOptions,
): AntigravitySubagentStream {
  if (!SAFE_ID_PATTERN.test(options.sessionId)) {
    throw new Error("Invalid Antigravity session ID");
  }
  const pollIntervalMs = options.pollIntervalMs ?? DEFAULT_POLL_MS;
  const sinceMs = options.sinceMs ?? 0;
  const brainDir = join(options.dataDir, "brain");
  const sessionGeneratedDir = join(
    brainDir,
    options.sessionId,
    ".system_generated",
  );
  const subagentsDir = join(sessionGeneratedDir, "subagents");
  const messagesDir = join(sessionGeneratedDir, "messages");

  const agents = new Map<string, TrackedAntigravitySubagent>();
  const dormantTranscriptOffsets = new Map<string, number>();
  const processedMessages = new Set<string>();

  const snapshot = (): LiveSubagents => {
    const now = performance.now();
    return [...agents.values()].map((agent) => {
      return agent.snapshot(now);
    });
  };

  const run = async (
    signal: AbortSignal,
    update: (subagents: LiveSubagents) => void,
  ): Promise<void> => {
    const buffer = Buffer.alloc(65536);
    let lastKey = "";

    try {
      while (!signal.aborted) {
        const now = performance.now();
        await scanSubagents(
          subagentsDir,
          brainDir,
          sinceMs,
          agents,
          dormantTranscriptOffsets,
          now,
        );
        for (const agent of agents.values()) {
          await drainTranscript(agent, buffer, now);
        }
        await scanParentMessages(
          messagesDir,
          sinceMs,
          agents,
          processedMessages,
          now,
        );

        if (agents.size > 0) {
          const list = [...agents.values()];
          const key = list
            .map((agent) => {
              return agent.stateKey();
            })
            .join("|");
          if (key !== lastKey) {
            lastKey = key;
            update(
              list.map((agent) => {
                return agent.snapshot(now);
              }),
            );
          }
        }

        await delay(pollIntervalMs, undefined, { signal });
      }
    } finally {
      await Promise.all(
        [...agents.values()].map((agent) => {
          return agent.closeTranscript();
        }),
      );
    }
  };

  return { run, snapshot };
}

export async function streamAntigravitySubagents(
  options: AntigravitySubagentOptions,
  signal: AbortSignal,
  update: (progress: { subagents: LiveSubagents }) => void,
): Promise<void> {
  const stream = createAntigravitySubagentStream(options);
  await stream.run(signal, (subagents) => {
    update({ subagents });
  });
}
