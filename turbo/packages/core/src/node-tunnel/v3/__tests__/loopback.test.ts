import { afterEach, expect, it, vi } from "vitest";
import { probeLoopback } from "../loopback";

afterEach(() => {
  vi.unstubAllGlobals();
});

const uploadLimit = 1024 * 1024;

async function openStream() {
  const key = crypto.randomUUID();
  const id = crypto.randomUUID();
  const nonce = crypto.randomUUID();
  const commands: unknown[] = [];
  const proof = {
    nonce,
    hostId: crypto.randomUUID(),
    signature: "a".repeat(86),
  };
  const network = { direct: true, rttMs: 1, homeRelay: null, pathRelay: null };
  const ready = { session: crypto.randomUUID(), key, network };

  class Socket {
    static OPEN = 1;
    static data: Socket;
    readyState = 1;
    bufferedAmount = 0;
    frames: Uint8Array[] = [];
    onopen?: () => void;
    onmessage?: (event: MessageEvent) => void;
    onerror?: () => void;
    onFull?: () => void;

    constructor(url: string) {
      expect(url).toBe("ws://127.0.0.1:18443/v3/window");
      queueMicrotask(() => {
        this.onopen?.();
      });
    }

    receive(data: ArrayBuffer | string) {
      this.onmessage?.(new MessageEvent("message", { data }));
    }

    send(value: string | Uint8Array) {
      if (typeof value !== "string") {
        this.frames.push(value);
        this.bufferedAmount += value.byteLength;
        if (this.bufferedAmount >= uploadLimit) this.onFull?.();
        return;
      }
      const message: unknown = JSON.parse(value);
      if (typeof message === "string") commands.push(message);
      else if (message && typeof message === "object") {
        if ("challenge" in message) this.receive(JSON.stringify(proof));
        if ("ticket" in message) this.receive(JSON.stringify(ready));
        if ("session" in message && message.session === ready.session) {
          Socket.data = this;
          this.receive(JSON.stringify({ key, id }));
        }
      }
    }

    close() {
      this.readyState = 3;
    }
  }
  vi.stubGlobal("location", { origin: "https://app.okou.ai" });
  vi.stubGlobal("WebSocket", Socket);
  const probe = await probeLoopback(new AbortController().signal);
  if (!probe) throw new Error("Bridge unavailable");
  const link = await probe.dial({
    bridgeNonce: nonce,
    ticket: "test",
    ticketExp: 123,
    target: {
      nodeId: crypto.randomUUID(),
      endpointId: "a".repeat(64),
      directAddrs: [],
      relayUrls: [],
    },
  });
  const stream = (await link.open()).body();
  return { stream, link, data: Socket.data, id, commands };
}

it("returns download credit while reading the response after an upload FIN", async () => {
  const { stream, data, id, commands } = await openStream();
  const writer = stream.writable.getWriter();
  await writer.write(Uint8Array.of(1));
  await writer.close();
  expect(data.frames).toEqual([Uint8Array.of(1), new Uint8Array()]);

  const reader = stream.readable.getReader();
  for (let i = 0; i < 16; i++) data.receive(Uint8Array.of(i).buffer);
  expect(commands).toEqual([]);
  for (let i = 0; i < 16; i++) {
    expect((await reader.read()).value).toEqual(Uint8Array.of(i));
    if (i === 7) expect(commands).toEqual([`ack:${id}`]);
  }
  data.receive(new ArrayBuffer(0));
  expect((await reader.read()).done).toBe(true);
  expect(commands).toEqual([`ack:${id}`, `ack:${id}`]);
});

async function blockedUpload() {
  const context = await openStream();
  const full = new Promise<void>((resolve) => {
    context.data.onFull = resolve;
  });
  const writing = context.stream.writable
    .getWriter()
    .write(new Uint8Array(2 * uploadLimit));
  await full;
  return { ...context, writing };
}

it("cancels a backpressured upload exactly once", async () => {
  const { stream, data, id, commands, writing } = await blockedUpload();
  stream.reset("cancelled", "closed");
  stream.reset("cancelled", "aborted");
  await expect(writing).rejects.toMatchObject({ name: "AbortError" });
  expect(data.bufferedAmount).toBe(uploadLimit);
  expect(commands).toEqual([id]);
});

it("rejects an interrupted download without a FIN", async () => {
  const { stream, data, commands, id } = await openStream();
  const reading = stream.readable.getReader().read();
  data.onerror?.();
  await expect(reading).rejects.toThrow("Missing local stream FIN");
  expect(commands).toEqual([id]);
});

it("releases a blocked stream when the session closes", async () => {
  const { link, data, writing } = await blockedUpload();
  link.close("done");
  await expect(writing).rejects.toMatchObject({ name: "AbortError" });
  expect(data.readyState).toBe(3);
  expect(link.streamCount).toBe(0);
});
