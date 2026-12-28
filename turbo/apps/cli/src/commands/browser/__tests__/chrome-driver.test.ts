import { randomUUID } from "node:crypto";
import { EventEmitter, on, once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { http, passthrough } from "msw";
import { expect, it } from "vitest";
import { WebSocket, WebSocketServer } from "ws";
import { type infer as Infer, number, object, string, unknown } from "zod";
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
  sessionId: string().optional(),
  result: unknown().optional(),
  error: unknown().optional(),
});

// Drive the actual local CDP endpoint. Only the remote Chrome peer is synthetic.
async function withDriver<T>(
  handle: (request: unknown) => Promise<unknown>,
  run: (
    client: WebSocket,
    receive: () => Promise<Infer<typeof reply>>,
  ) => Promise<T>,
) {
  const directory = await mkdtemp(join(tmpdir(), "okou-cdp-"));
  const path = join(directory, "cdp.sock");
  const server = createServer();
  const bridge = new WebSocketServer({ server });
  bridge.on("connection", (socket) => {
    connectChromeDriver(
      socket,
      {
        origin: "https://example.org",
        background: true,
        pageDriver: 1,
      },
      handle,
    );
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
    const messages = on(client, "message", { close: ["close"] });
    async function receive() {
      for (;;) {
        const next = await messages.next();
        if (next.done) throw new Error("Missing driver reply");
        const message = reply.parse(JSON.parse(String(next.value[0])));
        if (message.id !== undefined) return message;
      }
    }
    client.send(
      JSON.stringify({
        id: 1,
        method: "Target.attachToTarget",
        params: { targetId: "okou-target" },
      }),
    );
    expect(await receive()).toMatchObject({
      id: 1,
      result: { sessionId: "okou-page" },
    });
    return await run(client, receive);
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

it("blocks both halves of Enter on older extensions without disabling other keys", async () => {
  const forwarded: unknown[] = [];
  await withDriver(
    (request) => {
      forwarded.push(request);
      return Promise.resolve({ result: {} });
    },
    async (client, receive) => {
      const method = "Input.dispatchKeyEvent";
      const send = (id: number, type: string, key: string) => {
        return client.send(
          JSON.stringify({
            id,
            method,
            sessionId: "okou-page",
            params: { type, key },
          }),
        );
      };
      send(2, "keyDown", "Enter");
      send(3, "keyUp", "Enter");
      for (const id of [2, 3]) {
        expect(await receive()).toMatchObject({
          id,
          error: {
            message: expect.stringContaining(
              "Update the Okou Chrome extension",
            ),
          },
        });
      }
      send(4, "keyDown", "Escape");
      send(5, "keyUp", "Escape");
      expect(await receive()).toMatchObject({ id: 4, result: {} });
      expect(await receive()).toMatchObject({ id: 5, result: {} });
      expect(forwarded).toEqual([
        { method, params: { type: "keyDown", key: "Escape" } },
        { method, params: { type: "keyUp", key: "Escape" } },
      ]);
    },
  );
});

function exchange(
  method: string,
  frames: unknown[],
  params?: Record<string, unknown>,
) {
  const requests: unknown[] = [];
  return withDriver(
    (request) => {
      requests.push(request);
      return Promise.resolve(frames.shift());
    },
    async (client, receive) => {
      client.send(
        JSON.stringify({ id: 2, method, params, sessionId: "okou-page" }),
      );
      const message = await receive();
      expect(message.id).toBe(2);
      return { ...message, requests };
    },
  );
}

it("rejects only the overflow while a slow Chrome peer drains accepted commands in order", async () => {
  const gate = new EventEmitter();
  const blocked = once(gate, "release");
  const requests: unknown[] = [];
  const accepted = Array.from({ length: 64 }, (_, index) => {
    const backendNodeId = index + 1;
    return {
      method: "DOM.resolveNode",
      params:
        index % 2 === 0
          ? { backendNodeId, objectGroup: "agent-browser" }
          : { backendNodeId, executionContextId: 3 },
    };
  });
  const sessionId = "okou-page";
  await withDriver(
    async (request) => {
      requests.push(request);
      await blocked;
      return { result: {} };
    },
    async (client, receive) => {
      for (const [index, command] of accepted.entries()) {
        client.send(JSON.stringify({ id: index + 2, sessionId, ...command }));
      }
      const overflow = [
        {
          method: "DOM.resolveNode",
          params: { backendNodeId: 65, objectGroup: "agent-browser" },
        },
        { method: "Runtime.callFunctionOn", params: { objectId: "private" } },
        { method: "Input.insertText", params: { text: "private" } },
      ];
      for (const [index, command] of overflow.entries()) {
        const id = 66 + index;
        client.send(JSON.stringify({ id, sessionId, ...command }));
        const reply = await receive();
        expect(reply).toMatchObject({
          id,
          sessionId,
          error: {
            code: -32000,
            message: expect.stringContaining("queue full"),
          },
        });
        expect(JSON.stringify(reply)).not.toContain("private");
      }
      expect(requests).toEqual([accepted[0]]);
      gate.emit("release");
      for (const index of accepted.keys()) {
        expect(await receive()).toMatchObject({
          id: index + 2,
          sessionId,
          result: {},
        });
      }
      const followUp = { method: "Input.insertText", params: { text: "once" } };
      client.send(JSON.stringify({ id: 69, sessionId, ...followUp }));
      expect(await receive()).toMatchObject({ id: 69, sessionId, result: {} });
      expect(requests).toEqual([...accepted, followUp]);
    },
  );
});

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

it("reports an unconfirmed click without sending it a second time", async () => {
  const method = "Input.dispatchMouseEvent";
  const params = {
    type: "mouseReleased",
    button: "left",
    clickCount: 1,
    x: 80,
    y: 40,
  };
  const result = await exchange(
    method,
    [{ error: "CLICK_UNCONFIRMED" }],
    params,
  );
  expect(result.requests).toEqual([{ method, params }]);
  expect(result.error).toMatchObject({
    message: expect.stringContaining(
      "Inspect the page and do not replay the click",
    ),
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
