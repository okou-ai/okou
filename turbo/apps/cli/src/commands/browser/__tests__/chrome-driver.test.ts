import { randomUUID } from "node:crypto";
import { on, once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { http, passthrough } from "msw";
import { expect, it } from "vitest";
import { WebSocket, WebSocketServer } from "ws";
import { number, object, unknown } from "zod";
import { server as mockServer } from "../../../mocks/server";
import { chromePageBinding, connectChromeDriver } from "../chrome-driver";

it("rejects an older extension before exposing its binding to the CLI", () => {
  const old = { origin: "https://example.org", background: true };
  expect(chromePageBinding.safeParse(old).success).toBe(false);
  expect(chromePageBinding.safeParse({ ...old, pageDriver: 1 }).success).toBe(
    true,
  );
});

const snapshotMethod = "Accessibility.getFullAXTree";
const reply = object({
  id: number().optional(),
  result: unknown().optional(),
  error: unknown().optional(),
});

// Drive the actual local CDP endpoint. Only the remote Chrome peer is synthetic.
async function exchange(method: string, frames: unknown[]) {
  const requests: unknown[] = [];
  const directory = await mkdtemp(join(tmpdir(), "okou-cdp-"));
  const path = join(directory, "cdp.sock");
  const server = createServer();
  const bridge = new WebSocketServer({ server });
  bridge.on("connection", (socket) => {
    connectChromeDriver(socket, "https://example.org", (request) => {
      requests.push(request);
      return Promise.resolve(frames.shift());
    });
  });
  server.listen(path);
  await once(server, "listening");
  mockServer.use(
    http.get("http://localhost/cdp", () => {
      return passthrough();
    }),
  );
  const client = new WebSocket(`ws+unix://${path}:/cdp`);
  try {
    await once(client, "open");
    client.send(
      JSON.stringify({
        id: 1,
        method: "Target.attachToTarget",
        params: { targetId: "okou-target" },
      }),
    );
    client.send(JSON.stringify({ id: 2, method, sessionId: "okou-page" }));
    for await (const [data] of on(client, "message", { close: ["close"] })) {
      const message = reply.parse(JSON.parse(String(data)));
      if (message.id === 2) return { ...message, requests };
    }
    throw new Error("Missing driver reply");
  } finally {
    client.terminate();
    for (const socket of bridge.clients) socket.terminate();
    const closed = once(bridge, "close");
    bridge.close();
    await closed;
    server.close();
    await once(server, "close");
    await rm(directory, { recursive: true, force: true });
  }
}

function snapshot(...frames: unknown[]) {
  return exchange(snapshotMethod, frames);
}

it("tells the caller how to fill a number and when to inspect a changed value", async () => {
  for (const [error, hint] of Object.entries({
    NUMBER_REQUIRES_FILL: "Use fill",
    INVALID_NUMBER: "complete number",
    NUMBER_CHANGED: "Check the page",
  })) {
    const result = await exchange("Input.insertText", [{ error }]);
    expect(result.error).toMatchObject({
      message: expect.stringContaining(hint),
    });
  }
});

it("requests a fresh snapshot when Chrome is still navigating", async () => {
  const result = await snapshot({ error: "NAVIGATION_PENDING" });
  expect(result.error).toMatchObject({
    message: expect.stringContaining("fresh snapshot"),
  });
});

it("delivers an ordinary protocol 2 response with one request", async () => {
  const result = { nodes: [{ name: { value: "Tennis" } }] };
  const received = await snapshot({ result });
  expect(received.result).toEqual(result);
  expect(received.requests).toEqual([
    { method: snapshotMethod, params: { okouSnapshotChunks: true } },
  ]);
});

it("reassembles one CDP reply even when UTF-8 characters span blocks", async () => {
  const snapshotId = randomUUID();
  const nodes = Array.from({ length: 2800 }, (_, index) => {
    return { nodeId: String(index), name: { value: "网球🎾".repeat(34) } };
  });
  const result = { nodes };
  const bytes = Buffer.from(JSON.stringify(result));
  const block = 384 * 1024;
  const offsets = [0, block, 2 * block];
  const frames = offsets.map((offset) => {
    return {
      snapshotId,
      offset,
      total: bytes.length,
      chunk: bytes.subarray(offset, offset + block).toString("base64"),
      done: offset + block >= bytes.length,
    };
  });
  const received = await snapshot(...frames);
  expect(received.result).toEqual(result);
  expect(received.requests).toEqual([
    { method: snapshotMethod, params: { okouSnapshotChunks: true } },
    ...offsets.slice(1).map((offset) => {
      return {
        method: "Okou.readSnapshotChunk",
        params: { snapshotId, offset },
      };
    }),
  ]);
});

it("rejects mismatched screenshot chunks without returning page data", async () => {
  const bytes = Buffer.from(JSON.stringify({ nodes: [{ name: "private" }] }));
  const received = await exchange("Page.captureScreenshot", [
    {
      snapshotId: randomUUID(),
      offset: 0,
      total: bytes.length,
      chunk: bytes.toString("base64"),
      done: true,
    },
  ]);
  expect(received.error).toMatchObject({
    message: expect.stringContaining("SNAPSHOT_INVALID"),
  });
  expect(received.result).toBeUndefined();
  expect(JSON.stringify(received.error)).not.toContain("private");
});

function firstBlock() {
  return {
    snapshotId: randomUUID(),
    offset: 0,
    total: 1200000,
    chunk: Buffer.alloc(384 * 1024).toString("base64"),
    done: false,
  };
}

it("rejects a skipped block without exposing partial page data", async () => {
  const start = firstBlock();
  const received = await snapshot(start, { ...start, offset: 768 * 1024 });
  expect(received.error).toMatchObject({
    message: expect.stringContaining("SNAPSHOT_INVALID"),
  });
  expect(received.result).toBeUndefined();
});

it("reports an interrupted snapshot without replaying the read", async () => {
  const received = await snapshot(firstBlock(), { error: "SNAPSHOT_EXPIRED" });
  expect(received.error).toMatchObject({
    message: expect.stringContaining("SNAPSHOT_EXPIRED"),
  });
  expect(received.requests).toHaveLength(2);
});

it("identifies the legacy size limit while keeping arbitrary debugger errors private", async () => {
  const limit = await snapshot({
    error: "Response exceeds the Chrome message limit",
  });
  expect(limit.error).toMatchObject({
    message: expect.stringContaining("Chrome message limit"),
  });
  const failure = await snapshot({ error: "https://example.org/private" });
  expect(failure.error).toMatchObject({
    message: expect.stringMatching(/^Action unavailable/),
  });
  expect(JSON.stringify(failure.error)).not.toContain("private");
});
