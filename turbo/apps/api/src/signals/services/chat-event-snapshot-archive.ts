import { createHash } from "node:crypto";
import { addAbortSignal, Readable } from "node:stream";
import { createGunzip } from "node:zlib";

import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";

import { joinAllInOrder, onRejection, safeSync } from "../utils";
import {
  ChatEventSnapshotProjectionError,
  decodeChatEventSnapshotBody,
  validateChatEventSnapshotRows,
} from "./chat-event-snapshot-body.service";
import { createArchiveIdNormalizer } from "./chat-event-snapshot-duplicate-id-normalization";

type SnapshotDecodeFailureClass =
  "checksum" | "gzip" | "raw_row" | "projection" | "prefix" | "terminal";

export class SnapshotDecodeFailure extends Error {
  constructor(
    readonly failureClass: SnapshotDecodeFailureClass,
    readonly projectionFailure?: ChatEventSnapshotProjectionError,
  ) {
    super("Chat Event Snapshot decode failed");
    this.name = "SnapshotDecodeFailure";
  }
}

interface SnapshotPrefix {
  readonly objectKey: string;
  readonly lastSeqId: number;
  readonly terminalSeqId: number | null;
  readonly terminalEventId: string | null;
}

const BLOCK_BYTES = 64 * 1024;

function* compressedBlocks(compressed: Buffer) {
  for (let offset = 0; offset < compressed.length; offset += BLOCK_BYTES) {
    yield compressed.subarray(offset, offset + BLOCK_BYTES);
  }
}

/** Split bytes before decoding so a partial UTF-8 character stays with its line. */
async function* snapshotBatches(compressed: Buffer, signal: AbortSignal) {
  signal.throwIfAborted();
  const input = Readable.from(compressedBlocks(compressed), {
    objectMode: false,
  });
  const decoded = input.pipe(
    addAbortSignal(signal, createGunzip({ chunkSize: BLOCK_BYTES })),
  );
  const pending: Buffer[] = [];
  for await (const chunk of decoded) {
    signal.throwIfAborted();
    if (!Buffer.isBuffer(chunk)) {
      throw new SnapshotDecodeFailure("gzip");
    }
    const end = chunk.lastIndexOf(10) + 1;
    if (end === 0) {
      pending.push(chunk);
      continue;
    }
    const complete = chunk.subarray(0, end);
    const bytes = pending.length
      ? Buffer.concat([...pending, complete])
      : complete;
    pending.length = 0;
    if (end < chunk.length) {
      pending.push(chunk.subarray(end));
    }
    const parsed = safeSync(() => {
      return decodeChatEventSnapshotBody(bytes);
    });
    if ("error" in parsed) {
      throw new SnapshotDecodeFailure("raw_row");
    }
    yield { bytes, rows: parsed.ok };
  }
  if (pending.length) {
    throw new SnapshotDecodeFailure("raw_row");
  }
}

// The immutable key contains the digest of the final gzip. Keep compressed
// bytes for publication, never the full decompressed prefix or encoded tail.
function archiveGzip() {
  const stream = new CompressionStream("gzip");
  const writer = stream.writable.getWriter();

  async function finish<T>(writing: Promise<T>, signal: AbortSignal) {
    const complete = async () => {
      const value = await writing;
      signal.throwIfAborted();
      await writer.close();
      return value;
    };
    const [value, bytes] = await joinAllInOrder(
      [
        onRejection(complete(), (error) => {
          return writer.abort(error);
        }),
        new Response(stream.readable).arrayBuffer(),
      ],
      signal,
    );
    return { value, compressed: Buffer.from(bytes) };
  }

  async function writeRows(rows: readonly ChatEventRow[], signal: AbortSignal) {
    validateChatEventSnapshotRows(rows);
    let text = "";
    let bytes = 0;
    for (const row of rows) {
      const line = JSON.stringify(row) + "\n";
      text += line;
      bytes += Buffer.byteLength(line);
      if (bytes >= BLOCK_BYTES) {
        await writer.write(Buffer.from(text));
        signal.throwIfAborted();
        text = "";
        bytes = 0;
      }
    }
    if (text) {
      await writer.write(Buffer.from(text));
      signal.throwIfAborted();
    }
  }

  return { writer, writeRows, finish };
}

/** Consume the entire stream before trusting a result, including its final cursor. */
export async function* validatedSnapshotBatches(
  chatThreadId: string,
  compressed: Buffer,
  source: SnapshotPrefix,
  signal: AbortSignal,
) {
  const digest = /-([0-9a-f]{64})\.ndjson\.gz$/u.exec(source.objectKey)?.[1];
  if (
    !digest ||
    createHash("sha256").update(compressed).digest("hex") !== digest
  ) {
    throw new SnapshotDecodeFailure("checksum");
  }
  let seqId: number | null = null;
  let eventId: string | null = null;
  for await (const { bytes, rows } of snapshotBatches(compressed, signal)) {
    const validated = safeSync(() => {
      return validateChatEventSnapshotRows(rows);
    });
    if ("error" in validated) {
      throw new SnapshotDecodeFailure(
        "projection",
        validated.error instanceof ChatEventSnapshotProjectionError
          ? validated.error
          : undefined,
      );
    }
    for (const row of rows) {
      if (
        row.chatThreadId !== chatThreadId ||
        (seqId !== null && row.seqId <= seqId) ||
        row.seqId > source.lastSeqId
      ) {
        throw new SnapshotDecodeFailure("prefix");
      }
      seqId = row.seqId;
      eventId = row.id;
    }
    yield { bytes, rows };
  }
  if (
    (seqId ?? 0) !== source.terminalSeqId ||
    eventId !== source.terminalEventId
  ) {
    throw new SnapshotDecodeFailure("terminal");
  }
}

export function createChatEventArchive(chatThreadId: string) {
  const ids = createArchiveIdNormalizer(chatThreadId);
  const output = archiveGzip();

  async function copyPrefix(
    compressed: Buffer,
    source: SnapshotPrefix,
    signal: AbortSignal,
  ) {
    for await (const { bytes, rows } of validatedSnapshotBatches(
      chatThreadId,
      compressed,
      source,
      signal,
    )) {
      for (const row of rows) {
        ids.observe(row);
      }
      // Preserve original NDJSON bytes, including whitespace and property order.
      await output.writer.write(bytes);
      signal.throwIfAborted();
    }
  }

  async function append(rows: readonly ChatEventRow[], signal: AbortSignal) {
    signal.throwIfAborted();
    for (const row of rows) {
      ids.observe(row);
    }
    await output.writeRows(rows, signal);
  }

  async function finish<T>(writing: Promise<T>, signal: AbortSignal) {
    const { value, compressed } = await output.finish(writing, signal);
    const normalization = ids.stats();
    if (normalization.conflictingEventIds === 0) {
      return { value, compressed, normalization };
    }

    // A late collision can change an earlier ID and subsequent revocations.
    // Replay the same compressed bytes without re-reading mutable SQL pages.
    const normalized = archiveGzip();
    const rewrite = async () => {
      for await (const batch of snapshotBatches(compressed, signal)) {
        await normalized.writeRows(batch.rows.map(ids.normalize), signal);
      }
    };
    const result = await normalized.finish(rewrite(), signal);
    return { value, compressed: result.compressed, normalization: ids.stats() };
  }

  return { copyPrefix, append, finish };
}
