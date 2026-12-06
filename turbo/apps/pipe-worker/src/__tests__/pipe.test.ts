import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

let miniflare: Miniflare;
let baseUrl: URL;
let directory: string;

beforeAll(async () => {
  directory = await mkdtemp(join(tmpdir(), "pipe-worker-"));
  miniflare = new Miniflare(
    convertV4MiniflareOptions({
      name: "pipe-relay-test",
      scriptPath: fileURLToPath(
        new URL("../../dist/index.js", import.meta.url).href,
      ),
      modules: true,
      compatibilityDate: "2026-09-01",
      cf: false,
      telemetry: { enabled: false },
      resourcePersistencePath: directory,
      durableObjects: {
        PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
      },
    }),
  );
  baseUrl = await miniflare.ready;
});

afterAll(async () => {
  await miniflare.dispose();
  await rm(directory, { recursive: true, force: true });
});

function pipeId(): string {
  return Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString(
    "base64url",
  );
}

interface Peer {
  readonly socket: WebSocket;
  readonly next: () => Promise<string | ArrayBuffer>;
  readonly closed: Promise<{ code: number; reason: string }>;
}

async function connect(id: string, role: string): Promise<Peer> {
  const url = new URL(`/v1/pipes/${id}?role=${role}`, baseUrl);
  url.protocol = "ws:";
  const socket = new WebSocket(url.href);
  socket.binaryType = "arraybuffer";
  const queue: Array<string | ArrayBuffer> = [];
  const waiters: Array<(message: string | ArrayBuffer) => void> = [];
  socket.addEventListener("message", (event: MessageEvent) => {
    const data = event.data as string | ArrayBuffer;
    const waiter = waiters.shift();
    if (waiter) waiter(data);
    else queue.push(data);
  });
  const closed = new Promise<{ code: number; reason: string }>((resolve) => {
    socket.addEventListener("close", (event) => {
      resolve({ code: event.code, reason: event.reason });
    });
  });
  await new Promise<void>((resolve, reject) => {
    socket.addEventListener("open", () => {
      resolve();
    });
    socket.addEventListener("error", () => {
      reject(new Error(`Could not connect ${role}`));
    });
  });
  return {
    socket,
    closed,
    next: async () => {
      const queued = queue.shift();
      if (queued !== undefined) return queued;
      return new Promise((resolve) => {
        waiters.push(resolve);
      });
    },
  };
}

describe("pipe relay", () => {
  it("pairs one client with one host and forwards binary both ways", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const host = await connect(id, "host");

    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });

    client.socket.send(new Uint8Array([1, 2, 3]));
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([1, 2, 3]),
    );
    host.socket.send(new Uint8Array([4, 5]));
    expect(new Uint8Array((await client.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([4, 5]),
    );
  });

  it("ends the pipe for both sides only on an explicit close request", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const host = await connect(id, "host");
    await client.next();
    await host.next();

    client.socket.send(JSON.stringify({ type: "close", reason: "done" }));

    // Both sides learn from the message; the close frame follows it.
    expect(JSON.parse(String(await host.next()))).toEqual({
      type: "closed",
      reason: "done",
    });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "closed",
      reason: "done",
    });
  });

  it("keeps the peer open while the other side reconnects and pairs again", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const firstHost = await connect(id, "host");
    await client.next();
    await firstHost.next();

    // Any close without a close request is a drop, whatever its code.
    firstHost.socket.close(1000, "network went away");
    await firstHost.closed;
    const host = await connect(id, "host");

    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    client.socket.send(new Uint8Array([9]));
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([9]),
    );
  });

  it("replaces a socket when the same role reconnects before the drop is noticed", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const stale = await connect(id, "host");
    await client.next();
    await stale.next();

    const host = await connect(id, "host");

    expect(JSON.parse(String(await stale.next()))).toEqual({
      type: "closed",
      reason: "Replaced by a newer connection",
    });
    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    host.socket.send(new Uint8Array([7]));
    expect(new Uint8Array((await client.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([7]),
    );
  });

  it("drops frames sent while the peer is away", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    client.socket.send(new Uint8Array([1]));
    const host = await connect(id, "host");
    await host.next();
    await client.next();

    client.socket.send(new Uint8Array([2]));

    // The frame sent without a peer never arrives; the sender replays it.
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([2]),
    );
  });

  it("answers liveness pings without involving the peer", async () => {
    const client = await connect(pipeId(), "client");

    client.socket.send("ping");

    expect(await client.next()).toBe("pong");
  });

  it("rejects malformed pipe requests", async () => {
    const id = pipeId();
    const short = await miniflare.dispatchFetch(
      new URL("/v1/pipes/too-short?role=client", baseUrl).href,
      { headers: { Upgrade: "websocket" } },
    );
    expect(short.status).toBe(404);

    const plain = await miniflare.dispatchFetch(
      new URL(`/v1/pipes/${id}?role=client`, baseUrl).href,
    );
    expect(plain.status).toBe(426);

    const role = await miniflare.dispatchFetch(
      new URL(`/v1/pipes/${id}?role=admin`, baseUrl).href,
      { headers: { Upgrade: "websocket" } },
    );
    expect(role.status).toBe(400);
  });
});
