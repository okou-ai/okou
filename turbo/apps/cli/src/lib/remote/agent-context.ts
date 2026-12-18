import {
  activityPanelSchema,
  liveRunDiagnosticsSchema,
  liveProgressSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { invokeRunnerRpc, RunnerRpcProtocolError } from "../runner-rpc";
import { CANONICAL_WORKING_DIR } from "@okouai/api-contracts/contracts/runners";
import { createInterface } from "node:readline";
import type { Readable } from "node:stream";
import { contextSnapshotSchema } from "@okouai/core/node-tunnel/agent-context";
import { glob, open } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { PiAgentControl } from "./pi-agent-control";
import { streamPiSubagents } from "./pi-live-subagents";
import {
  createAntigravitySubagentStream,
  type AntigravitySubagentOptions,
} from "./antigravity-live-subagents";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { object, uuid } from "zod";

export interface ContextSource {
  readonly control?: PiAgentControl;
  progress(): LiveProgress | undefined;
  start(
    signal: AbortSignal,
    observe?: (connectors: string[]) => Promise<void>,
    onProgress?: () => void,
  ): void;
  stream(
    signal: AbortSignal,
    write: (chunk: Buffer) => Promise<void>,
    wantsProgress?: () => boolean,
  ): Promise<void>;
}
function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
function textSize(value: unknown): number {
  if (typeof value === "string") return Buffer.byteLength(value);
  if (Array.isArray(value))
    return value.reduce<number>((total, item: unknown) => {
      return total + textSize(item);
    }, 0);
  return record(value) ? textSize(value.text) : 0;
}
function emptyBytes() {
  return { instructions: 0, user: 0, assistant: 0, calls: 0, results: 0 };
}

// Count visible UTF-8 text only. Never serialize an input event or opaque reasoning.
class Rollout {
  bytes = emptyBytes();
  snapshot?: ContextSnapshot;
  base = 0;
  item(item: unknown) {
    if (!record(item)) return;
    if (item.type === "message") {
      const role = item.role;
      const key =
        role === "user" || role === "assistant" ? role : "instructions";
      this.bytes[key] += textSize(item.content);
    } else if (
      item.type === "function_call" ||
      item.type === "custom_tool_call"
    ) {
      this.bytes.calls += textSize(item.arguments ?? item.input);
    } else if (
      item.type === "function_call_output" ||
      item.type === "custom_tool_call_output"
    ) {
      this.bytes.results += textSize(item.output);
    }
  }
  ingest(line: string) {
    const event: unknown = JSON.parse(line);
    if (!record(event) || !record(event.payload)) return;
    const p = event.payload;
    if (event.type === "session_meta") {
      this.base = textSize(p.base_instructions);
      this.bytes.instructions = this.base;
    } else if (event.type === "compacted") {
      this.bytes = emptyBytes();
      this.bytes.instructions = this.base;
      if (Array.isArray(p.replacement_history)) {
        for (const item of p.replacement_history) this.item(item);
      } else this.bytes.instructions += textSize(p.message);
      this.snapshot = {
        runtime: "codex",
        input: null,
        window: this.snapshot?.window ?? null,
        bytes: { ...this.bytes },
      };
    } else if (event.type === "response_item") this.item(p);
    else if (
      event.type === "event_msg" &&
      p.type === "token_count" &&
      record(p.info)
    ) {
      const usage = p.info.last_token_usage;
      const window = p.info.model_context_window;
      if (
        record(usage) &&
        typeof usage.input_tokens === "number" &&
        typeof window === "number" &&
        window > 0
      ) {
        this.snapshot = {
          runtime: "codex",
          input: usage.input_tokens,
          window,
          bytes: { ...this.bytes },
        };
      }
    }
  }
}

async function findRollout(home: string, thread: string, signal: AbortSignal) {
  const sessions = join(home, "sessions");
  const id = uuid().parse(thread);
  while (!signal.aborted) {
    for await (const path of glob(
      `????/??/??/rollout-*-{${id},${id.replaceAll("-", "")}}.jsonl`,
      { cwd: sessions },
    )) {
      return join(sessions, path);
    }
    await delay(500, undefined, { signal });
  }
  throw new Error("Codex session unavailable");
}

async function openSession(path: string, signal: AbortSignal) {
  for (;;) {
    signal.throwIfAborted();
    try {
      return await open(path, "r");
    } catch (error) {
      if (!record(error) || error.code !== "ENOENT") throw error;
      await delay(500, undefined, { signal });
    }
  }
}

async function streamContext(
  path: string,
  rollout: Rollout | ClaudeSession,
  signal: AbortSignal,
  update: (value: ContextSnapshot) => void,
) {
  // A publisher may start before Claude Code has created the transcript.
  const file = await openSession(path, signal);
  try {
    const buffer = Buffer.alloc(65536);
    const decoder = new TextDecoder();
    let tail = "";

    while (!signal.aborted) {
      const { bytesRead } = await file.read(buffer, 0, buffer.length, null);
      if (bytesRead) {
        const lines = (
          tail + decoder.decode(buffer.subarray(0, bytesRead), { stream: true })
        ).split("\n");
        tail = lines.pop() ?? "";
        if (tail.length > 16 * 1024 * 1024)
          throw new Error("Oversized session event");
        for (const line of lines) if (line) rollout.ingest(line);
        continue;
      }
      if (rollout.snapshot) update(rollout.snapshot);
      await delay(750, undefined, { signal });
    }
  } finally {
    await file.close();
  }
}

const runnerDiagnostics = liveRunDiagnosticsSchema.extend({
  connectors: activityPanelSchema.shape.connectors.optional(),
});

class DiagnosticsReader {
  private bytes = Buffer.alloc(0);
  private result?: ReturnType<typeof runnerDiagnostics.parse>;
  async read(chunk: unknown) {
    if (!Buffer.isBuffer(chunk) || this.bytes.length + chunk.length > 8192)
      throw new RunnerRpcProtocolError();
    this.bytes = Buffer.concat([this.bytes, chunk]);
  }
  finish(code: number | null) {
    if (code !== 0) return;
    const frame: unknown = JSON.parse(this.bytes.toString("utf8"));
    if (record(frame) && frame.type === "result")
      this.result = runnerDiagnostics.parse(frame.data);
  }
  fail() {
    this.result = undefined;
  }
  output() {
    return this.result;
  }
}

type LiveProgress = ReturnType<typeof liveProgressSchema.parse>;
type ProgressSource =
  | Readable
  | ((
      signal: AbortSignal,
      update: (value: LiveProgress) => void,
    ) => Promise<void>);

// A single producer per sandbox, independent of viewers.
function publisher(
  pump: (
    signal: AbortSignal,
    update: (value: ContextSnapshot) => void,
  ) => Promise<void>,
  progressSource?: ProgressSource,
): ContextSource {
  let context: ContextSnapshot | undefined;
  let usage: LiveRunDiagnostics["usage"];
  let liveRates: LiveRunDiagnostics["liveRates"];
  let progress: LiveProgress | undefined;
  let observedAt = 0;
  function snapshot() {
    const seconds = Math.floor((performance.now() - observedAt) / 1000);
    return progress?.subagents.map((agent) => {
      return agent.status === "running"
        ? { ...agent, elapsed: agent.elapsed + seconds }
        : agent;
    });
  }
  let viewers = 0;
  return {
    progress() {
      return progress;
    },
    async stream(signal, write, wantsProgress) {
      viewers++;
      try {
        let last = "";
        while (!signal.aborted) {
          const includeProgress = wantsProgress?.();
          const subagents = includeProgress ? snapshot() : undefined;
          if (context || usage || liveRates || subagents || last) {
            const next = JSON.stringify({
              context,
              usage,
              liveRates,
              subagents,
              plan: includeProgress ? progress?.plan : undefined,
            });
            if (next !== last) {
              await write(Buffer.from(next + "\n"));
              last = next;
            }
          }
          await delay(500, undefined, { signal });
        }
      } finally {
        viewers--;
        if (!viewers) liveRates = undefined;
      }
    },
    start(signal, observe, onProgress) {
      if (typeof progressSource === "function") {
        void progressSource(signal, (value) => {
          try {
            progress = liveProgressSchema.parse(value);
            observedAt = performance.now();
            onProgress?.();
          } catch {
            // Isolate a malformed optional feed from usage reporting.
            progress = undefined;
          }
        }).catch(() => {
          if (!signal.aborted) progress = undefined;
        });
      } else if (progressSource) {
        const lines = createInterface({ input: progressSource, signal });
        lines.on("line", (line) => {
          try {
            progress = liveProgressSchema.parse(JSON.parse(line));
            observedAt = performance.now();
            onProgress?.();
          } catch {
            // Isolate a malformed optional feed from usage reporting.
            progress = undefined;
          }
        });
      }
      void pump(signal, (value) => {
        context = value;
      }).catch(() => {
        if (!signal.aborted) console.error("Context source unavailable");
      });
      const sample = async () => {
        let sent = "";
        while (!signal.aborted) {
          const key = context ? JSON.stringify(context) : "";
          const live = viewers > 0 || !!onProgress;
          if (key !== sent || live) {
            const result = await invokeRunnerRpc(
              "run.diagnostics",
              {
                context: key !== sent ? context : undefined,
                live,
              },
              new DiagnosticsReader(),
              AbortSignal.any([signal, AbortSignal.timeout(1500)]),
            );
            if (live && !signal.aborted)
              await observe?.(result?.connectors ?? []);
            liveRates = viewers ? result?.liveRates : undefined;
            if (result) {
              sent = key;
              usage = result.usage;
            }
          }
          await delay(1000, undefined, { signal });
        }
      };
      void sample().catch(() => {
        if (!signal.aborted) console.error("Run diagnostics unavailable");
      });
    },
  };
}

type Bytes = ContextSnapshot["bytes"];

function countMessage(bytes: Bytes, message: unknown) {
  if (!record(message)) return;
  const key =
    message.role === "assistant"
      ? "assistant"
      : message.role === "user"
        ? "user"
        : message.role === "toolResult"
          ? "results"
          : "instructions";
  const blocks = Array.isArray(message.content)
    ? message.content
    : [message.content];
  for (const block of blocks) {
    if (
      record(block) &&
      (block.type === "tool_use" || block.type === "toolCall")
    ) {
      bytes.calls += Buffer.byteLength(
        JSON.stringify(block.input ?? block.arguments ?? {}),
      );
    } else if (record(block) && block.type === "tool_result") {
      bytes.results += textSize(block.content);
    } else if (
      typeof block === "string" ||
      (record(block) && block.type === "text")
    ) {
      bytes[key] += textSize(block);
    }
  }
}

function tokens(value: unknown) {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0
    ? value
    : 0;
}

class ClaudeSession {
  bytes = emptyBytes();
  snapshot?: ContextSnapshot;
  ingest(line: string) {
    const event: unknown = JSON.parse(line);
    if (!record(event) || event.isSidechain === true) return;
    if (event.type === "system" && event.subtype === "compact_boundary") {
      this.bytes = { ...emptyBytes(), instructions: this.bytes.instructions };
      this.snapshot = {
        runtime: "claude-code",
        input: null,
        window: null,
        bytes: { ...this.bytes },
      };
      return;
    }
    // Request blobs duplicate transcript messages. Only the shape contributes system text.
    if (event.type === "api-request-shape" && record(event.shape)) {
      this.bytes.instructions = textSize(event.shape.system);
      return;
    }
    if (event.type !== "user" && event.type !== "assistant") return;
    const msg = event.message;
    if (!record(msg)) return;
    countMessage(this.bytes, msg);
    let input = this.snapshot?.input ?? null;
    const usage = msg.usage;
    if (
      msg.role === "assistant" &&
      record(usage) &&
      typeof usage.input_tokens === "number"
    ) {
      const total =
        tokens(usage.input_tokens) +
        tokens(usage.cache_read_input_tokens) +
        tokens(usage.cache_creation_input_tokens);
      if (total > 0) input = total;
    }
    this.snapshot = {
      runtime: "claude-code",
      input,
      // Claude Code supplies modelUsage.contextWindow on the terminal result only.
      window: null,
      bytes: { ...this.bytes },
    };
  }
}

export function contextService(
  home: string,
  thread: string,
  claude = false,
  progress?: Readable,
): ContextSource {
  if (!/^[a-zA-Z0-9_-]{1,128}$/.test(thread))
    throw new Error("Invalid session ID");
  return publisher(async (signal, update) => {
    if (claude) {
      const project = CANONICAL_WORKING_DIR.replaceAll("/", "-");
      const path = join(home, "projects", project, thread + ".jsonl");
      await streamContext(path, new ClaudeSession(), signal, update);
    } else {
      await streamContext(
        await findRollout(home, thread, signal),
        new Rollout(),
        signal,
        update,
      );
    }
  }, progress);
}

function snapshotService(
  read: () => ContextSnapshot | undefined,
  progress?: ProgressSource,
) {
  return publisher(async (signal, update) => {
    while (!signal.aborted) {
      const snapshot = read();
      if (snapshot) update(snapshot);
      await delay(750, undefined, { signal });
    }
  }, progress);
}

const acpPlanFrameSchema = object({
  plan: liveProgressSchema.shape.plan.unwrap(),
}).strict();

export function acpContextService(
  input: Readable,
  stop: () => void,
  signal: AbortSignal,
  subagents?: AntigravitySubagentOptions,
) {
  let current: ContextSnapshot | undefined;
  let currentPlan: LiveProgress["plan"];
  let publishProgress: ((value: LiveProgress) => void) | undefined;
  const subagentStream = subagents
    ? createAntigravitySubagentStream(subagents)
    : undefined;
  const emitProgress = () => {
    if (!publishProgress) return;
    const list = subagentStream ? subagentStream.snapshot() : [];
    if (list.length === 0 && !currentPlan) return;
    publishProgress({
      subagents: list,
      ...(currentPlan ? { plan: currentPlan } : {}),
    });
  };
  const lines = createInterface({ input, signal });
  lines.on("line", (line) => {
    try {
      const parsed: unknown = JSON.parse(line);
      if (record(parsed) && "plan" in parsed && !("runtime" in parsed)) {
        currentPlan = acpPlanFrameSchema.parse(parsed).plan;
        emitProgress();
        return;
      }
      const data = contextSnapshotSchema.parse(parsed);
      if (data.runtime === "antigravity") current = data;
    } catch {
      stop();
    }
  });
  lines.on("close", () => {
    return stop();
  });
  const progress: ProgressSource = async (progressSignal, update) => {
    publishProgress = update;
    if (currentPlan) emitProgress();
    if (!subagentStream) return;
    await subagentStream.run(progressSignal, (list) => {
      update({
        subagents: list,
        ...(currentPlan ? { plan: currentPlan } : {}),
      });
    });
  };
  return snapshotService(() => {
    return current;
  }, progress);
}

export function piContextService(
  read: () =>
    | {
        tokens: number | null;
        contextWindow: number;
        systemPrompt: string;
        messages: readonly unknown[];
      }
    | undefined,
  subagentsDirectory?: string,
  steer?: (message: string) => Promise<void>,
): ContextSource {
  const control =
    subagentsDirectory && steer
      ? new PiAgentControl(subagentsDirectory, steer)
      : undefined;
  const progress: ProgressSource | undefined = subagentsDirectory
    ? (signal, update) => {
        return streamPiSubagents(
          subagentsDirectory,
          signal,
          (value, results) => {
            update(value);
            control?.update(value.subagents, results);
          },
        );
      }
    : undefined;
  const source = snapshotService(() => {
    const data = read();
    if (!data) return undefined;
    const bytes = emptyBytes();
    bytes.instructions = textSize(data.systemPrompt);
    for (const message of data.messages) {
      if (
        record(message) &&
        (message.role === "compactionSummary" ||
          message.role === "branchSummary")
      ) {
        bytes.instructions += textSize(message.summary);
      } else countMessage(bytes, message);
    }
    return {
      runtime: "pi",
      input: data.tokens,
      window: data.contextWindow,
      bytes,
    };
  }, progress);
  return { ...source, control };
}
