/**
 * `svc:exec` client: `POST /v1/exec` with `Upgrade: okou-exec/1`, then
 * full-duplex exec messages on the same stream.
 */
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  MAX_EXEC_PAYLOAD_BYTES,
  encodeExecMessage,
} from "./exec-codec";
import { decodeJson } from "./protocol";
import { encodeRequestHead, readResponseHead, requestHeaders } from "./http";
import { NodeTunnelError, type NodeTunnelSession } from "./session";

const encoder = new TextEncoder();
// Bytes of stdout/stderr buffered locally before the tunnel stream stops
// being read, which in turn stops the node from reading the child's pipes.
const OUTPUT_HIGH_WATER_BYTES = 1024 * 1024;

export interface NodeExecExit {
  readonly code: number | null;
  readonly signal: string | null;
  readonly timedOut: boolean;
  /** Script output totals, including bytes past `maxTransferBytes`. */
  readonly stdoutBytes?: number;
  readonly stderrBytes?: number;
}

/** A script's process and the files on the node that hold its output. */
export interface NodeExecStarted {
  readonly pid: number;
  readonly stdoutPath: string;
  readonly stderrPath: string;
}

/** A script stream reached `maxTransferBytes`; the rest stays in `path`. */
export interface NodeExecTruncated {
  readonly stream: "stdout" | "stderr";
  readonly bytesSent: number;
  readonly path: string;
}

export interface NodeExecChannel {
  readonly stdout: ReadableStream<Uint8Array>;
  readonly stderr: ReadableStream<Uint8Array>;
  writeStdin(chunk: Uint8Array): Promise<void>;
  closeStdin(): Promise<void>;
  signal(name: "INT" | "TERM" | "KILL"): Promise<void>;
  readonly exit: Promise<NodeExecExit>;
  cancel(): void;
}

export interface NodeExecRequest {
  readonly ticket: string;
  readonly argv?: string[];
  readonly script?: string;
  readonly cwd?: string;
  readonly env?: Record<string, string>;
  readonly timeoutMs?: number;
  /** Script output relayed per stream; the rest stays on the node. */
  readonly maxTransferBytes?: number;
  /** Shared budget for a completion preview of both script output files. */
  readonly previewBytes?: number;
  readonly onStarted?: (started: NodeExecStarted) => void;
  readonly onTruncated?: (truncated: NodeExecTruncated) => void;
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
  readonly signal?: AbortSignal;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function parseExit(payload: Uint8Array): NodeExecExit {
  const parsed = decodeJson(payload);
  if (!isRecord(parsed)) {
    throw new NodeTunnelError("protocol_error", "Malformed exec exit");
  }
  return {
    code: typeof parsed.code === "number" ? parsed.code : null,
    signal: typeof parsed.signal === "string" ? parsed.signal : null,
    timedOut: parsed.timedOut === true,
    ...(typeof parsed.stdoutBytes === "number"
      ? { stdoutBytes: parsed.stdoutBytes }
      : {}),
    ...(typeof parsed.stderrBytes === "number"
      ? { stderrBytes: parsed.stderrBytes }
      : {}),
  };
}

function parseStarted(payload: Uint8Array): NodeExecStarted {
  const parsed = decodeJson(payload);
  if (
    !isRecord(parsed) ||
    typeof parsed.pid !== "number" ||
    typeof parsed.stdoutPath !== "string" ||
    typeof parsed.stderrPath !== "string"
  ) {
    throw new NodeTunnelError("protocol_error", "Malformed exec start");
  }
  return {
    pid: parsed.pid,
    stdoutPath: parsed.stdoutPath,
    stderrPath: parsed.stderrPath,
  };
}

function parseTruncated(payload: Uint8Array): NodeExecTruncated {
  const parsed = decodeJson(payload);
  if (
    !isRecord(parsed) ||
    (parsed.stream !== "stdout" && parsed.stream !== "stderr") ||
    typeof parsed.bytesSent !== "number" ||
    typeof parsed.path !== "string"
  ) {
    throw new NodeTunnelError("protocol_error", "Malformed exec truncation");
  }
  return {
    stream: parsed.stream,
    bytesSent: parsed.bytesSent,
    path: parsed.path,
  };
}

function errorFromPayload(payload: Uint8Array): NodeTunnelError {
  const parsed = decodeJson(payload);
  const error =
    isRecord(parsed) && isRecord(parsed.error) ? parsed.error : parsed;
  if (
    isRecord(error) &&
    typeof error.code === "string" &&
    typeof error.message === "string"
  ) {
    return new NodeTunnelError(error.code, error.message);
  }
  return new NodeTunnelError("internal", "Exec request failed");
}

/** Output stream that reports when its local buffer drains below the mark. */
class OutputPipe {
  readonly readable: ReadableStream<Uint8Array>;
  private controller!: ReadableStreamDefaultController<Uint8Array>;
  private drainWaiters: Array<() => void> = [];
  private closed = false;

  constructor() {
    this.readable = new ReadableStream<Uint8Array>(
      {
        start: (controller) => {
          this.controller = controller;
        },
        pull: () => {
          for (const resolve of this.drainWaiters.splice(0)) resolve();
        },
        cancel: () => {
          this.closed = true;
          for (const resolve of this.drainWaiters.splice(0)) resolve();
        },
      },
      new ByteLengthQueuingStrategy({ highWaterMark: OUTPUT_HIGH_WATER_BYTES }),
    );
  }

  async push(chunk: Uint8Array): Promise<void> {
    if (this.closed) return;
    this.controller.enqueue(chunk);
    while (!this.closed && (this.controller.desiredSize ?? 1) <= 0) {
      await new Promise<void>((resolve) => {
        this.drainWaiters.push(resolve);
      });
    }
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.controller.close();
  }

  error(error: Error): void {
    if (this.closed) return;
    this.closed = true;
    this.controller.error(error);
  }
}

/**
 * Starts a command on the node. Cancelling resets the stream: that kills an
 * `argv` command, while a `script` keeps running like a terminal job and
 * stops only on `signal()`.
 */
export async function openNodeExec(
  session: NodeTunnelSession,
  request: NodeExecRequest,
): Promise<NodeExecChannel> {
  if ((request.argv === undefined) === (request.script === undefined)) {
    throw new NodeTunnelError(
      "bad_request",
      "Provide exactly one of argv or script",
    );
  }
  const stream = await session.openStream("svc:exec", {
    reason: request.reason,
    signal: request.signal,
    pipelined: true,
  });
  const body = encoder.encode(
    JSON.stringify({
      ...(request.argv ? { argv: request.argv } : { script: request.script }),
      ...(request.cwd === undefined ? {} : { cwd: request.cwd }),
      ...(request.env === undefined ? {} : { env: request.env }),
      ...(request.timeoutMs === undefined
        ? {}
        : { timeoutMs: request.timeoutMs }),
      ...(request.previewBytes === undefined
        ? {}
        : { previewBytes: request.previewBytes }),
      ...(request.maxTransferBytes === undefined
        ? {}
        : { maxTransferBytes: request.maxTransferBytes }),
    }),
  );
  const writer = stream.writable.getWriter();
  const reader = stream.readable.getReader();
  let exited = false;
  const cancel = () => {
    if (exited) return;
    stream.reset("cancelled", "Command cancelled by client");
  };
  const onAbort = () => {
    cancel();
  };
  request.signal?.addEventListener("abort", onAbort, { once: true });

  try {
    await writer.write(
      encodeRequestHead(
        "POST",
        "/v1/exec",
        requestHeaders(request.ticket, request, {
          Upgrade: "okou-exec/1",
          Connection: "Upgrade",
          "Content-Type": "application/json",
          "Content-Length": String(body.byteLength),
        }).filter(([name, value]) => {
          return !(name === "Connection" && value === "close");
        }),
      ),
    );
    await writer.write(body);
    const head = await readResponseHead(reader);
    if (head.status !== 101) {
      let payload = head.rest;
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        const merged = new Uint8Array(payload.byteLength + value.byteLength);
        merged.set(payload, 0);
        merged.set(value, payload.byteLength);
        payload = merged;
      }
      throw errorFromPayload(payload);
    }

    const stdout = new OutputPipe();
    const stderr = new OutputPipe();
    const decoderState = new ExecMessageDecoder();
    let resolveExit!: (exit: NodeExecExit) => void;
    let rejectExit!: (error: Error) => void;
    const exit = new Promise<NodeExecExit>((resolve, reject) => {
      resolveExit = resolve;
      rejectExit = reject;
    });
    // Callers that only await output still see failures via the streams.
    exit.catch(() => {
      return undefined;
    });

    const finish = (error: Error | null, result?: NodeExecExit) => {
      exited = true;
      request.signal?.removeEventListener("abort", onAbort);
      if (error) {
        stdout.error(error);
        stderr.error(error);
        rejectExit(error);
      } else if (result) {
        stdout.close();
        stderr.close();
        resolveExit(result);
      }
    };

    const pump = async () => {
      let pending: Uint8Array = head.rest;
      for (;;) {
        for (const message of decoderState.push(pending)) {
          switch (message.type) {
            case EXEC_MESSAGE.STARTED:
              request.onStarted?.(parseStarted(message.payload));
              break;
            case EXEC_MESSAGE.TRUNCATED:
              request.onTruncated?.(parseTruncated(message.payload));
              break;
            case EXEC_MESSAGE.STDOUT:
              await stdout.push(message.payload);
              break;
            case EXEC_MESSAGE.STDERR:
              await stderr.push(message.payload);
              break;
            case EXEC_MESSAGE.EXIT:
              finish(null, parseExit(message.payload));
              await writer.close().catch(() => {
                return undefined;
              });
              return;
            case EXEC_MESSAGE.ERROR:
              finish(errorFromPayload(message.payload));
              await writer.close().catch(() => {
                return undefined;
              });
              return;
            default:
              break;
          }
        }
        const { value, done } = await reader.read();
        if (done) {
          finish(
            new NodeTunnelError(
              "internal",
              "Node ended the command stream before exit",
            ),
          );
          return;
        }
        pending = value;
      }
    };
    void pump().catch((error: unknown) => {
      finish(
        error instanceof Error
          ? error
          : new NodeTunnelError("internal", String(error)),
      );
    });

    const writeMessage = async (type: number, payload?: Uint8Array) => {
      if (exited) return;
      await writer.write(encodeExecMessage(type, payload));
    };

    return {
      stdout: stdout.readable,
      stderr: stderr.readable,
      exit,
      writeStdin: async (chunk) => {
        for (
          let offset = 0;
          offset < chunk.byteLength;
          offset += MAX_EXEC_PAYLOAD_BYTES
        ) {
          await writeMessage(
            EXEC_MESSAGE.STDIN,
            chunk.subarray(offset, offset + MAX_EXEC_PAYLOAD_BYTES),
          );
        }
      },
      closeStdin: () => {
        return writeMessage(EXEC_MESSAGE.STDIN_EOF);
      },
      signal: (name) => {
        return writeMessage(EXEC_MESSAGE.SIGNAL, encoder.encode(name));
      },
      cancel,
    };
  } catch (error) {
    request.signal?.removeEventListener("abort", onAbort);
    stream.reset("cancelled", "Exec request failed");
    throw error;
  }
}
