import type { NativeTunnelLink, NodeTunnelStream } from "../session";
import { ByteStreamChannel } from "../v3/mux";

export function encodeJson(value: unknown) {
  return new TextEncoder().encode(JSON.stringify(value));
}

export class TestStream extends ByteStreamChannel {
  private stream?: NodeTunnelStream;
  private bodyWriter?: WritableStreamDefaultWriter<Uint8Array>;
  override body() {
    return (this.stream ??= super.body());
  }
  private output() {
    return (this.bodyWriter ??= this.body().writable.getWriter());
  }
  accept() {
    return this.sendHeader({ type: "opened" });
  }
  send(bytes: Uint8Array) {
    void this.output()
      .write(bytes)
      .catch(() => {
        return undefined;
      });
  }
  end() {
    void this.output()
      .close()
      .catch(() => {
        return undefined;
      });
  }
  reset() {
    this.abort(new Error("reset by node"));
  }
}

type Header = Record<string, unknown>;
export interface NodeHandlers {
  onClose?: (node: TestNode) => void;
  control: (request: Header) => unknown;
  open?: (stream: TestStream, request: Header) => void | Promise<void>;
}

// Each open supplies a pair of independent, backpressured V3 byte streams.
export class TestNode implements NativeTunnelLink {
  private settle!: (reason: string) => void;
  readonly closed = new Promise<string>((resolve) => {
    this.settle = resolve;
  });
  private readonly streams = new Set<(error: Error | string) => void>();
  private stopped = false;
  get streamCount() {
    return this.streams.size;
  }
  constructor(
    private readonly handlers: NodeHandlers,
    private readonly direct = false,
  ) {}
  networkStats() {
    return {
      direct: this.direct,
      rttMs: 12,
      homeRelay: "wnam.relay.okou.site",
      pathRelay: this.direct ? undefined : "wnam.relay.okou.site",
    };
  }

  close(reason = "closed") {
    if (this.stopped) return;
    this.stopped = true;
    this.handlers.onClose?.(this);
    this.settle(reason);
    for (const abort of this.streams) abort(new Error(reason));
  }

  // The browser WASM transport rejects pending reads with a string.
  failReads(reason: string) {
    for (const abort of this.streams) abort(reason);
  }

  async open() {
    if (this.stopped) throw new Error("Node closed");
    const controllers: TransformStreamDefaultController<Uint8Array>[] = [];
    const direction = () => {
      return new TransformStream<Uint8Array, Uint8Array>({
        start(controller) {
          controllers.push(controller);
        },
      });
    };
    const outgoing = direction();
    const incoming = direction();
    const callbacks: (() => void)[] = [];
    const onClose = (callback: () => void) => {
      callbacks.push(callback);
    };
    const control = !this.control;
    const abort = (error: Error | string) => {
      if (!this.streams.delete(abort)) return;
      if (!control && !this.stopped) {
        this.resets.push(typeof error === "string" ? error : error.message);
      }
      for (const controller of controllers) controller.error(error);
      for (const callback of callbacks) callback();
    };
    this.streams.add(abort);
    const peer = new TestStream({
      readable: outgoing.readable,
      writable: incoming.writable,
      abort,
      onClose,
    });
    void this.serve(peer).catch(abort);
    return new ByteStreamChannel({
      readable: incoming.readable,
      writable: outgoing.writable,
      abort,
      onClose,
    });
  }
  control?: TestStream;
  readonly opens: Header[] = [];
  readonly controls: Header[] = [];
  readonly resets: string[] = [];
  async serve(channel: TestStream) {
    if (!this.control) {
      this.control = channel;
      while (!this.stopped) {
        const request = await channel.readControl();
        if (!request) return;
        this.controls.push(request);
        const reply = this.handlers.control(request);
        if (reply !== undefined) await channel.sendHeader(reply);
      }
      return;
    }
    const request = await channel.readHeader();
    this.opens.push(request);
    await this.handlers.open?.(channel, request);
  }
}
