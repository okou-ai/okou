import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import { delay } from "signal-timers";
import { discriminatedUnion, literal, object, string } from "zod";
import { now } from "./time.ts";
import {
  createDeferredPromise,
  detach,
  jsonParseOr,
  Reason,
  type DeferredPromise,
} from "../signals/utils.ts";

const PIPE_PROTOCOL_VERSION = 1;
const FRAME_HEADER_BYTES = 9;
const MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
const EXPIRY_SAFETY_MARGIN_MS = 10_000;
const DEFAULT_REQUEST_TIMEOUT_MS = 16_000;
const DEFAULT_WAKE_RETRY_DELAYS_MS = [2500, 6500] as const;

const FRAME = {
  OPEN: 0x01,
  OPEN_OK: 0x02,
  DATA: 0x03,
  WINDOW: 0x04,
  END: 0x05,
  RST: 0x06,
  ACK: 0x07,
  RESUME: 0x08,
} as const;

type FrameType = (typeof FRAME)[keyof typeof FRAME];

export type DirectoryPipeSocketFactory = (url: string) => WebSocket;

export interface DirectoryPipeGrant {
  readonly pipeId: string;
  readonly sub: string;
  readonly port: number;
  readonly exp: number;
  readonly clientSig: string;
  readonly relayUrl: string;
}

export type DirectoryPipeErrorCode =
  "permission-denied" | "not-found" | "timeout" | "failed";

export type DirectoryPipeOutcome =
  | { readonly ok: true; readonly listing: WorkspaceDirectoryListing }
  | {
      readonly ok: false;
      readonly code: DirectoryPipeErrorCode;
      readonly transportFailed?: boolean;
    };

export interface DirectoryPipeSessionOptions {
  readonly socketFactory?: DirectoryPipeSocketFactory;
  readonly requestTimeoutMs?: number;
  readonly wakeRetryDelaysMs?: readonly number[];
}

const directoryPipeResponseSchema = discriminatedUnion("ok", [
  object({
    ok: literal(true),
    listing: workspaceDirectoryListingSchema,
  }),
  object({
    ok: literal(false),
    error: object({
      code: string(),
      message: string(),
    }),
  }),
]);

const relayControlMessageSchema = object({
  type: string(),
  reason: string().optional(),
});

interface ActiveDirectoryStream {
  readonly streamId: number;
  readonly requestPayload: Uint8Array;
  readonly chunks: Uint8Array[];
  totalBytes: number;
  opened: boolean;
  readonly deferred: DeferredPromise<DirectoryPipeOutcome>;
}

function encodeUtf8(value: string): Uint8Array {
  return new TextEncoder().encode(value);
}

function decodeUtf8(bytes: Uint8Array): string {
  return new TextDecoder().decode(bytes);
}

function encodeFrame(
  type: FrameType,
  streamId: number,
  seq: number,
  payload: Uint8Array = new Uint8Array(0),
): Uint8Array<ArrayBuffer> {
  const frame = new Uint8Array(FRAME_HEADER_BYTES + payload.byteLength);
  const view = new DataView(frame.buffer);
  view.setUint8(0, type);
  view.setUint32(1, streamId >>> 0, false);
  view.setUint32(5, seq >>> 0, false);
  frame.set(payload, FRAME_HEADER_BYTES);
  return frame;
}

function encodeUint32(value: number): Uint8Array {
  const bytes = new Uint8Array(4);
  new DataView(bytes.buffer).setUint32(0, value >>> 0, false);
  return bytes;
}

function decodeFrame(data: ArrayBuffer): {
  readonly type: number;
  readonly streamId: number;
  readonly seq: number;
  readonly payload: Uint8Array;
} | null {
  if (data.byteLength < FRAME_HEADER_BYTES) {
    return null;
  }
  const bytes = new Uint8Array(data);
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  return {
    type: view.getUint8(0),
    streamId: view.getUint32(1, false),
    seq: view.getUint32(5, false),
    payload: bytes.subarray(FRAME_HEADER_BYTES),
  };
}

function concatBytes(
  chunks: readonly Uint8Array[],
  totalBytes: number,
): Uint8Array {
  const combined = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return combined;
}

function mapPipeDirectoryErrorCode(code: string): DirectoryPipeErrorCode {
  if (code === "permission_denied") {
    return "permission-denied";
  }
  if (code === "invalid_arguments") {
    return "not-found";
  }
  if (code === "command_timeout" || code === "timeout") {
    return "timeout";
  }
  return "failed";
}

export function buildDirectoryPipeClientUrl(grant: DirectoryPipeGrant): string {
  const base = grant.relayUrl.replace(/\/+$/, "");
  const query = new URLSearchParams({
    role: "client",
    sub: grant.sub,
    port: String(grant.port),
    exp: String(grant.exp),
    sig: grant.clientSig,
  });
  return `${base}/v1/pipes/${grant.pipeId}?${query.toString()}`;
}

/**
 * Browser-side client session for the v1 `okou pipe` `directories` service.
 * Keeps one paired relay connection per active folder-picker device so
 * navigating folders reuses the same tunnel without re-waking the host.
 */
export class DirectoryPipeSession {
  readonly connectionId: string;
  readonly grant: DirectoryPipeGrant;
  private readonly socket: WebSocket;
  private readonly requestTimeoutMs: number;
  private readonly wakeRetryDelaysMs: readonly number[];
  private readonly pairedWaiters = new Set<(paired: boolean) => void>();
  private readonly activeStreams = new Map<number, ActiveDirectoryStream>();
  private paired = false;
  private closed = false;
  private sendSeq = 0;
  private recvSeq = 0;
  private nextStreamId = 1;

  constructor(
    connectionId: string,
    grant: DirectoryPipeGrant,
    options: DirectoryPipeSessionOptions = {},
  ) {
    this.connectionId = connectionId;
    this.grant = grant;
    this.requestTimeoutMs =
      options.requestTimeoutMs ?? DEFAULT_REQUEST_TIMEOUT_MS;
    this.wakeRetryDelaysMs =
      options.wakeRetryDelaysMs ?? DEFAULT_WAKE_RETRY_DELAYS_MS;
    const createSocket =
      options.socketFactory ??
      ((url: string) => {
        return new WebSocket(url);
      });
    this.socket = createSocket(buildDirectoryPipeClientUrl(grant));
    this.socket.binaryType = "arraybuffer";
    this.socket.addEventListener("message", this.handleMessage);
    this.socket.addEventListener("error", this.handleDisconnect);
    this.socket.addEventListener("close", this.handleDisconnect);
  }

  isReusable(): boolean {
    if (this.closed) {
      return false;
    }
    if (
      this.socket.readyState === WebSocket.CLOSING ||
      this.socket.readyState === WebSocket.CLOSED
    ) {
      return false;
    }
    return now() + EXPIRY_SAFETY_MARGIN_MS < this.grant.exp * 1000;
  }

  close(): void {
    if (!this.closed && this.socket.readyState === WebSocket.OPEN) {
      this.socket.send(
        JSON.stringify({ type: "close", reason: "Directory browser closed" }),
      );
    }
    this.terminate("failed", true);
  }

  async list(
    path: string | null,
    parentSignal: AbortSignal,
    retryWake?: (retrySignal: AbortSignal) => Promise<void>,
  ): Promise<DirectoryPipeOutcome> {
    parentSignal.throwIfAborted();
    if (!this.isReusable()) {
      return { ok: false, code: "failed", transportFailed: true };
    }

    const requestSignal = AbortSignal.any([
      parentSignal,
      AbortSignal.timeout(this.requestTimeoutMs),
    ]);

    const pairedOk = await this.waitForPaired(requestSignal, retryWake);
    parentSignal.throwIfAborted();
    if (!pairedOk) {
      if (requestSignal.aborted) {
        return { ok: false, code: "timeout", transportFailed: true };
      }
      return { ok: false, code: "failed", transportFailed: true };
    }

    const streamId = this.nextStreamId;
    this.nextStreamId += 2;
    const payloadJson = JSON.stringify(path ? { path } : {});
    const stream: ActiveDirectoryStream = {
      streamId,
      requestPayload: encodeUtf8(`${payloadJson}\n`),
      chunks: [],
      totalBytes: 0,
      opened: false,
      deferred: createDeferredPromise<DirectoryPipeOutcome>(requestSignal),
    };
    this.activeStreams.set(streamId, stream);

    const openPayload = encodeUtf8(
      JSON.stringify({
        v: PIPE_PROTOCOL_VERSION,
        port: this.grant.port,
        service: "directories",
      }),
    );
    if (!this.sendSequenced(FRAME.OPEN, streamId, openPayload)) {
      this.activeStreams.delete(streamId);
      stream.deferred.resolve({
        ok: false,
        code: "failed",
        transportFailed: true,
      });
      return { ok: false, code: "failed", transportFailed: true };
    }

    const [settled] = await Promise.allSettled([stream.deferred.promise]);
    if (this.activeStreams.delete(streamId)) {
      this.sendSequenced(
        FRAME.RST,
        streamId,
        encodeUtf8("Directory browse cancelled"),
      );
    }
    parentSignal.throwIfAborted();
    if (settled.status === "rejected") {
      return { ok: false, code: "timeout", transportFailed: true };
    }
    return settled.value;
  }

  private async waitForPaired(
    requestSignal: AbortSignal,
    retryWake?: (retrySignal: AbortSignal) => Promise<void>,
  ): Promise<boolean> {
    if (this.paired) {
      return !this.closed;
    }
    if (this.closed || requestSignal.aborted) {
      return false;
    }

    const waitDeferred = createDeferredPromise<boolean>(requestSignal);
    const onPaired = (ok: boolean) => {
      if (!waitDeferred.settled()) {
        waitDeferred.resolve(ok);
      }
    };
    this.pairedWaiters.add(onPaired);

    if (retryWake) {
      for (const delayMs of this.wakeRetryDelaysMs) {
        detach(
          this.scheduleWakeRetry(delayMs, retryWake, requestSignal),
          Reason.Deferred,
          "directory-pipe-wake-retry",
        );
      }
    }

    const [settled] = await Promise.allSettled([waitDeferred.promise]);
    this.pairedWaiters.delete(onPaired);
    return settled.status === "fulfilled" ? settled.value : false;
  }

  private async scheduleWakeRetry(
    delayMs: number,
    retryWake: (retrySignal: AbortSignal) => Promise<void>,
    requestSignal: AbortSignal,
  ): Promise<void> {
    const [waited] = await Promise.allSettled([
      delay(delayMs, { signal: requestSignal }),
    ]);
    if (
      waited.status !== "fulfilled" ||
      this.paired ||
      this.closed ||
      requestSignal.aborted
    ) {
      return;
    }
    await retryWake(requestSignal);
  }

  private readonly handleMessage = (event: MessageEvent): void => {
    if (this.closed) {
      return;
    }
    if (typeof event.data === "string") {
      this.handleControlText(event.data);
      return;
    }
    if (event.data instanceof ArrayBuffer) {
      this.handleBinaryFrame(event.data);
    }
  };

  private readonly handleDisconnect = (): void => {
    this.terminate("failed", true);
  };

  private handleControlText(raw: string): void {
    const parsed = relayControlMessageSchema.safeParse(jsonParseOr(raw, null));
    if (!parsed.success) {
      return;
    }
    const { type } = parsed.data;
    if (type === "ping") {
      if (this.socket.readyState === WebSocket.OPEN) {
        this.socket.send(JSON.stringify({ type: "pong" }));
      }
      return;
    }
    if (type === "paired") {
      this.paired = true;
      this.sendUnsequenced(FRAME.RESUME, encodeUint32(this.recvSeq));
      const waiters = [...this.pairedWaiters];
      this.pairedWaiters.clear();
      for (const resolveWaiter of waiters) {
        resolveWaiter(true);
      }
      return;
    }
    if (type === "peer_left" || type === "close" || type === "closed") {
      this.terminate("failed", true);
    }
  }

  private handleBinaryFrame(data: ArrayBuffer): void {
    const frame = decodeFrame(data);
    if (!frame) {
      return;
    }
    if (frame.type === FRAME.ACK || frame.type === FRAME.RESUME) {
      return;
    }
    if (frame.seq !== this.recvSeq) {
      return;
    }
    this.recvSeq = (this.recvSeq + 1) >>> 0;

    const stream = this.activeStreams.get(frame.streamId);
    if (!stream) {
      return;
    }

    if (frame.type === FRAME.OPEN_OK) {
      if (stream.opened) {
        return;
      }
      stream.opened = true;
      if (
        !this.sendSequenced(
          FRAME.DATA,
          stream.streamId,
          stream.requestPayload,
        ) ||
        !this.sendSequenced(FRAME.END, stream.streamId)
      ) {
        this.finishStream(stream, {
          ok: false,
          code: "failed",
          transportFailed: true,
        });
      }
      return;
    }

    if (frame.type === FRAME.DATA) {
      if (stream.totalBytes + frame.payload.byteLength > MAX_RESPONSE_BYTES) {
        this.sendSequenced(
          FRAME.RST,
          stream.streamId,
          encodeUtf8("Directory response too large"),
        );
        this.finishStream(stream, { ok: false, code: "failed" });
        return;
      }
      stream.chunks.push(frame.payload);
      stream.totalBytes += frame.payload.byteLength;
      return;
    }

    if (frame.type === FRAME.END) {
      this.sendUnsequenced(FRAME.ACK, encodeUint32(this.recvSeq));
      const text = decodeUtf8(concatBytes(stream.chunks, stream.totalBytes));
      const parsed = directoryPipeResponseSchema.safeParse(
        jsonParseOr(text.trim(), null),
      );
      if (!parsed.success) {
        this.finishStream(stream, { ok: false, code: "failed" });
        return;
      }
      if (parsed.data.ok) {
        this.finishStream(stream, {
          ok: true,
          listing: parsed.data.listing,
        });
        return;
      }
      this.finishStream(stream, {
        ok: false,
        code: mapPipeDirectoryErrorCode(parsed.data.error.code),
      });
      return;
    }

    if (frame.type === FRAME.RST) {
      this.finishStream(stream, { ok: false, code: "failed" });
    }
  }

  private finishStream(
    stream: ActiveDirectoryStream,
    outcome: DirectoryPipeOutcome,
  ): void {
    this.activeStreams.delete(stream.streamId);
    if (!stream.deferred.settled()) {
      stream.deferred.resolve(outcome);
    }
  }

  private sendSequenced(
    type: FrameType,
    streamId: number,
    payload: Uint8Array = new Uint8Array(0),
  ): boolean {
    if (this.closed || this.socket.readyState !== WebSocket.OPEN) {
      return false;
    }
    const seq = this.sendSeq;
    this.sendSeq = (this.sendSeq + 1) >>> 0;
    this.socket.send(encodeFrame(type, streamId, seq, payload));
    return true;
  }

  private sendUnsequenced(type: FrameType, payload: Uint8Array): void {
    if (this.closed || this.socket.readyState !== WebSocket.OPEN) {
      return;
    }
    this.socket.send(encodeFrame(type, 0, 0, payload));
  }

  private terminate(
    code: DirectoryPipeErrorCode,
    transportFailed: boolean,
  ): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.socket.removeEventListener("message", this.handleMessage);
    this.socket.removeEventListener("error", this.handleDisconnect);
    this.socket.removeEventListener("close", this.handleDisconnect);
    const waiters = [...this.pairedWaiters];
    this.pairedWaiters.clear();
    for (const resolveWaiter of waiters) {
      resolveWaiter(false);
    }
    for (const stream of this.activeStreams.values()) {
      if (!stream.deferred.settled()) {
        stream.deferred.resolve({ ok: false, code, transportFailed });
      }
    }
    this.activeStreams.clear();
    if (
      this.socket.readyState === WebSocket.CONNECTING ||
      this.socket.readyState === WebSocket.OPEN
    ) {
      this.socket.close();
    }
  }
}
