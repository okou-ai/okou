// Wire protocol for remote `exec` streams carried over an `okou pipe` stream.
//
// Client -> Host: one UTF-8 JSON line (`RemoteExecRequest\n`), followed by END.
// Host -> Client: length-prefixed binary messages:
//   [tag: u8][payloadLength: u32 BE][payload: payloadLength bytes]

export const REMOTE_PIPE_PORT = 1;
export const DEFAULT_DISPLAY_MAX_BYTES = 16 * 1024;
export const DEFAULT_TRANSFER_MAX_BYTES = 2 * 1024 * 1024;
export const DEFAULT_EXEC_WAIT_SECONDS = 15;
export const MAX_EXEC_REQUEST_BYTES = 128 * 1024;

export const EXEC_MSG = {
  STARTED: 0x01,
  STDOUT: 0x02,
  STDERR: 0x03,
  TRUNCATED: 0x04,
  EXITED: 0x05,
  ERROR: 0x06,
} as const;

export type ExecMsgTag = (typeof EXEC_MSG)[keyof typeof EXEC_MSG];

export interface RemoteExecRequest {
  readonly jobId: string;
  readonly command: string;
  readonly cwd?: string;
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
  readonly maxTransferBytes: number;
}

export interface RemoteExecStarted {
  readonly pid: number;
  readonly remoteStdoutPath: string;
  readonly remoteStderrPath: string;
}

export interface RemoteExecTruncated {
  readonly stream: "stdout" | "stderr";
  readonly bytesSent: number;
  readonly remotePath: string;
}

export interface RemoteExecExited {
  readonly exitCode: number | null;
  readonly signal: string | null;
  readonly stdoutBytes: number;
  readonly stderrBytes: number;
  readonly stdoutTruncated: boolean;
  readonly stderrTruncated: boolean;
  readonly remoteStdoutPath: string | null;
  readonly remoteStderrPath: string | null;
}

export interface RemoteExecError {
  readonly message: string;
}

export type RemoteJobState = "running" | "exited" | "failed";

export interface RemoteJobStatus {
  readonly jobId: string;
  readonly connectionId: string;
  readonly pid: number | null;
  readonly state: RemoteJobState;
  readonly exitCode: number | null;
  readonly signal: string | null;
  readonly stdoutBytes: number;
  readonly stderrBytes: number;
  readonly stdoutTruncatedRemote: boolean;
  readonly stderrTruncatedRemote: boolean;
  readonly remoteStdoutPath: string | null;
  readonly remoteStderrPath: string | null;
  readonly startedAt: string;
  readonly finishedAt: string | null;
  readonly error: string | null;
}

export interface DecodedExecMessage {
  readonly tag: number;
  readonly payload: Uint8Array;
}

const MSG_HEADER_BYTES = 5;
const MAX_MSG_PAYLOAD_BYTES = 4 * 1024 * 1024;
const UTF8_ENCODER = new TextEncoder();
const UTF8_DECODER = new TextDecoder();

export function encodeExecMessage(
  tag: ExecMsgTag,
  payload: Uint8Array,
): Uint8Array {
  const frame = new Uint8Array(MSG_HEADER_BYTES + payload.byteLength);
  const view = new DataView(frame.buffer);
  view.setUint8(0, tag);
  view.setUint32(1, payload.byteLength, false);
  frame.set(payload, MSG_HEADER_BYTES);
  return frame;
}

export function encodeExecJson(tag: ExecMsgTag, value: unknown): Uint8Array {
  return encodeExecMessage(tag, UTF8_ENCODER.encode(JSON.stringify(value)));
}

export function decodeExecJson<T>(payload: Uint8Array): T {
  return JSON.parse(UTF8_DECODER.decode(payload)) as T;
}

/** Incrementally decodes length-prefixed exec messages across arbitrary stream chunks. */
export class ExecMessageDecoder {
  private buffer: Uint8Array = new Uint8Array(0);

  push(chunk: Uint8Array): DecodedExecMessage[] {
    if (chunk.byteLength === 0) return [];
    const combined = new Uint8Array(this.buffer.byteLength + chunk.byteLength);
    combined.set(this.buffer, 0);
    combined.set(chunk, this.buffer.byteLength);
    this.buffer = combined;

    const messages: DecodedExecMessage[] = [];
    let offset = 0;
    while (this.buffer.byteLength - offset >= MSG_HEADER_BYTES) {
      const view = new DataView(
        this.buffer.buffer,
        this.buffer.byteOffset + offset,
        MSG_HEADER_BYTES,
      );
      const tag = view.getUint8(0);
      const length = view.getUint32(1, false);
      if (length > MAX_MSG_PAYLOAD_BYTES) {
        throw new Error(`Exec message payload too large (${length} bytes)`);
      }
      if (this.buffer.byteLength - offset < MSG_HEADER_BYTES + length) {
        break;
      }
      const payload = this.buffer.slice(
        offset + MSG_HEADER_BYTES,
        offset + MSG_HEADER_BYTES + length,
      );
      messages.push({ tag, payload });
      offset += MSG_HEADER_BYTES + length;
    }
    if (offset > 0) {
      this.buffer = this.buffer.slice(offset);
    }
    return messages;
  }
}

const JOB_ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;

export function parseRemoteExecRequest(raw: string): RemoteExecRequest | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (typeof parsed !== "object" || parsed === null) return null;
  const record = parsed as Record<string, unknown>;
  if (
    typeof record.jobId !== "string" ||
    !JOB_ID_PATTERN.test(record.jobId) ||
    typeof record.command !== "string" ||
    record.command.length === 0 ||
    typeof record.maxTransferBytes !== "number" ||
    !Number.isInteger(record.maxTransferBytes) ||
    record.maxTransferBytes < 0
  ) {
    return null;
  }
  if (
    record.cwd !== undefined &&
    (typeof record.cwd !== "string" || record.cwd.length === 0)
  ) {
    return null;
  }
  let reason: string | undefined;
  if (record.reason !== undefined) {
    if (typeof record.reason !== "string" || record.reason.length > 512) {
      return null;
    }
    const trimmed = record.reason.trim();
    if (trimmed.length > 0) {
      reason = trimmed;
    }
  }
  let threadId: string | undefined;
  if (record.threadId !== undefined) {
    if (typeof record.threadId !== "string" || record.threadId.length > 256) {
      return null;
    }
    const trimmed = record.threadId.trim();
    if (trimmed.length > 0) {
      threadId = trimmed;
    }
  }
  let threadTitle: string | undefined;
  if (record.threadTitle !== undefined) {
    if (
      typeof record.threadTitle !== "string" ||
      record.threadTitle.length > 512
    ) {
      return null;
    }
    const trimmed = record.threadTitle.trim();
    if (trimmed.length > 0) {
      threadTitle = trimmed;
    }
  }
  return {
    jobId: record.jobId,
    command: record.command,
    ...(record.cwd !== undefined ? { cwd: record.cwd } : {}),
    ...(reason !== undefined ? { reason } : {}),
    ...(threadId !== undefined ? { threadId } : {}),
    ...(threadTitle !== undefined ? { threadTitle } : {}),
    maxTransferBytes: record.maxTransferBytes,
  };
}
