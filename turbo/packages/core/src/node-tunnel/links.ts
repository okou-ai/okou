/**
 * L1/L2 links for the node tunnel. A link carries encoded frames; the
 * session above it owns streams and windows. The loopback link has no L2.
 * The relay link sequences frames, keeps a bounded replay buffer, and
 * resumes across relay reconnects (docs/node-tunnel-protocol.md, L2).
 */
import {
  FRAME,
  decodeFrame,
  decodeUint32,
  encodeFrame,
  encodeUint32,
  isSequencedFrame,
  setFrameSeq,
  type TunnelFrame,
} from "./frames";

export interface TunnelLink {
  /** Sends one encoded frame; the relay link assigns its sequence number. */
  send(frame: Uint8Array<ArrayBuffer>): void;
  /** Whether the link may take another DATA frame (replay buffer not full). */
  hasRoom(): boolean;
  /** Resolves once `hasRoom()` or the link closed. */
  waitForRoom(): Promise<void>;
  onFrame: ((frame: TunnelFrame) => void) | null;
  /** Resolves with the reason once the link is closed for good. */
  readonly closed: Promise<string>;
  /** Calls `listener` once with the reason when the link closes for good. */
  onClose(listener: (reason: string) => void): void;
  close(reason: string): void;
}

const CONNECT_TIMEOUT_MS = 10_000;
const HEARTBEAT_INTERVAL_MS = 10_000;
const RELAY_SILENCE_TIMEOUT_MS = 30_000;
const RECONNECT_TIMEOUT_MS = 60_000;
const PAIR_TIMEOUT_MS = 60_000;
const ACK_THRESHOLD_BYTES = 256 * 1024;
export const REPLAY_LIMIT_BYTES = 4 * 1024 * 1024;
const RECONNECT_DELAYS_MS = [100, 250, 500, 1000, 2000];
const CLOSE_RECONNECTING = 4000;

function isTerminalClose(code: number): boolean {
  return code >= 4400 && code <= 4499;
}

function abortReason(signal: AbortSignal): Error {
  return signal.reason instanceof Error
    ? signal.reason
    : new Error("Tunnel connection aborted");
}

async function toBytes(data: unknown): Promise<Uint8Array | null> {
  if (data instanceof ArrayBuffer) return new Uint8Array(data);
  if (data instanceof Uint8Array) return data;
  if (typeof Blob !== "undefined" && data instanceof Blob) {
    return new Uint8Array(await data.arrayBuffer());
  }
  return null;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, ms);
  });
}

class ClosedSignal {
  reason: string | null = null;
  readonly promise: Promise<string>;
  private resolve!: (reason: string) => void;

  constructor() {
    this.promise = new Promise<string>((resolve) => {
      this.resolve = resolve;
    });
  }

  private listeners: Array<(reason: string) => void> = [];

  settle(reason: string): boolean {
    if (this.reason !== null) return false;
    this.reason = reason;
    this.resolve(reason);
    for (const listener of this.listeners.splice(0)) listener(reason);
    return true;
  }

  onSettle(listener: (reason: string) => void): void {
    if (this.reason !== null) {
      listener(this.reason);
      return;
    }
    this.listeners.push(listener);
  }
}

/** Loopback WebSocket link to `ws://127.0.0.1:<port>/v1/tunnel` (no L2). */
export class LoopbackLink implements TunnelLink {
  onFrame: ((frame: TunnelFrame) => void) | null = null;
  private readonly state = new ClosedSignal();
  private inbound: Promise<void> = Promise.resolve();

  private constructor(private readonly socket: WebSocket) {
    socket.addEventListener("message", (event) => {
      const data: unknown = event.data;
      this.inbound = this.inbound.then(async () => {
        const bytes = await toBytes(data);
        if (!bytes || this.state.reason !== null) return;
        const frame = decodeFrame(bytes);
        if (!frame) {
          this.close("protocol_error");
          return;
        }
        this.onFrame?.(frame);
      });
    });
    socket.addEventListener("close", (event) => {
      this.state.settle(event.reason || "link closed");
    });
    socket.addEventListener("error", () => {
      this.state.settle("link failed");
    });
  }

  static open(
    port: number,
    signal: AbortSignal,
    timeoutMs: number,
  ): Promise<LoopbackLink> {
    signal.throwIfAborted();
    const socket = new WebSocket(`ws://127.0.0.1:${port}/v1/tunnel`);
    socket.binaryType = "arraybuffer";
    return new Promise<LoopbackLink>((resolve, reject) => {
      const fail = (error: Error) => {
        clearTimeout(timer);
        signal.removeEventListener("abort", onAbort);
        // Reject first: closing a socket that is still connecting can report
        // an error of its own, and the caller should see this one.
        reject(error);
        try {
          socket.close();
        } catch {
          // Already closed.
        }
      };
      const onAbort = () => {
        fail(abortReason(signal));
      };
      const timer = setTimeout(() => {
        fail(new Error("Timed out connecting to the local node"));
      }, timeoutMs);
      signal.addEventListener("abort", onAbort, { once: true });
      socket.addEventListener("open", () => {
        clearTimeout(timer);
        signal.removeEventListener("abort", onAbort);
        resolve(new LoopbackLink(socket));
      });
      socket.addEventListener("error", () => {
        fail(new Error("Could not connect to the local node"));
      });
    });
  }

  get closed(): Promise<string> {
    return this.state.promise;
  }

  onClose(listener: (reason: string) => void): void {
    this.state.onSettle(listener);
  }

  send(frame: Uint8Array<ArrayBuffer>): void {
    if (this.state.reason !== null) return;
    if (this.socket.readyState === WebSocket.OPEN) this.socket.send(frame);
  }

  hasRoom(): boolean {
    return this.socket.bufferedAmount < REPLAY_LIMIT_BYTES;
  }

  async waitForRoom(): Promise<void> {
    while (this.state.reason === null && !this.hasRoom()) {
      await sleep(10);
    }
  }

  close(reason: string): void {
    if (!this.state.settle(reason)) return;
    try {
      this.socket.close(1000);
    } catch {
      // Already closed.
    }
  }
}

interface ReplayEntry {
  readonly seq: number;
  readonly frame: Uint8Array<ArrayBuffer>;
}

export interface RelayLinkOptions {
  readonly pairTimeoutMs?: number;
  readonly reconnectTimeoutMs?: number;
  readonly heartbeatIntervalMs?: number;
  readonly relaySilenceTimeoutMs?: number;
  readonly log?: (message: string) => void;
}

/**
 * Client end of a relay pipe with L2 reliability. Sequenced frames start at
 * seq 0; ACK/RESUME carry the cumulative received count. On every `paired`
 * message both ends exchange RESUME and replay what the other is missing.
 */
export class RelayLink implements TunnelLink {
  onFrame: ((frame: TunnelFrame) => void) | null = null;
  private socket: WebSocket | null = null;
  private live = false;
  private paired = false;
  private nextSeq = 0;
  private acknowledged = 0;
  private received = 0;
  private unackedBytes = 0;
  private readonly replay: ReplayEntry[] = [];
  private replayBytes = 0;
  private roomWaiters: Array<() => void> = [];
  private lastHeard = Date.now();
  private downSince: number | null = null;
  private reconnectAttempts = 0;
  private pairWaiter: (() => void) | null = null;
  private inbound: Promise<void> = Promise.resolve();
  private readonly heartbeat: ReturnType<typeof setInterval>;
  private readonly state = new ClosedSignal();
  private readonly log: (message: string) => void;
  private readonly reconnectTimeoutMs: number;
  private readonly relaySilenceTimeoutMs: number;

  private constructor(
    private readonly url: string,
    options: RelayLinkOptions,
  ) {
    this.log =
      options.log ??
      (() => {
        // Diagnostics are optional.
      });
    this.reconnectTimeoutMs =
      options.reconnectTimeoutMs ?? RECONNECT_TIMEOUT_MS;
    this.relaySilenceTimeoutMs =
      options.relaySilenceTimeoutMs ?? RELAY_SILENCE_TIMEOUT_MS;
    this.heartbeat = setInterval(() => {
      this.onHeartbeat();
    }, options.heartbeatIntervalMs ?? HEARTBEAT_INTERVAL_MS);
    // Node timers expose unref; browsers do not.
    const timer: unknown = this.heartbeat;
    if (
      typeof timer === "object" &&
      timer !== null &&
      "unref" in timer &&
      typeof timer.unref === "function"
    ) {
      timer.unref();
    }
  }

  /** Dials the relay and resolves once the node end is paired. */
  static async open(
    url: string,
    signal: AbortSignal,
    options: RelayLinkOptions = {},
  ): Promise<RelayLink> {
    signal.throwIfAborted();
    const link = new RelayLink(url, options);
    const onAbort = () => {
      link.close("aborted");
    };
    signal.addEventListener("abort", onAbort, { once: true });
    try {
      await link.dial(CONNECT_TIMEOUT_MS);
      await link.waitForPeer(options.pairTimeoutMs ?? PAIR_TIMEOUT_MS);
      signal.throwIfAborted();
      return link;
    } catch (error) {
      link.close("Could not open the relay tunnel");
      throw signal.aborted ? abortReason(signal) : error;
    } finally {
      signal.removeEventListener("abort", onAbort);
    }
  }

  get closed(): Promise<string> {
    return this.state.promise;
  }

  onClose(listener: (reason: string) => void): void {
    this.state.onSettle(listener);
  }

  send(frame: Uint8Array<ArrayBuffer>): void {
    if (this.state.reason !== null) return;
    const view = new DataView(frame.buffer, frame.byteOffset, frame.byteLength);
    if (!isSequencedFrame(view.getUint8(0))) {
      this.transmit(frame);
      return;
    }
    const seq = this.nextSeq;
    this.nextSeq = (this.nextSeq + 1) >>> 0;
    setFrameSeq(frame, seq);
    this.replay.push({ seq, frame });
    this.replayBytes += frame.byteLength;
    if (this.live) this.transmit(frame);
  }

  hasRoom(): boolean {
    return this.replayBytes < REPLAY_LIMIT_BYTES;
  }

  async waitForRoom(): Promise<void> {
    if (this.state.reason !== null || this.hasRoom()) return;
    await new Promise<void>((resolve) => {
      this.roomWaiters.push(resolve);
    });
  }

  close(reason: string): void {
    const socket = this.socket;
    if (!this.shutdown(reason)) return;
    if (socket?.readyState === WebSocket.OPEN) {
      // Ask the relay to end the pipe so the node does not wait to resume.
      socket.send(JSON.stringify({ type: "close", reason }));
    }
    try {
      socket?.close(1000);
    } catch {
      // Already closing.
    }
  }

  /** Test hook: drops the current relay socket as a network failure would. */
  dropConnectionForTest(): void {
    const socket = this.socket;
    if (!socket) return;
    this.socket = null;
    this.live = false;
    socket.close(CLOSE_RECONNECTING, "dropped");
    this.onSocketDown(1006, "relay connection dropped");
  }

  private waitForPeer(timeoutMs: number): Promise<void> {
    if (this.paired) return Promise.resolve();
    return new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pairWaiter = null;
        reject(
          new Error(
            `The node did not connect to the relay within ${Math.round(timeoutMs / 1000)} s`,
          ),
        );
      }, timeoutMs);
      this.state.onSettle((reason) => {
        clearTimeout(timer);
        reject(new Error(reason));
      });
      this.pairWaiter = () => {
        clearTimeout(timer);
        resolve();
      };
    });
  }

  private dial(timeoutMs: number): Promise<void> {
    const socket = new WebSocket(this.url);
    socket.binaryType = "arraybuffer";
    this.socket = socket;
    this.live = false;
    return new Promise<void>((resolve, reject) => {
      let opened = false;
      const down = (code: number, reason: string) => {
        clearTimeout(timer);
        if (this.socket !== socket) return;
        this.socket = null;
        this.live = false;
        if (!opened) {
          reject(new Error("Could not connect to the pipe relay"));
          return;
        }
        this.onSocketDown(code, reason);
      };
      const timer = setTimeout(() => {
        down(1006, "Timed out connecting to the pipe relay");
        socket.close();
      }, timeoutMs);
      socket.addEventListener("open", () => {
        clearTimeout(timer);
        opened = true;
        this.lastHeard = Date.now();
        socket.send("ping");
        resolve();
      });
      socket.addEventListener("message", (event) => {
        const current = this.socket === socket;
        if (current) this.onRelayHeard();
        const data: unknown = event.data;
        this.inbound = this.inbound
          .then(async () => {
            if (typeof data === "string") {
              if (current) this.onRelayText(data);
              return;
            }
            const bytes = await toBytes(data);
            if (bytes) this.onBinary(bytes);
          })
          .catch((error: unknown) => {
            this.close(
              `Tunnel failed: ${error instanceof Error ? error.message : String(error)}`,
            );
          });
      });
      socket.addEventListener("close", (event) => {
        down(
          event.code,
          event.reason || `relay connection closed (${event.code})`,
        );
      });
      socket.addEventListener("error", () => {
        down(1006, "relay connection failed");
      });
      // Closing the link (an abort) detaches the socket before its close
      // event arrives, so settle a dial still in flight here.
      this.state.onSettle((reason) => {
        clearTimeout(timer);
        reject(new Error(reason));
      });
    });
  }

  private onSocketDown(code: number, reason: string): void {
    if (this.state.reason !== null) return;
    if (isTerminalClose(code)) {
      this.shutdown(reason);
      return;
    }
    if (this.downSince === null) {
      this.downSince = Date.now();
      this.log(`${reason}; reconnecting`);
    }
    this.reconnect(reason).catch((error: unknown) => {
      this.shutdown(
        `Lost the pipe relay connection: ${error instanceof Error ? error.message : String(error)}`,
      );
    });
  }

  private onRelayHeard(): void {
    this.lastHeard = Date.now();
    if (this.downSince === null) return;
    this.downSince = null;
    this.reconnectAttempts = 0;
  }

  private async reconnect(reason: string): Promise<void> {
    const deadline = (this.downSince ?? Date.now()) + this.reconnectTimeoutMs;
    while (this.state.reason === null) {
      if (Date.now() >= deadline) {
        this.shutdown(`Lost the pipe relay connection: ${reason}`);
        return;
      }
      const attempt = this.reconnectAttempts;
      this.reconnectAttempts += 1;
      await sleep(
        RECONNECT_DELAYS_MS[
          Math.min(attempt, RECONNECT_DELAYS_MS.length - 1)
        ] ?? 2000,
      );
      if (this.state.reason !== null) return;
      try {
        await this.dial(
          Math.min(CONNECT_TIMEOUT_MS, Math.max(1, deadline - Date.now())),
        );
        return;
      } catch {
        // Keep trying until the reconnect timeout.
      }
    }
  }

  private onHeartbeat(): void {
    const socket = this.socket;
    if (socket?.readyState !== WebSocket.OPEN) return;
    if (Date.now() - this.lastHeard > this.relaySilenceTimeoutMs) {
      this.socket = null;
      this.live = false;
      socket.close(CLOSE_RECONNECTING, "Relay stopped responding");
      this.onSocketDown(1006, "relay stopped responding");
      return;
    }
    socket.send("ping");
    if (this.live) this.sendAck();
  }

  private onRelayText(text: string): void {
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      return;
    }
    if (typeof parsed !== "object" || parsed === null) return;
    const message = parsed as Record<string, unknown>;
    if (message.type === "paired") {
      this.live = false;
      this.unackedBytes = 0;
      this.transmit(encodeFrame(FRAME.RESUME, 0, encodeUint32(this.received)));
      if (!this.paired) {
        this.paired = true;
        this.pairWaiter?.();
        this.pairWaiter = null;
      }
      return;
    }
    if (message.type === "closed") {
      this.shutdown(
        typeof message.reason === "string" && message.reason
          ? message.reason
          : "Pipe closed",
      );
    }
  }

  private onBinary(bytes: Uint8Array): void {
    if (this.state.reason !== null) return;
    const frame = decodeFrame(bytes);
    if (!frame) {
      this.close("protocol_error");
      return;
    }
    if (frame.type === FRAME.ACK) {
      this.acknowledge(decodeUint32(frame.payload));
      return;
    }
    if (frame.type === FRAME.RESUME) {
      const count = decodeUint32(frame.payload);
      if (count === null || count < this.acknowledged) {
        this.close("Peer lost data it had acknowledged");
        return;
      }
      if (!this.acknowledge(count)) return;
      for (const entry of this.replay) this.transmit(entry.frame);
      this.live = true;
      return;
    }
    // Replays repeat frames already received; skip them and anything past a gap.
    if (frame.seq !== this.received) return;
    this.received = (this.received + 1) >>> 0;
    this.unackedBytes += bytes.byteLength;
    if (this.unackedBytes >= ACK_THRESHOLD_BYTES) this.sendAck();
    this.onFrame?.(frame);
  }

  private acknowledge(count: number | null): boolean {
    if (count === null || count > this.nextSeq) {
      this.close("Peer acknowledged frames that were never sent");
      return false;
    }
    if (count <= this.acknowledged) return true;
    this.acknowledged = count;
    let dropped = 0;
    while (dropped < this.replay.length) {
      const entry = this.replay[dropped];
      if (!entry || entry.seq >= count) break;
      this.replayBytes -= entry.frame.byteLength;
      dropped += 1;
    }
    this.replay.splice(0, dropped);
    if (this.hasRoom()) {
      for (const resolve of this.roomWaiters.splice(0)) resolve();
    }
    return true;
  }

  private sendAck(): void {
    this.unackedBytes = 0;
    this.transmit(encodeFrame(FRAME.ACK, 0, encodeUint32(this.received)));
  }

  private transmit(frame: Uint8Array<ArrayBuffer>): void {
    const socket = this.socket;
    if (socket?.readyState === WebSocket.OPEN) socket.send(frame);
  }

  private shutdown(reason: string): boolean {
    if (!this.state.settle(reason)) return false;
    clearInterval(this.heartbeat);
    this.socket = null;
    this.live = false;
    this.replay.length = 0;
    this.replayBytes = 0;
    for (const resolve of this.roomWaiters.splice(0)) resolve();
    return true;
  }
}
