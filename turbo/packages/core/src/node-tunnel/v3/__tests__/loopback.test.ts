import { afterEach, expect, it, vi } from "vitest";
import { probeLoopback } from "../loopback";

afterEach(() => {
  vi.unstubAllGlobals();
});

async function openStream() {
  const key = crypto.randomUUID();
  const id = crypto.randomUUID();
  const nonce = crypto.randomUUID();
  const commands: unknown[] = [];
  const frames: Uint8Array[] = [];
  let stalled = false;
  let unblock!: () => void;
  const blocked = new Promise<void>((resolve) => {
    unblock = resolve;
  });
  class Socket {
    static OPEN = 1;
    isData = false;
    readyState = 1;
    onopen?: () => void;
    onmessage?: (event: MessageEvent) => void;
    onerror?: () => void;

    constructor(url: string) {
      expect(url).toBe("ws://127.0.0.1:18443/v3/window");
      queueMicrotask(() => {
        this.onopen?.();
      });
    }

    get bufferedAmount() {
      if (this.isData && stalled && frames.length === 16) {
        unblock();
        return 1024 * 1024;
      }
      return 0;
    }

    receive(data: ArrayBuffer | string) {
      this.onmessage?.(new MessageEvent("message", { data }));
    }

    send(value: string | Uint8Array) {
      if (typeof value !== "string") {
        frames.push(value);
        return;
      }
      const message: unknown = JSON.parse(value);
      if (typeof message === "string") {
        commands.push(message);
      } else if (message && typeof message === "object") {
        if ("challenge" in message) {
          this.receive(
            JSON.stringify({
              nonce,
              hostId: crypto.randomUUID(),
              signature: "a".repeat(86),
            }),
          );
        } else if ("ticket" in message) {
          this.receive(
            JSON.stringify({
              session: crypto.randomUUID(),
              key,
              network: {
                direct: true,
                rttMs: 1,
                homeRelay: null,
                pathRelay: null,
              },
            }),
          );
        } else if ("session" in message) {
          this.isData = true;
          connected(this);
          this.receive(JSON.stringify({ key, id }));
        }
      }
    }

    close() {
      this.readyState = 3;
    }
  }
  let connected!: (socket: Socket) => void;
  const data = new Promise<Socket>((resolve) => {
    connected = resolve;
  });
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
  return {
    stream,
    link,
    data: await data,
    id,
    frames,
    commands,
    stall() {
      stalled = true;
      return blocked;
    },
  };
}

it("returns download credit as the consumer reads and preserves FIN", async () => {
  const { stream, data, id, commands } = await openStream();
  const reader = stream.readable.getReader();
  for (let i = 0; i < 16; i++) data.receive(Uint8Array.of(i).buffer);
  expect(commands).toEqual([]);
  for (let i = 0; i < 8; i++) {
    expect((await reader.read()).value).toEqual(Uint8Array.of(i));
  }
  expect(commands).toEqual([`ack:${id}`]);
  data.receive(new ArrayBuffer(0));
  for (let i = 8; i < 16; i++) {
    expect((await reader.read()).value).toEqual(Uint8Array.of(i));
  }
  expect((await reader.read()).done).toBe(true);
  expect(commands).toEqual([`ack:${id}`, `ack:${id}`]);
});

it("cancels a backpressured upload out of band exactly once", async () => {
  const { stream, data, id, commands, frames, stall } = await openStream();
  const blocked = stall();
  const writing = stream.writable
    .getWriter()
    .write(new Uint8Array(2 * 1024 * 1024));
  await blocked;
  stream.reset("cancelled", "closed");
  stream.reset("cancelled", "aborted");
  await expect(writing).rejects.toMatchObject({ name: "AbortError" });
  expect(
    frames.reduce((sum, frame) => {
      return sum + frame.length;
    }, 0),
  ).toBe(1024 * 1024);
  expect(commands).toEqual([id]);
  expect(data.readyState).toBe(3);
});

it("rejects an interrupted download without a FIN", async () => {
  const { stream, data, commands, id } = await openStream();
  const reading = stream.readable.getReader().read();
  data.onerror?.();
  await expect(reading).rejects.toThrow("Missing local stream FIN");
  expect(commands).toEqual([id]);
});

it("keeps the response readable after the upload FIN", async () => {
  const { stream, frames, data, commands } = await openStream();
  const writer = stream.writable.getWriter();
  await writer.write(Uint8Array.of(1));
  await writer.close();
  expect(frames).toEqual([Uint8Array.of(1), new Uint8Array()]);
  data.receive(Uint8Array.of(2).buffer);
  data.receive(new ArrayBuffer(0));
  const reader = stream.readable.getReader();
  expect((await reader.read()).value).toEqual(Uint8Array.of(2));
  expect((await reader.read()).done).toBe(true);
  expect(commands).toEqual([]);
});

it("releases a blocked stream when the session closes", async () => {
  const { stream, data, link, stall, commands } = await openStream();
  const blocked = stall();
  const writing = stream.writable
    .getWriter()
    .write(new Uint8Array(2 * 1024 * 1024));
  await blocked;
  link.close("done");
  await expect(writing).rejects.toMatchObject({ name: "AbortError" });
  expect(await link.closed).toBe("Bridge closed");
  expect(data.readyState).toBe(3);
  expect(link.streamCount).toBe(0);
  expect(commands).toEqual([]);
});
