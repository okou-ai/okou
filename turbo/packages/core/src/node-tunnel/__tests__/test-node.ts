import type { Stream } from "@libp2p/interface";
import { logger } from "@libp2p/logger";
import { AbstractMessageStream } from "@libp2p/utils";
import { yamux } from "@libp2p/yamux";
import type { Uint8ArrayList } from "uint8arraylist";
import { Channel } from "../frames";

export function encodeJson(value: unknown) {
  return new TextEncoder().encode(JSON.stringify(value));
}

export class TestTransport extends AbstractMessageStream {
  constructor(
    direction: "inbound" | "outbound",
    private readonly transmit: (bytes: Uint8Array<ArrayBuffer>) => void,
  ) {
    super({ direction, log: logger("test:tunnel") });
  }
  sendData(data: Uint8ArrayList) {
    this.transmit(new Uint8Array(data.subarray()));
    return { sentBytes: data.byteLength, canSendMore: true };
  }
  sendReset() {}
  sendPause() {}
  sendResume() {}
  async close() {
    this.onTransportClosed();
  }
}

export class TestStream extends Channel {
  accept() {
    return this.sendHeader({ type: "opened" });
  }
  send(bytes: Uint8Array) {
    this.stream.send(bytes);
  }
  end() {
    void this.stream.close().catch((error: unknown) => {
      if (this.stream.status === "open") throw error;
    });
  }
  reset() {
    this.stream.abort(new Error("reset by node"));
  }
}

type Header = Record<string, unknown>;
export interface NodeHandlers {
  control: (request: Header) => unknown;
  open?: (stream: TestStream, request: Header) => void | Promise<void>;
}

export class TestNode extends TestTransport {
  control?: TestStream;
  readonly opens: Header[] = [];
  readonly controls: Header[] = [];
  readonly resets: string[] = [];
  constructor(
    send: (bytes: Uint8Array<ArrayBuffer>) => void,
    private readonly handlers: NodeHandlers,
  ) {
    super("inbound", send);
    const mux = yamux({ enableKeepAlive: false })().createStreamMuxer(this);
    mux.addEventListener("stream", (event) => {
      const stream = event.detail;
      void this.serve(stream).catch((error: unknown) => {
        if (stream.status === "open") throw error;
      });
    });
  }
  private async serve(stream: Stream) {
    const channel = new TestStream(stream);
    if (!this.control) {
      this.control = channel;
      while (stream.status === "open") {
        const request = await channel.readControl();
        if (!request) return;
        this.controls.push(request);
        const reply = this.handlers.control(request);
        if (reply !== undefined) await channel.sendHeader(reply);
      }
      return;
    }
    stream.addEventListener("close", (event) => {
      if (event.error) this.resets.push(stream.id);
    });
    const request = await channel.readHeader();
    this.opens.push(request);
    await this.handlers.open?.(channel, request);
  }
}
