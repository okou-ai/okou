import {
  FRAME,
  KEEPALIVE_INTERVAL_MS,
  MAX_FRAME_PAYLOAD_BYTES,
  MAX_STREAMS,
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
  type Frame,
  type OpenRequest,
} from "./frames";

export type PipeRole = "client" | "host";

export interface PipeStreamHandlers {
  /** Call `stream.consumed()` once the chunk has been delivered locally. */
  readonly onData: (chunk: Uint8Array) => void;
  readonly onEnd: () => void;
  readonly onReset: (message: string) => void;
  readonly onStderr?: (chunk: Uint8Array) => void;
  readonly onExit?: (code: number) => void;
}

export class PipeStream {
  private credit = STREAM_WINDOW_BYTES;
  private creditWaiters: Array<() => void> = [];
  private unacknowledged = 0;
  private localEnded = false;
  private remoteEnded = false;
  private closedState = false;
  handlers: PipeStreamHandlers | null = null;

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

  sendStderr(chunk: Uint8Array): void {
    if (this.closedState) return;
    for (
      let offset = 0;
      offset < chunk.byteLength;
      offset += MAX_FRAME_PAYLOAD_BYTES
    ) {
      this.connection.send(
        encodeFrame(
          FRAME.STDERR,
          this.id,
          chunk.subarray(offset, offset + MAX_FRAME_PAYLOAD_BYTES),
        ),
      );
    }
  }

  sendExit(code: number): void {
    if (this.closedState) return;
    this.connection.send(encodeFrame(FRAME.EXIT, this.id, encodeUint32(code)));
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
      case FRAME.DATA:
        this.handlers?.onData(frame.payload);
        return;
      case FRAME.WINDOW: {
        const increment = decodeUint32(frame.payload);
        if (!increment) return;
        this.credit += increment;
        for (const resolve of this.creditWaiters.splice(0)) resolve();
        return;
      }
      case FRAME.END:
        if (this.remoteEnded) return;
        this.remoteEnded = true;
        this.handlers?.onEnd();
        this.finishIfDone();
        return;
      case FRAME.STDERR:
        this.handlers?.onStderr?.(frame.payload);
        return;
      case FRAME.EXIT: {
        const code = decodeUint32(frame.payload);
        this.handlers?.onExit?.(code ?? 1);
        return;
      }
      case FRAME.RST:
        this.close(decodeReset(frame.payload), true);
        return;
      default:
        this.reset(`Unknown frame type ${frame.type}`);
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

export type OpenRequestHandler = (
  stream: PipeStream,
  request: OpenRequest | null,
) => void;

export class PipeConnection {
  private readonly streams = new Map<number, PipeStream>();
  private readonly pendingOpens = new Map<number, PendingOpen>();
  private nextStreamId: number;
  private paired = false;
  private pairWaiter: (() => void) | null = null;
  private keepalive: ReturnType<typeof setInterval> | null = null;
  private closeReason: string | null = null;
  private inbound: Promise<void> = Promise.resolve();
  private readonly closeListeners: Array<(reason: string) => void> = [];
  onOpenRequest: OpenRequestHandler | null = null;

  private constructor(
    private readonly socket: WebSocket,
    readonly role: PipeRole,
  ) {
    // Stream IDs never collide: clients open odd IDs, hosts open even IDs.
    this.nextStreamId = role === "client" ? 1 : 2;
    socket.binaryType = "arraybuffer";
    socket.addEventListener("message", (event) => {
      const data: unknown = event.data;
      // Some WebSocket implementations deliver Blob despite binaryType;
      // decode in arrival order so frames are never reordered.
      this.inbound = this.inbound.then(async () => {
        this.onMessage(data instanceof Blob ? await data.arrayBuffer() : data);
      });
    });
    socket.addEventListener("close", (event) => {
      this.shutdown(event.reason || `Pipe closed (${event.code})`);
    });
    socket.addEventListener("error", () => {
      this.shutdown("Pipe transport error");
    });
  }

  /** Opens the relay WebSocket; call `waitForPeer` before sending. */
  static async open(url: string, role: PipeRole): Promise<PipeConnection> {
    const target = new URL(url);
    target.searchParams.set("role", role);
    const socket = new WebSocket(target);
    await new Promise<void>((resolve, reject) => {
      const onOpen = () => {
        cleanup();
        resolve();
      };
      const onFailure = () => {
        cleanup();
        reject(
          new Error(`Could not connect to the pipe relay at ${target.origin}`),
        );
      };
      const cleanup = () => {
        socket.removeEventListener("open", onOpen);
        socket.removeEventListener("error", onFailure);
        socket.removeEventListener("close", onFailure);
      };
      socket.addEventListener("open", onOpen);
      socket.addEventListener("error", onFailure);
      socket.addEventListener("close", onFailure);
    });
    return new PipeConnection(socket, role);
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

  send(frame: Uint8Array): void {
    if (this.closeReason !== null) return;
    this.socket.send(frame);
  }

  close(reason = "Pipe closed"): void {
    if (this.closeReason === null) {
      try {
        this.socket.close(1000, reason.slice(0, 120));
      } catch {
        // The socket is already closing.
      }
    }
    this.shutdown(reason);
  }

  /** Internal: removes a finished stream. */
  forget(id: number): void {
    this.streams.delete(id);
  }

  private onClose(listener: (reason: string) => void): () => void {
    this.closeListeners.push(listener);
    return () => {
      const index = this.closeListeners.indexOf(listener);
      if (index !== -1) this.closeListeners.splice(index, 1);
    };
  }

  private onMessage(data: unknown): void {
    if (typeof data === "string") {
      if (!this.paired && data.includes('"paired"')) {
        this.paired = true;
        this.keepalive = setInterval(() => {
          this.send(encodeFrame(FRAME.PING, 0));
        }, KEEPALIVE_INTERVAL_MS);
        this.keepalive.unref();
        this.pairWaiter?.();
        this.pairWaiter = null;
      }
      return;
    }
    if (!(data instanceof ArrayBuffer)) return;
    const frame = decodeFrame(data);
    if (!frame) {
      this.close("Malformed pipe frame");
      return;
    }
    if (frame.type === FRAME.PING) return;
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
    if (this.keepalive) clearInterval(this.keepalive);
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
