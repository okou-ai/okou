import { glob, open } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type { NodeService } from "@okouai/core/node-tunnel/host";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { uuid } from "zod";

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
  for (let attempt = 0; attempt < 10; attempt++) {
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

async function streamContext(
  home: string,
  thread: string,
  signal: AbortSignal,
  writer: WritableStreamDefaultWriter<Uint8Array>,
) {
  const file = await open(await findRollout(home, thread, signal), "r");
  try {
    const rollout = new Rollout();
    const buffer = Buffer.alloc(65536);
    const decoder = new TextDecoder();
    let tail = "";
    let last = "";
    while (!signal.aborted) {
      const { bytesRead } = await file.read(buffer, 0, buffer.length, null);
      if (bytesRead) {
        const lines = (
          tail + decoder.decode(buffer.subarray(0, bytesRead), { stream: true })
        ).split("\n");
        tail = lines.pop() ?? "";
        if (tail.length > 16 * 1024 * 1024)
          throw new Error("Oversized Codex event");
        for (const line of lines) if (line) rollout.ingest(line);
        continue;
      }
      if (rollout.snapshot) {
        const next = JSON.stringify(rollout.snapshot);
        if (last !== next) {
          await writer.write(Buffer.from(next + "\n"));
          last = next;
        }
      }
      await delay(750, undefined, { signal });
    }
  } finally {
    await file.close();
  }
}

export function contextService(home: string, thread: string): NodeService {
  return (signal) => {
    return Promise.resolve({
      serve(stream) {
        const writer = stream.writable.getWriter();
        void streamContext(home, thread, signal, writer).catch(() => {
          if (!signal.aborted) stream.reset("internal", "Context unavailable");
        });
      },
      close() {
        /* The host aborts the stream signal on close. */
      },
    });
  };
}
