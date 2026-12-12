/**
 * L3/L4 tunnel session: handshake, re-authentication, GOAWAY, and stream
 * multiplexing with per-stream and connection windows.
 */
import {
  CONNECTION_WINDOW_BYTES,
  FRAME,
  MAX_FRAME_PAYLOAD_BYTES,
  MAX_STREAMS,
  PROTOCOL_VERSION,
  STREAM_WINDOW_BYTES,
  WINDOW_UPDATE_THRESHOLD_BYTES,
  decodeGoaway,
  decodeJson,
  decodeReset,
  decodeUint32,
  encodeFrame,
  encodeJson,
  encodeUint32,
  type TunnelFrame,
} from "./frames";
import type { TunnelLink } from "./links";

export type NodeTunnelService = "svc:meta" | "svc:fs" | "svc:exec" | "tcp";

export interface NodeTunnelClientInfo {
  readonly kind: "web" | "cli";
  readonly version: string;
}

export interface NodeTunnelWelcome {
  readonly version: number;
  readonly nodeId: string;
  readonly kind: "desktop" | "gateway";
  readonly nodeVersion: string;
  readonly services: string[];
  readonly limits: {
    readonly maxStreams: number;
    readonly maxFramePayload: number;
    readonly streamWindow: number;
    readonly connectionWindow: number;
  };
  readonly sessionId: string;
  readonly ticketExp: number;
}

/** A protocol error with a code from docs/node-tunnel-protocol.md. */
export class NodeTunnelError extends Error {
  constructor(
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "NodeTunnelError";
  }
}

export interface NodeTunnelStream {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  reset(code: string, message: string): void;
}

/** Labels the node writes to the Desktop activity log for a stream. */
export interface NodeActivityLabels {
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
}

/** The labels that are set, keyed by their wire names. */
export function definedLabels(
  labels: NodeActivityLabels,
): Partial<Record<keyof NodeActivityLabels, string>> {
  return Object.fromEntries(
    Object.entries({
      reason: labels.reason,
      threadId: labels.threadId,
      threadTitle: labels.threadTitle,
    }).filter(([, value]) => {
      return value !== undefined;
    }),
  );
}

export interface NodeTunnelSession {
  readonly welcome: NodeTunnelWelcome;
  readonly closed: Promise<string>;
  openStream(
    target: string,
    options?: NodeActivityLabels & { readonly signal?: AbortSignal },
  ): Promise<NodeTunnelStream>;
  reauth(ticket: string): Promise<void>;
  close(reason?: string): void;
}

const HANDSHAKE_TIMEOUT_MS = 10_000;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function parseWelcome(
  value: Record<string, unknown>,
): NodeTunnelWelcome | null {
  const limits = value.limits;
  if (
    typeof value.version !== "number" ||
    typeof value.nodeId !== "string" ||
    (value.kind !== "desktop" && value.kind !== "gateway") ||
    typeof value.nodeVersion !== "string" ||
    !Array.isArray(value.services) ||
    !isRecord(limits) ||
    typeof value.sessionId !== "string" ||
    typeof value.ticketExp !== "number"
  ) {
    return null;
  }
  return {
    version: value.version,
    nodeId: value.nodeId,
    kind: value.kind,
    nodeVersion: value.nodeVersion,
    services: value.services.filter((service): service is string => {
      return typeof service === "string";
    }),
    limits: {
      maxStreams: Number(limits.maxStreams),
      maxFramePayload: Number(limits.maxFramePayload),
      streamWindow: Number(limits.streamWindow),
      connectionWindow: Number(limits.connectionWindow),
    },
    sessionId: value.sessionId,
    ticketExp: value.ticketExp,
  };
}

function controlError(value: Record<string, unknown>): NodeTunnelError {
  return new NodeTunnelError(
    typeof value.code === "string" ? value.code : "protocol_error",
    typeof value.message === "string"
      ? value.message
      : "Node rejected the request",
  );
}

/** Waits for credit; resolves immediately when the stream or session closes. */
class Credit {
  private waiters: Array<() => void> = [];

  constructor(public available: number) {}

  add(amount: number): void {
    this.available += amount;
    for (const resolve of this.waiters.splice(0)) resolve();
  }

  wait(): Promise<void> {
    return new Promise((resolve) => {
      this.waiters.push(resolve);
    });
  }

  release(): void {
    for (const resolve of this.waiters.splice(0)) resolve();
  }
}

class TunnelStream implements NodeTunnelStream {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  readonly sendCredit = new Credit(STREAM_WINDOW_BYTES);
  private readonly queue: Uint8Array[] = [];
  private queuedBytes = 0;
  private remoteEnded = false;
  private localEnded = false;
  private failure: NodeTunnelError | null = null;
  private readWaiter: (() => void) | null = null;
  private unacknowledged = 0;
  private done = false;

  constructor(
    readonly id: number,
    private readonly session: TunnelSessionImpl,
  ) {
    this.readable = new ReadableStream<Uint8Array>(
      {
        pull: async (controller) => {
          while (
            this.queue.length === 0 &&
            !this.remoteEnded &&
            this.failure === null
          ) {
            await new Promise<void>((resolve) => {
              this.readWaiter = resolve;
            });
          }
          const chunk = this.queue.shift();
          if (chunk) {
            this.queuedBytes -= chunk.byteLength;
            controller.enqueue(chunk);
            this.consumed(chunk.byteLength);
            return;
          }
          if (this.failure) {
            controller.error(this.failure);
            return;
          }
          controller.close();
        },
        cancel: () => {
          if (this.remoteEnded) {
            // Nothing more arrives, and what is queued will not be read.
            this.discardQueued();
            return;
          }
          this.reset("cancelled", "Reader cancelled");
        },
      },
      { highWaterMark: 0 },
    );
    this.writable = new WritableStream<Uint8Array>({
      write: async (chunk) => {
        await this.write(chunk);
      },
      close: () => {
        this.end();
      },
      abort: () => {
        this.reset("cancelled", "Writer aborted");
      },
    });
  }

  reset(code: string, message: string): void {
    if (this.done) {
      // Both directions have ended, so there is nothing to reset on the wire.
      // Data the reader has not taken is dropped: return its credit, and fail
      // the reader so the loss does not look like a complete stream.
      if (this.queuedBytes > 0 && this.failure === null) {
        this.failure = new NodeTunnelError(code, message);
        this.discardQueued();
        this.wakeReader();
      }
      return;
    }
    this.session.sendFrame(
      encodeFrame(FRAME.RST, this.id, encodeJson({ code, message })),
    );
    this.fail(new NodeTunnelError(code, message));
  }

  /** Inbound frame for this stream. */
  receive(frame: TunnelFrame): void {
    if (this.done) return;
    switch (frame.type) {
      case FRAME.DATA:
        if (this.queuedBytes + frame.payload.byteLength > STREAM_WINDOW_BYTES) {
          this.session.consumed(frame.payload.byteLength);
          this.reset("flow_control", "Flow control window exceeded");
          return;
        }
        this.queue.push(frame.payload);
        this.queuedBytes += frame.payload.byteLength;
        this.wakeReader();
        return;
      case FRAME.WINDOW: {
        const increment = decodeUint32(frame.payload);
        if (increment) this.sendCredit.add(increment);
        return;
      }
      case FRAME.END:
        this.remoteEnded = true;
        this.wakeReader();
        this.finishIfDone();
        return;
      case FRAME.RST: {
        const error = decodeReset(frame.payload);
        this.fail(new NodeTunnelError(error.code, error.message));
        return;
      }
      default:
        return;
    }
  }

  fail(error: NodeTunnelError): void {
    if (this.done) return;
    this.done = true;
    this.failure = error;
    // A failed stream delivers nothing more; return what it still holds.
    this.discardQueued();
    this.sendCredit.release();
    this.wakeReader();
    this.session.forget(this.id);
  }

  private async write(chunk: Uint8Array): Promise<void> {
    let offset = 0;
    while (offset < chunk.byteLength) {
      if (this.failure) throw this.failure;
      if (this.done || this.localEnded) {
        throw new NodeTunnelError("internal", "Tunnel stream is closed");
      }
      if (this.sendCredit.available <= 0) {
        await this.sendCredit.wait();
        continue;
      }
      const connection = this.session.connectionCredit;
      if (connection.available <= 0) {
        await connection.wait();
        continue;
      }
      if (!this.session.linkHasRoom()) {
        await this.session.waitForLinkRoom();
        continue;
      }
      const size = Math.min(
        MAX_FRAME_PAYLOAD_BYTES,
        this.sendCredit.available,
        connection.available,
        chunk.byteLength - offset,
      );
      this.session.sendFrame(
        encodeFrame(FRAME.DATA, this.id, chunk.slice(offset, offset + size)),
      );
      this.sendCredit.available -= size;
      connection.available -= size;
      offset += size;
    }
  }

  private end(): void {
    if (this.done || this.localEnded) return;
    this.localEnded = true;
    this.session.sendFrame(encodeFrame(FRAME.END, this.id));
    this.finishIfDone();
  }

  private consumed(bytes: number): void {
    // The connection is owed every byte, including ones read after END.
    this.session.consumed(bytes);
    if (this.done) return;
    this.unacknowledged += bytes;
    if (this.unacknowledged < WINDOW_UPDATE_THRESHOLD_BYTES) return;
    const increment = this.unacknowledged;
    this.unacknowledged = 0;
    this.session.sendFrame(
      encodeFrame(FRAME.WINDOW, this.id, encodeUint32(increment)),
    );
  }

  /** Returns to the connection window what is queued and will not be read. */
  private discardQueued(): void {
    this.session.consumed(this.queuedBytes);
    this.queue.length = 0;
    this.queuedBytes = 0;
  }

  private wakeReader(): void {
    const waiter = this.readWaiter;
    this.readWaiter = null;
    waiter?.();
  }

  private finishIfDone(): void {
    if (this.localEnded && this.remoteEnded && !this.done) {
      this.done = true;
      this.session.forget(this.id);
    }
  }
}

interface PendingOpen {
  readonly stream: TunnelStream;
  readonly resolve: (stream: TunnelStream) => void;
  readonly reject: (error: Error) => void;
}

interface PendingControl {
  readonly resolve: (value: Record<string, unknown>) => void;
  readonly reject: (error: Error) => void;
}

class TunnelSessionImpl implements NodeTunnelSession {
  welcome!: NodeTunnelWelcome;
  readonly connectionCredit = new Credit(CONNECTION_WINDOW_BYTES);
  private readonly streams = new Map<number, TunnelStream>();
  private readonly pendingOpens = new Map<number, PendingOpen>();
  private readonly pendingControls: PendingControl[] = [];
  private nextStreamId = 1;
  private goaway: string | null = null;
  private closeReason: string | null = null;
  private connectionUnacknowledged = 0;

  constructor(private readonly link: TunnelLink) {
    link.onFrame = (frame) => {
      this.onFrame(frame);
    };
    link.onClose((reason) => {
      this.shutdown(reason);
    });
  }

  get closed(): Promise<string> {
    return this.link.closed;
  }

  async handshake(
    ticket: string,
    client: NodeTunnelClientInfo,
    expectedNodeId: string,
  ): Promise<void> {
    const reply = this.nextControl(HANDSHAKE_TIMEOUT_MS);
    this.sendFrame(
      encodeFrame(
        FRAME.CONTROL,
        0,
        encodeJson({
          type: "hello",
          versions: [PROTOCOL_VERSION, PROTOCOL_VERSION],
          ticket,
          client,
        }),
      ),
    );
    const message = await reply;
    if (message.type === "error") throw controlError(message);
    const welcome = message.type === "welcome" ? parseWelcome(message) : null;
    if (!welcome) {
      throw new NodeTunnelError("protocol_error", "Expected welcome from node");
    }
    if (welcome.nodeId !== expectedNodeId) {
      throw new NodeTunnelError(
        "node_mismatch",
        "The node answering this tunnel is not the expected device",
      );
    }
    this.welcome = welcome;
  }

  async openStream(
    target: string,
    options: NodeActivityLabels & { readonly signal?: AbortSignal } = {},
  ): Promise<NodeTunnelStream> {
    options.signal?.throwIfAborted();
    // A drained session closes once its streams end; both mean "reconnect".
    if (this.goaway !== null) {
      throw new NodeTunnelError("going_away", "Tunnel session is draining");
    }
    if (this.closeReason !== null) {
      throw new NodeTunnelError("internal", this.closeReason);
    }
    if (this.streams.size >= MAX_STREAMS) {
      throw new NodeTunnelError(
        "too_many_streams",
        `At most ${MAX_STREAMS} streams can be open`,
      );
    }
    const id = this.nextStreamId;
    this.nextStreamId += 2;
    const stream = new TunnelStream(id, this);
    this.streams.set(id, stream);
    const opened = new Promise<TunnelStream>((resolve, reject) => {
      this.pendingOpens.set(id, { stream, resolve, reject });
    });
    this.sendFrame(
      encodeFrame(
        FRAME.OPEN,
        id,
        encodeJson({ target, ...definedLabels(options) }),
      ),
    );
    const signal = options.signal;
    if (!signal) return opened;
    const onAbort = () => {
      stream.reset("cancelled", "Open cancelled");
    };
    signal.addEventListener("abort", onAbort, { once: true });
    try {
      return await opened;
    } finally {
      signal.removeEventListener("abort", onAbort);
    }
  }

  async reauth(ticket: string): Promise<void> {
    const reply = this.nextControl(HANDSHAKE_TIMEOUT_MS);
    this.sendFrame(
      encodeFrame(FRAME.CONTROL, 0, encodeJson({ type: "reauth", ticket })),
    );
    const message = await reply;
    if (message.type === "error") throw controlError(message);
    if (message.type !== "reauthOk" || typeof message.ticketExp !== "number") {
      throw new NodeTunnelError(
        "protocol_error",
        "Expected reauthOk from node",
      );
    }
    this.welcome = { ...this.welcome, ticketExp: message.ticketExp };
  }

  close(reason = "closed by client"): void {
    this.link.close(reason);
    this.shutdown(reason);
  }

  sendFrame(frame: Uint8Array<ArrayBuffer>): void {
    this.link.send(frame);
  }

  linkHasRoom(): boolean {
    return this.link.hasRoom();
  }

  waitForLinkRoom(): Promise<void> {
    return this.link.waitForRoom();
  }

  forget(id: number): void {
    this.streams.delete(id);
    const pending = this.pendingOpens.get(id);
    if (pending) {
      this.pendingOpens.delete(id);
      pending.reject(
        new NodeTunnelError("internal", "Stream closed before it opened"),
      );
    }
  }

  /**
   * Returns connection credit to the node once bytes reached the consumer or
   * were discarded.
   */
  consumed(bytes: number): void {
    if (this.closeReason !== null) return;
    this.connectionUnacknowledged += bytes;
    if (this.connectionUnacknowledged < WINDOW_UPDATE_THRESHOLD_BYTES) return;
    const increment = this.connectionUnacknowledged;
    this.connectionUnacknowledged = 0;
    this.sendFrame(encodeFrame(FRAME.WINDOW, 0, encodeUint32(increment)));
  }

  private nextControl(timeoutMs: number): Promise<Record<string, unknown>> {
    // A closed session sends and receives nothing, so only the timer could
    // settle this wait. Fail the caller now instead.
    if (this.closeReason !== null) {
      throw new NodeTunnelError("internal", this.closeReason);
    }
    return new Promise<Record<string, unknown>>((resolve, reject) => {
      const timer = setTimeout(() => {
        const index = this.pendingControls.indexOf(entry);
        if (index !== -1) this.pendingControls.splice(index, 1);
        reject(new NodeTunnelError("timeout", "Node did not answer in time"));
      }, timeoutMs);
      const entry: PendingControl = {
        resolve: (value) => {
          clearTimeout(timer);
          resolve(value);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      };
      this.pendingControls.push(entry);
    });
  }

  private onFrame(frame: TunnelFrame): void {
    if (this.closeReason !== null) return;
    switch (frame.type) {
      case FRAME.CONTROL: {
        const message = decodeJson(frame.payload);
        if (!isRecord(message)) return;
        this.pendingControls.shift()?.resolve(message);
        return;
      }
      case FRAME.GOAWAY: {
        this.goaway = decodeGoaway(frame.payload)?.reason ?? "going_away";
        return;
      }
      case FRAME.WINDOW:
        if (frame.streamId === 0) {
          const increment = decodeUint32(frame.payload);
          if (increment) this.connectionCredit.add(increment);
          return;
        }
        this.streams.get(frame.streamId)?.receive(frame);
        return;
      case FRAME.OPEN_OK: {
        const pending = this.pendingOpens.get(frame.streamId);
        if (!pending) return;
        this.pendingOpens.delete(frame.streamId);
        pending.resolve(pending.stream);
        return;
      }
      case FRAME.RST: {
        const pending = this.pendingOpens.get(frame.streamId);
        if (pending) {
          this.pendingOpens.delete(frame.streamId);
          this.streams.delete(frame.streamId);
          const error = decodeReset(frame.payload);
          pending.reject(new NodeTunnelError(error.code, error.message));
          return;
        }
        this.streams.get(frame.streamId)?.receive(frame);
        return;
      }
      case FRAME.DATA:
        this.onData(frame);
        return;
      case FRAME.OPEN:
        // N1 nodes never open streams toward clients.
        this.sendFrame(
          encodeFrame(
            FRAME.RST,
            frame.streamId,
            encodeJson({
              code: "refused",
              message: "Client accepts no streams",
            }),
          ),
        );
        return;
      default:
        this.streams.get(frame.streamId)?.receive(frame);
    }
  }

  private onData(frame: TunnelFrame): void {
    const stream = this.streams.get(frame.streamId);
    if (stream) {
      stream.receive(frame);
      return;
    }
    // Data racing a local reset still used the connection window.
    this.consumed(frame.payload.byteLength);
  }

  private shutdown(reason: string): void {
    if (this.closeReason !== null) return;
    this.closeReason = reason;
    const error = new NodeTunnelError("internal", reason);
    for (const pending of this.pendingControls.splice(0)) pending.reject(error);
    for (const pending of this.pendingOpens.values()) pending.reject(error);
    this.pendingOpens.clear();
    for (const stream of Array.from(this.streams.values())) stream.fail(error);
    this.streams.clear();
    this.connectionCredit.release();
  }
}

/** Runs the hello/welcome handshake on an open link. */
export async function startTunnelSession(
  link: TunnelLink,
  options: {
    readonly ticket: string;
    readonly client: NodeTunnelClientInfo;
    readonly expectedNodeId: string;
    readonly signal: AbortSignal;
  },
): Promise<NodeTunnelSession> {
  const session = new TunnelSessionImpl(link);
  const onAbort = () => {
    session.close("aborted");
  };
  options.signal.addEventListener("abort", onAbort, { once: true });
  try {
    await session.handshake(
      options.ticket,
      options.client,
      options.expectedNodeId,
    );
    return session;
  } catch (error) {
    session.close("handshake failed");
    throw error;
  } finally {
    options.signal.removeEventListener("abort", onAbort);
  }
}
