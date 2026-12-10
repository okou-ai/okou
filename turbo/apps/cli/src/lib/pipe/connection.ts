import { setTimeout as delay } from "node:timers/promises";
import {
  ACK_THRESHOLD_BYTES,
  CONNECTION_WINDOW_BYTES,
  FRAME,
  HEARTBEAT_INTERVAL_MS,
  MAX_FRAME_PAYLOAD_BYTES,
  MAX_STREAMS,
  PEER_SILENCE_TIMEOUT_MS,
  RECONNECT_TIMEOUT_MS,
  RELAY_SILENCE_TIMEOUT_MS,
  STREAM_WINDOW_BYTES,
  WINDOW_UPDATE_THRESHOLD_BYTES,
  decodeFrame,
  decodeOpenRequest,
  decodeReset,
  decodeUint32,
  encodeFrame,
  encodeOpenRequest,
  encodeReset,
  encodeUint32,
  setFrameSeq,
  type Frame,
  type OpenRequest,
} from "./frames";

export type PipeRole = "client" | "host";

export interface PipeStreamHandlers {
  /** Call `stream.consumed()` once the chunk has been delivered locally. */
  readonly onData: (chunk: Uint8Array) => void;
  readonly onEnd: () => void;
  readonly onReset: (message: string) => void;
}

export class PipeStream {
  private credit = STREAM_WINDOW_BYTES;
  private creditWaiters: Array<() => void> = [];
  private unacknowledged = 0;
  private localEnded = false;
  private remoteEnded = false;
  private closedState = false;
  private _handlers: PipeStreamHandlers | null = null;
  private pendingInbound: Frame[] = [];

  get handlers(): PipeStreamHandlers | null {
    return this._handlers;
  }

  set handlers(value: PipeStreamHandlers | null) {
    this._handlers = value;
    if (value && this.pendingInbound.length > 0) {
      const queued = this.pendingInbound.splice(0);
      for (const frame of queued) {
        if (this.closedState) break;
        this.dispatchInbound(frame);
      }
    }
  }

  constructor(
    readonly id: number,
    private readonly connection: PipeConnection,
  ) {}

  get closed(): boolean {
    return this.closedState;
  }

  /** Sends bytes as DATA frames, waiting for peer window credit. */
  async write(data: Uint8Array): Promise<void> {
    let offset = 0;
    while (offset < data.byteLength) {
      if (this.closedState || this.localEnded) {
        throw new Error("Pipe stream is closed");
      }
      if (this.credit <= 0) {
        await new Promise<void>((resolve) => {
          this.creditWaiters.push(resolve);
        });
        continue;
      }
      if (!this.connection.hasWindow()) {
        await this.connection.waitForWindow();
        continue;
      }
      const size = Math.min(
        MAX_FRAME_PAYLOAD_BYTES,
        this.credit,
        data.byteLength - offset,
      );
      this.connection.send(
        encodeFrame(FRAME.DATA, this.id, data.subarray(offset, offset + size)),
      );
      this.credit -= size;
      offset += size;
    }
  }

  /** Releases receive window after delivered bytes left the local buffer. */
  consumed(bytes: number): void {
    if (this.closedState) return;
    this.unacknowledged += bytes;
    if (this.unacknowledged < WINDOW_UPDATE_THRESHOLD_BYTES) return;
    const increment = this.unacknowledged;
    this.unacknowledged = 0;
    this.connection.send(
      encodeFrame(FRAME.WINDOW, this.id, encodeUint32(increment)),
    );
  }

  end(): void {
    if (this.closedState || this.localEnded) return;
    this.localEnded = true;
    this.connection.send(encodeFrame(FRAME.END, this.id));
    this.finishIfDone();
  }

  reset(message: string): void {
    if (this.closedState) return;
    this.connection.send(encodeFrame(FRAME.RST, this.id, encodeReset(message)));
    this.close(message, false);
  }

  /** Internal: dispatches an inbound frame for this stream. */
  receive(frame: Frame): void {
    if (this.closedState) return;
    switch (frame.type) {
      case FRAME.WINDOW: {
        const increment = decodeUint32(frame.payload);
        if (!increment) return;
        this.credit += increment;
        for (const resolve of this.creditWaiters.splice(0)) resolve();
        return;
      }
      case FRAME.RST:
        this.close(decodeReset(frame.payload), true);
        return;
      case FRAME.DATA:
      case FRAME.END:
        if (!this._handlers) {
          this.pendingInbound.push(frame);
          return;
        }
        this.dispatchInbound(frame);
        return;
      default:
        this.reset(`Unknown frame type ${frame.type}`);
    }
  }

  private dispatchInbound(frame: Frame): void {
    if (frame.type === FRAME.DATA) {
      this._handlers?.onData(frame.payload);
      return;
    }
    if (frame.type === FRAME.END) {
      if (this.remoteEnded) return;
      this.remoteEnded = true;
      this._handlers?.onEnd();
      this.finishIfDone();
    }
  }

  /** Internal: closes without notifying the peer. */
  close(message: string, notify: boolean): void {
    if (this.closedState) return;
    this.closedState = true;
    for (const resolve of this.creditWaiters.splice(0)) resolve();
    this.connection.forget(this.id);
    if (notify) this.handlers?.onReset(message);
  }

  private finishIfDone(): void {
    if (this.localEnded && this.remoteEnded) {
      this.closedState = true;
      this.connection.forget(this.id);
    }
  }
}

interface PendingOpen {
  readonly resolve: (stream: PipeStream) => void;
  readonly reject: (error: Error) => void;
  readonly stream: PipeStream;
}

interface ReplayEntry {
  readonly seq: number;
  readonly frame: Uint8Array;
}

export type OpenRequestHandler = (
  stream: PipeStream,
  request: OpenRequest | null,
) => void;

export interface PipeConnectionOptions {
  /** Reports dropped and restored relay connections. */
  readonly log?: (message: string) => void;
  readonly reconnectTimeoutMs?: number;
  readonly heartbeatIntervalMs?: number;
  readonly relaySilenceTimeoutMs?: number;
  readonly peerSilenceTimeoutMs?: number;
}

const CONNECT_TIMEOUT_MS = 10_000;
// After asking the relay to end the pipe, how long to wait for it to close
// the socket before closing it ourselves.
const CLOSE_LINGER_MS = 2000;
const RECONNECT_DELAYS_MS = [100, 250, 500, 1000, 2000];
// The relay ends a pipe with a {"type":"closed"} message followed by a 44xx
// close. Any other close, whatever its code, may come from a proxy or a
// network drop, so this end reconnects; if the pipe is really gone the relay
// says so on the new connection.
function isTerminalClose(code: number): boolean {
  return code >= 4400 && code <= 4499;
}
const CLOSE_RECONNECTING = 4000;
const MAX_CLOSE_REASON_BYTES = 123;
const UTF8_ENCODER = new TextEncoder();

function truncateCloseReason(reason: string): string {
  if (UTF8_ENCODER.encode(reason).byteLength <= MAX_CLOSE_REASON_BYTES) {
    return reason;
  }
  let result = "";
  let bytes = 0;
  for (const char of reason) {
    const charBytes = UTF8_ENCODER.encode(char).byteLength;
    if (bytes + charBytes > MAX_CLOSE_REASON_BYTES) break;
    result += char;
    bytes += charBytes;
  }
  return result;
}

type RelayMessage =
  | { readonly type: "paired" }
  | { readonly type: "closed"; readonly reason: string };

function parseRelayMessage(message: string): RelayMessage | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(message);
  } catch {
    return null;
  }
  if (typeof parsed !== "object" || parsed === null) return null;
  const record = parsed as Record<string, unknown>;
  if (record.type === "paired") return { type: "paired" };
  if (record.type === "closed") {
    return {
      type: "closed",
      reason:
        typeof record.reason === "string" && record.reason
          ? record.reason
          : "Pipe closed",
    };
  }
  return null;
}

/**
 * One end of a pipe. Frames are sequenced and kept until the peer
 * acknowledges them; when the relay connection drops, this end reconnects to
 * the same pipe, both ends exchange RESUME with the number of frames they
 * received, and each replays what the other is missing. Streams therefore
 * survive relay drops, relay restarts and silent network failures.
 */
export class PipeConnection {
  private socket: WebSocket | null = null;
  // Whether frames may go straight to the socket. False from (re)pairing until
  // the peer's RESUME says where to replay from.
  private live = false;
  private nextSeq = 0;
  private readonly replay: ReplayEntry[] = [];
  private replayBytes = 0;
  private acknowledged = 0;
  private received = 0;
  private unackedBytes = 0;
  private lastHeard = Date.now();
  // Last frame from the peer, which can be gone while the relay still answers.
  private lastPeerHeard = Date.now();
  // Set while the relay connection is down; cleared once a new connection
  // delivers a message, so a connection that opens and drops again keeps
  // counting toward the reconnect timeout.
  private downSince: number | null = null;
  private reconnectAttempts = 0;
  private windowWaiters: Array<() => void> = [];
  private readonly streams = new Map<number, PipeStream>();
  private readonly pendingOpens = new Map<number, PendingOpen>();
  private nextStreamId: number;
  private paired = false;
  private pairWaiter: (() => void) | null = null;
  private readonly heartbeat: ReturnType<typeof setInterval>;
  private closeReason: string | null = null;
  private inbound: Promise<void> = Promise.resolve();
  private readonly closeListeners: Array<(reason: string) => void> = [];
  private readonly log: (message: string) => void;
  private readonly reconnectTimeoutMs: number;
  private readonly relaySilenceTimeoutMs: number;
  private readonly peerSilenceTimeoutMs: number;
  onOpenRequest: OpenRequestHandler | null = null;

  private constructor(
    private readonly url: string,
    readonly role: PipeRole,
    options: PipeConnectionOptions,
  ) {
    // Stream IDs never collide: clients open odd IDs, hosts open even IDs.
    this.nextStreamId = role === "client" ? 1 : 2;
    this.log =
      options.log ??
      (() => {
        // Diagnostics are optional.
      });
    this.reconnectTimeoutMs =
      options.reconnectTimeoutMs ?? RECONNECT_TIMEOUT_MS;
    this.relaySilenceTimeoutMs =
      options.relaySilenceTimeoutMs ?? RELAY_SILENCE_TIMEOUT_MS;
    this.peerSilenceTimeoutMs =
      options.peerSilenceTimeoutMs ?? PEER_SILENCE_TIMEOUT_MS;
    this.heartbeat = setInterval(() => {
      this.onHeartbeat();
    }, options.heartbeatIntervalMs ?? HEARTBEAT_INTERVAL_MS);
    this.heartbeat.unref();
  }

  /** Connects to the relay; call `waitForPeer` before opening streams. */
  static async open(
    url: string,
    role: PipeRole,
    options: PipeConnectionOptions = {},
  ): Promise<PipeConnection> {
    const connection = new PipeConnection(url, role, options);
    try {
      await connection.dial();
    } catch (error) {
      connection.shutdown("Could not connect to the pipe relay");
      throw error;
    }
    return connection;
  }

  get closed(): boolean {
    return this.closeReason !== null;
  }

  async waitForPeer(timeoutMs: number): Promise<void> {
    if (this.paired) return;
    if (this.closeReason !== null) throw new Error(this.closeReason);
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pairWaiter = null;
        removeClose();
        reject(
          new Error(
            `The other end of the pipe did not connect within ${Math.round(timeoutMs / 1000)} s`,
          ),
        );
      }, timeoutMs);
      const removeClose = this.onClose((reason) => {
        clearTimeout(timer);
        reject(new Error(reason));
      });
      this.pairWaiter = () => {
        clearTimeout(timer);
        removeClose();
        resolve();
      };
    });
  }

  /** Resolves with the reason once the pipe is closed. */
  async waitForClose(): Promise<string> {
    if (this.closeReason !== null) return this.closeReason;
    return new Promise<string>((resolve) => {
      this.onClose(resolve);
    });
  }

  async openStream(request: OpenRequest): Promise<PipeStream> {
    if (this.closeReason !== null) throw new Error(this.closeReason);
    if (this.streams.size >= MAX_STREAMS) {
      throw new Error(`At most ${MAX_STREAMS} pipe streams can be open`);
    }
    const id = this.nextStreamId;
    this.nextStreamId += 2;
    const stream = new PipeStream(id, this);
    this.streams.set(id, stream);
    return new Promise<PipeStream>((resolve, reject) => {
      this.pendingOpens.set(id, { resolve, reject, stream });
      this.send(encodeFrame(FRAME.OPEN, id, encodeOpenRequest(request)));
    });
  }

  /** Host side: confirms a stream after its local target is ready. */
  accept(stream: PipeStream): void {
    this.send(encodeFrame(FRAME.OPEN_OK, stream.id));
  }

  /** Whether unacknowledged bytes leave room for another DATA frame. */
  hasWindow(): boolean {
    return this.replayBytes < CONNECTION_WINDOW_BYTES;
  }

  /** Resolves once the peer acknowledges frames or the pipe closes. */
  async waitForWindow(): Promise<void> {
    if (this.closeReason !== null || this.hasWindow()) return;
    await new Promise<void>((resolve) => {
      this.windowWaiters.push(resolve);
    });
  }

  /** Sends a sequenced frame, keeping it until the peer acknowledges it. */
  send(frame: Uint8Array): void {
    if (this.closeReason !== null) return;
    const seq = this.nextSeq;
    this.nextSeq += 1;
    setFrameSeq(frame, seq);
    this.replay.push({ seq, frame });
    this.replayBytes += frame.byteLength;
    if (this.live) this.transmit(frame);
  }

  /** Ends the pipe for both sides. */
  close(reason = "Pipe closed"): void {
    const socket = this.socket;
    if (this.closeReason === null && socket?.readyState === WebSocket.OPEN) {
      // Ask the relay to end the pipe; a bare close would look like a drop
      // and keep the peer waiting for a reconnect. The relay closes the
      // socket once it has ended the pipe.
      socket.send(JSON.stringify({ type: "close", reason }));
      const finish = () => {
        try {
          socket.close(1000, truncateCloseReason(reason));
        } catch {
          // Already closing.
        }
      };
      // The relay confirms with "closed"; don't wait for its close frame.
      socket.addEventListener("message", (event) => {
        if (typeof event.data === "string" && event.data.includes('"closed"')) {
          finish();
        }
      });
      setTimeout(finish, CLOSE_LINGER_MS).unref();
    } else {
      socket?.close();
    }
    this.shutdown(reason);
  }

  /** Internal: removes a finished stream. */
  forget(id: number): void {
    this.streams.delete(id);
  }

  /** Opens a relay socket for this end; resolves once it is open. */
  private dial(timeoutMs = CONNECT_TIMEOUT_MS): Promise<void> {
    const target = new URL(this.url);
    target.searchParams.set("role", this.role);
    const socket = new WebSocket(target);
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
          reject(
            new Error(
              `Could not connect to the pipe relay at ${target.origin}`,
            ),
          );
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
        // The relay's pong proves the new connection works end to end.
        socket.send("ping");
        resolve();
      });
      socket.addEventListener("message", (event) => {
        const current = this.socket === socket;
        if (current) this.onRelayHeard();
        const data: unknown = event.data;
        // Some WebSocket implementations deliver Blob despite binaryType;
        // decode in arrival order so frames are never reordered.
        this.inbound = this.inbound
          .then(async () => {
            this.onMessage(
              data instanceof Blob ? await data.arrayBuffer() : data,
              current,
            );
          })
          .catch((error: unknown) => {
            this.close(
              `Pipe failed: ${error instanceof Error ? error.message : String(error)}`,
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
    });
  }

  private onSocketDown(code: number, reason: string): void {
    if (this.closeReason !== null) return;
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
    this.log(
      `relay connection restored after ${((Date.now() - this.downSince) / 1000).toFixed(1)} s`,
    );
    this.downSince = null;
    this.reconnectAttempts = 0;
  }

  private async reconnect(reason: string): Promise<void> {
    const deadline = (this.downSince ?? Date.now()) + this.reconnectTimeoutMs;
    while (this.closeReason === null) {
      if (Date.now() >= deadline) {
        this.shutdown(`Lost the pipe relay connection: ${reason}`);
        return;
      }
      const attempt = this.reconnectAttempts;
      this.reconnectAttempts += 1;
      await delay(
        RECONNECT_DELAYS_MS[Math.min(attempt, RECONNECT_DELAYS_MS.length - 1)],
      );
      if (this.closeReason !== null) return;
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
    if (
      this.paired &&
      Date.now() - this.lastPeerHeard > this.peerSilenceTimeoutMs
    ) {
      this.close("The other end of the pipe stopped responding");
      return;
    }
    const socket = this.socket;
    if (socket?.readyState !== WebSocket.OPEN) return;
    if (Date.now() - this.lastHeard > this.relaySilenceTimeoutMs) {
      // A connection that silently died (sleep, NAT or proxy drop) never
      // reports a close; replace it.
      this.socket = null;
      this.live = false;
      socket.close(CLOSE_RECONNECTING, "Relay stopped responding");
      this.onSocketDown(1006, "relay stopped responding");
      return;
    }
    socket.send("ping");
    // Acknowledging even when nothing new arrived tells the peer that this
    // end is still there.
    if (this.live) this.sendAck();
  }

  private transmit(frame: Uint8Array): void {
    const socket = this.socket;
    if (socket?.readyState === WebSocket.OPEN) socket.send(frame);
  }

  private sendAck(): void {
    this.unackedBytes = 0;
    this.transmit(encodeFrame(FRAME.ACK, 0, encodeUint32(this.received)));
  }

  private onClose(listener: (reason: string) => void): () => void {
    this.closeListeners.push(listener);
    return () => {
      const index = this.closeListeners.indexOf(listener);
      if (index !== -1) this.closeListeners.splice(index, 1);
    };
  }

  /**
   * Handles one relay message. `current` is false for a socket this end has
   * already replaced: its frames are still valid (they are sequenced), but
   * the relay's control messages on it, such as "closed" for a replaced
   * socket, no longer describe this pipe.
   */
  private onMessage(data: unknown, current: boolean): void {
    if (this.closeReason !== null) return;
    if (typeof data === "string") {
      if (!current) return;
      // "pong" only proves liveness.
      const message = parseRelayMessage(data);
      if (message?.type === "paired") this.onPaired();
      if (message?.type === "closed") this.shutdown(message.reason);
      return;
    }
    if (!(data instanceof ArrayBuffer)) return;
    this.lastPeerHeard = Date.now();
    const frame = decodeFrame(data);
    if (!frame) {
      this.close("Malformed pipe frame");
      return;
    }
    if (frame.type === FRAME.ACK) {
      this.acknowledge(decodeUint32(frame.payload));
      return;
    }
    if (frame.type === FRAME.RESUME) {
      this.onResume(decodeUint32(frame.payload));
      return;
    }
    // Replays repeat frames already received, and frames sent while the peer
    // was away arrive past a gap that its replay fills; skip both.
    if (frame.seq !== this.received) return;
    this.received += 1;
    this.unackedBytes += data.byteLength;
    if (this.unackedBytes >= ACK_THRESHOLD_BYTES) this.sendAck();
    this.dispatch(frame);
  }

  private onPaired(): void {
    this.live = false;
    this.unackedBytes = 0;
    this.transmit(encodeFrame(FRAME.RESUME, 0, encodeUint32(this.received)));
    if (this.paired) {
      this.log("pipe resumed");
      return;
    }
    this.paired = true;
    this.lastPeerHeard = Date.now();
    this.pairWaiter?.();
    this.pairWaiter = null;
  }

  private onResume(count: number | null): void {
    if (count === null || count < this.acknowledged) {
      // Frames before `acknowledged` were already discarded.
      this.close("Pipe peer lost data it had acknowledged");
      return;
    }
    if (!this.acknowledge(count)) return;
    for (const entry of this.replay) this.transmit(entry.frame);
    this.live = true;
  }

  /** Discards replay frames the peer has received. */
  private acknowledge(count: number | null): boolean {
    if (count === null || count > this.nextSeq) {
      this.close("Pipe peer acknowledged frames that were never sent");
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
    if (this.hasWindow()) {
      for (const resolve of this.windowWaiters.splice(0)) resolve();
    }
    return true;
  }

  private dispatch(frame: Frame): void {
    if (frame.type === FRAME.OPEN) {
      this.onOpen(frame);
      return;
    }
    if (frame.type === FRAME.OPEN_OK) {
      const pending = this.pendingOpens.get(frame.streamId);
      if (!pending) return;
      this.pendingOpens.delete(frame.streamId);
      pending.resolve(pending.stream);
      return;
    }
    const pending = this.pendingOpens.get(frame.streamId);
    if (pending && frame.type === FRAME.RST) {
      this.pendingOpens.delete(frame.streamId);
      this.streams.delete(frame.streamId);
      pending.reject(new Error(decodeReset(frame.payload)));
      return;
    }
    this.streams.get(frame.streamId)?.receive(frame);
  }

  private onOpen(frame: Frame): void {
    const expectedParity = this.role === "client" ? 0 : 1;
    if (
      frame.streamId % 2 !== expectedParity ||
      this.streams.has(frame.streamId)
    ) {
      this.close("Pipe peer opened an invalid stream");
      return;
    }
    const stream = new PipeStream(frame.streamId, this);
    if (!this.onOpenRequest) {
      stream.reset("This end of the pipe does not accept streams");
      return;
    }
    if (this.streams.size >= MAX_STREAMS) {
      stream.reset(`At most ${MAX_STREAMS} pipe streams can be open`);
      return;
    }
    this.streams.set(stream.id, stream);
    this.onOpenRequest(stream, decodeOpenRequest(frame.payload));
  }

  private shutdown(reason: string): void {
    if (this.closeReason !== null) return;
    this.closeReason = reason;
    clearInterval(this.heartbeat);
    this.socket = null;
    this.live = false;
    this.replay.length = 0;
    this.replayBytes = 0;
    for (const resolve of this.windowWaiters.splice(0)) resolve();
    for (const pending of this.pendingOpens.values()) {
      pending.reject(new Error(reason));
    }
    this.pendingOpens.clear();
    for (const stream of this.streams.values()) {
      stream.close(reason, true);
    }
    for (const listener of this.closeListeners.splice(0)) listener(reason);
  }
}
