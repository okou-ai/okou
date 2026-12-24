import { mcpThreadSnapshotContract } from "@okouai/api-contracts/contracts/mcp-chat-snapshots";
import { JSONParser } from "@streamparser/json";
import { Buffer } from "node:buffer";
import type { output } from "zod";

const batchSize = 128;
const snapshotSchema = mcpThreadSnapshotContract.get.responses[200];
export const snapshotSequenceHeader = "X-Okou-Snapshot-Seq-Id";

function byteStream(chunks: readonly Uint8Array[]) {
  let index = 0;
  return new ReadableStream<Uint8Array>({
    pull(controller) {
      const chunk = chunks[index++];
      if (chunk) {
        controller.enqueue(chunk);
      } else {
        controller.close();
      }
    },
  });
}

// The private route still returns the contracted JSON document. Validate the
// archive before sending any of it, retaining only the encoded rows for replay.
export async function threadSnapshotResponse(
  compressed: Buffer,
  head: Omit<output<typeof snapshotSchema>, "chatThreads">,
  signal: AbortSignal,
): Promise<Response> {
  const { latestEventId, latestSeqId } = snapshotSchema
    .omit({ chatThreads: true })
    .parse(head);
  const parser = new JSONParser({
    paths: ["$.chatThreads", "$.chatThreads.*"],
    keepStack: false,
    stringBufferSize: 64 * 1024,
  });
  const chunks: Uint8Array[] = [];
  const batch: unknown[] = [];
  let complete = false;

  function flush() {
    if (!batch.length) {
      return;
    }
    const rows = snapshotSchema.shape.chatThreads.parse(batch);
    const prefix = chunks.length ? "," : '{"chatThreads":[';
    chunks.push(Buffer.from(prefix + JSON.stringify(rows).slice(1, -1)));
    batch.length = 0;
  }

  parser.onValue = ({ value, parent, key, stack }) => {
    if (stack.length === 1 && key === "chatThreads") {
      if (complete || !Array.isArray(value)) {
        throw new Error("Invalid chat thread snapshot array");
      }
      complete = true;
      return;
    }
    if (
      !Array.isArray(parent) ||
      !value ||
      typeof value !== "object" ||
      Array.isArray(value)
    ) {
      throw new Error("Invalid chat thread snapshot row");
    }
    // Selecting the array itself keeps its children alive until the closing
    // bracket. Release each child as soon as the parser finishes it.
    parent.pop();
    batch.push({ ...value, threadId: value.id });
    if (batch.length === batchSize) {
      flush();
    }
  };

  const archive = byteStream([compressed]).pipeThrough(
    new DecompressionStream("gzip"),
  );
  for await (const chunk of archive) {
    signal.throwIfAborted();
    parser.write(chunk);
  }
  if (!parser.isEnded) {
    parser.end();
  }
  if (!complete) {
    throw new Error("Missing chat thread snapshot array");
  }
  flush();
  const cursor = JSON.stringify({ latestEventId, latestSeqId });
  const end = chunks.length ? "]," : '{"chatThreads":[],';
  chunks.push(Buffer.from(end + cursor.slice(1)));
  const headers = new Headers({ "Content-Type": "application/json" });
  // Allow the event query to use the same head without parsing the list again.
  if (latestSeqId !== null) {
    headers.set(snapshotSequenceHeader, String(latestSeqId));
  }
  return new Response(byteStream(chunks), { headers });
}

export type ThreadReplies = Map<string, readonly Uint8Array[]>;

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

// Preserve the SDK's ordering and metadata. Only the two values in the
// matched result need a streaming representation.
function* fields(
  value: Record<string, unknown>,
  replacements: ReadonlyMap<string, Iterable<Uint8Array>>,
): Generator<Uint8Array> {
  let prefix = "{";
  for (const [key, item] of Object.entries(value)) {
    const field = prefix + JSON.stringify(key) + ":";
    const replacement = replacements.get(key);
    if (replacement) {
      yield Buffer.from(field);
      yield* replacement;
    } else {
      yield Buffer.from(field + JSON.stringify(item));
    }
    prefix = ",";
  }
  yield Buffer.from("}");
}

function escaped(value: string) {
  return JSON.stringify(value).slice(1, -1);
}

function* threadBody(
  snapshot: readonly Uint8Array[],
  end: string,
  asText: boolean,
): Generator<Uint8Array> {
  const start = '{"snapshot":';
  if (!asText) {
    yield Buffer.from(start);
    yield* snapshot;
    yield Buffer.from(end);
    return;
  }
  yield Buffer.from('[{"type":"text","text":"' + escaped(start));
  const decoder = new TextDecoder("utf-8", { fatal: true });
  for (const chunk of snapshot) {
    yield Buffer.from(escaped(decoder.decode(chunk, { stream: true })));
  }
  yield Buffer.from(escaped(decoder.decode() + end) + '"}]');
}

function* expandMessage(
  parts: Uint8Array[],
  replies: ThreadReplies,
  sse: boolean,
): Generator<Uint8Array> {
  // A legacy batch can interleave other results and keep-alive frames. Do
  // not forward a reference if the SDK changes the shape of a staged reply.
  const line = Buffer.concat(parts);
  const staged = Array.from(replies).find(([reference]) => {
    return line.includes(reference);
  });
  if (!staged) {
    yield line;
    return;
  }
  const [reference, snapshot] = staged;
  const prefix = sse ? "data: " : "";
  const text = new TextDecoder("utf-8", { fatal: true }).decode(line);
  const message: unknown = JSON.parse(text.slice(prefix.length));
  if (!text.startsWith(prefix) || !record(message) || !record(message.result)) {
    throw new Error("Invalid MCP thread reply");
  }
  const { content, structuredContent } = message.result;
  if (
    !Array.isArray(content) ||
    content.length !== 1 ||
    !record(content[0]) ||
    content[0].type !== "text" ||
    content[0].text !== reference ||
    !record(structuredContent) ||
    structuredContent.snapshot !== null
  ) {
    throw new Error("Invalid MCP thread result");
  }
  replies.delete(reference);
  const { snapshot: _, ...page } = structuredContent;
  const end = "," + JSON.stringify(page).slice(1);
  const result = fields(
    message.result,
    new Map([
      ["content", threadBody(snapshot, end, true)],
      ["structuredContent", threadBody(snapshot, end, false)],
    ]),
  );
  if (prefix) {
    yield Buffer.from(prefix);
  }
  yield* fields(message, new Map([["result", result]]));
  if (sse) {
    yield Buffer.from("\n");
  }
}

// The SDK emits one JSON document or one data line per SSE message. Reads
// may split a code point or contain several lines, including other tools.
export async function* streamThreadReplies(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  replies: ThreadReplies,
  sse: boolean,
): AsyncGenerator<Uint8Array, void> {
  let pending: Uint8Array[] = [];
  while (true) {
    const next = await reader.read();
    if (next.done) {
      break;
    }
    if (!replies.size && !pending.length) {
      yield next.value;
      continue;
    }
    let bytes = next.value;
    while (sse && bytes.length) {
      const newline = bytes.indexOf(10);
      if (newline === -1) {
        break;
      }
      pending.push(bytes.subarray(0, newline + 1));
      yield* expandMessage(pending, replies, true);
      pending = [];
      bytes = bytes.subarray(newline + 1);
    }
    if (bytes.length) {
      pending.push(bytes);
    }
  }
  if (pending.length) {
    yield* expandMessage(pending, replies, sse);
  }
}
