import {
  generateKeyPairSync,
  randomBytes,
  randomUUID,
  sign,
} from "node:crypto";
import { appendFile, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import { createServer as httpServer } from "node:http";
import { createServer, type AddressInfo } from "node:net";
import { http, HttpResponse, ws } from "msw";
import { it, expect } from "vitest";
import { WebSocketServer, type WebSocket } from "ws";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import { listen } from "../../../commands/__tests__/forwarding";
import { deferred } from "../../../test-fixtures/ably-realtime";
import { testContext } from "../../../test/cli-context";
import { publishSandbox } from "../sandbox-node";

const cli = testContext();
const origin = "https://api.okou.ai/api/node-tunnel/sandbox/";
function encode(data: unknown) {
  return Buffer.from(JSON.stringify(data)).toString("base64url");
}

async function exchange(
  session: NodeTunnelSession,
  target: string,
  request: string,
) {
  const stream = await session.openStream(target);
  const writer = stream.writable.getWriter();
  await writer.write(Buffer.from(request));
  await writer.close();
  return new Response(stream.readable).text();
}

async function setupRelay(controller: AbortController) {
  const relay = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  await once(relay, "listening");
  const relayUrl = "ws://127.0.0.1:" + (relay.address() as AddressInfo).port;
  const waiting = new Map<string, WebSocket>();
  relay.on("connection", (socket, request) => {
    const path = new URL(request.url ?? "/", relayUrl).pathname;
    const peer = waiting.get(path);
    socket.on("message", (bytes, binary) => {
      if (!binary) socket.send("pong");
      else (peer ?? waiting.get(path))?.send(bytes);
    });
    waiting.set(path, socket);
    if (peer) {
      peer.send('{"type":"paired"}');
      socket.send('{"type":"paired"}');
      peer.on("close", () => {
        return socket.close();
      });
      socket.on("close", () => {
        return peer.close();
      });
    }
  });
  const runId = randomUUID();
  const { privateKey, publicKey } = generateKeyPairSync("ed25519");
  const keys = [
    { kid: "test", publicKey: publicKey.export({ format: "jwk" }).x },
  ];
  const sub = "org:user";
  const exp = Math.floor(Date.now() / 1000) + 300;
  let pipeId = "",
    nodeId = "";
  let released = false;
  function common() {
    return { mode: "tunnel", pipeId, sub, port: 1, exp, relayUrl } as const;
  }
  // Only this fixture issues peer credentials, using the test key trusted by the host.
  function openTestPeer(target: string) {
    const input =
      encode({ alg: "EdDSA", typ: "okou-node-ticket", kid: "test" }) +
      "." +
      encode({
        iss: "okou-api",
        sub,
        aud: nodeId,
        scope: [target],
        exp,
        iat: exp - 300,
        jti: randomUUID(),
      });
    const ticket =
      input +
      "." +
      sign(null, Buffer.from(input), privateKey).toString("base64url");
    return openRelayTunnel({
      grant: { ...common(), clientSig: "c".repeat(43) },
      ticket,
      expectedNodeId: nodeId,
      client: { kind: "cli", version: "test" },
      signal: controller.signal,
    });
  }

  cli.use(
    ws.link(relayUrl + "/*").addEventListener("connection", ({ server }) => {
      return server.connect();
    }),
    http.post(origin + "offer", async ({ request }) => {
      const body = (await request.json()) as {
        nodeId: string;
        targets: string[];
      };
      pipeId = randomBytes(32).toString("base64url");
      nodeId =
        body.targets[0] === "svc:agent:context"
          ? `context:${runId}:${body.nodeId}:${pipeId}`
          : "sandbox:" + runId + ":" + body.nodeId;
      return HttpResponse.json({
        keys,
        runId,
        nodeId: body.nodeId,
        leaseSeconds: 60,
        grant: { ...common(), hostSig: "h".repeat(43) },
      });
    }),
    http.post(origin + "release", () => {
      released = true;
      return HttpResponse.json({ ok: true });
    }),
  );

  return {
    relay,
    waiting,
    openTestPeer,
    wasReleased: () => {
      return released;
    },
  };
}

it("carries HTTP and a separately scoped Agent over real relay sessions and closes them on unpublish", async ({
  onTestFinished,
}) => {
  const controller = new AbortController();
  const { relay, waiting, openTestPeer, wasReleased } =
    await setupRelay(controller);
  const web = httpServer((_request, response) => {
    return response.end("sandbox http body");
  });
  const webPort = await listen(web);
  const agent = createServer({ allowHalfOpen: true }, (socket) => {
    const chunks: Buffer[] = [];
    socket.on("data", (chunk) => {
      return chunks.push(chunk);
    });
    socket.on("end", () => {
      return socket.end("agent: " + Buffer.concat(chunks).toString());
    });
  });
  const agentPort = await listen(agent);
  let connectedAtPublication = false;
  const ready = deferred<void>();
  const log = (message: string) => {
    throw new Error(message);
  };
  const publishing = publishSandbox(
    {
      ports: [webPort],
      agentPort,
      log,
      ready: () => {
        connectedAtPublication = waiting.size > 0;
        return ready.resolve();
      },
    },
    controller.signal,
  );
  onTestFinished(async () => {
    controller.abort();
    web.close();
    agent.close();
    for (const socket of relay.clients) socket.terminate();
    relay.close();
    await publishing;
  });
  await Promise.race([ready.promise, publishing]);
  expect(connectedAtPublication).toBe(true);
  const target = "tcp://127.0.0.1:" + webPort;
  const webTunnel = await openTestPeer(target);
  expect(webTunnel.welcome.kind).toBe("sandbox");
  await expect(webTunnel.openStream("svc:agent")).rejects.toThrow(
    "not authorized",
  );
  const request =
    "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
  const replies = await Promise.all([
    exchange(webTunnel, target, request),
    exchange(webTunnel, target, request),
  ]);
  for (const response of replies)
    expect(response).toContain("sandbox http body");
  const agentTunnel = await openTestPeer("svc:agent");
  await expect(
    exchange(agentTunnel, "svc:agent", "request and EOF"),
  ).resolves.toBe("agent: request and EOF");
  await new Promise<void>((resolve) => {
    web.close(() => {
      resolve();
    });
  });
  await expect(webTunnel.openStream(target)).rejects.toMatchObject({
    code: "refused",
  });
  controller.abort();
  await publishing;
  expect(wasReleased()).toBe(true);
  await Promise.all([webTunnel.closed, agentTunnel.closed]);
});

it("streams only the selected Codex thread's last input and resets text shares after compaction", async ({
  onTestFinished,
}) => {
  const controller = new AbortController();
  const { relay, openTestPeer } = await setupRelay(controller);
  const home = await mkdtemp(join(tmpdir(), "agent-context-"));
  const folder = join(home, "sessions", "2026", "12", "11");
  await mkdir(folder, { recursive: true });
  const thread = randomUUID();
  const path = join(folder, `rollout-2026-12-11T01-02-03-${thread}.jsonl`);
  const row = (type: string, payload: unknown) => {
    return JSON.stringify({ type, payload }) + "\n";
  };
  const usage = (input: number) => {
    return row("event_msg", {
      type: "token_count",
      info: {
        last_token_usage: { input_tokens: input },
        total_token_usage: { input_tokens: 999999 },
        model_context_window: 258400,
      },
    });
  };
  await writeFile(
    path,
    row("response_item", {
      type: "custom_tool_call_output",
      output: "private",
    }) + usage(100),
  );
  await writeFile(
    join(folder, `rollout-other-${randomUUID()}.jsonl`),
    usage(123),
  );
  const ready = deferred<void>();
  const publishing = publishSandbox(
    {
      ports: [],
      context: { home, thread },
      log: console.error,
      ready: () => {
        return ready.resolve();
      },
    },
    controller.signal,
  );
  onTestFinished(async () => {
    controller.abort();
    for (const socket of relay.clients) socket.terminate();
    relay.close();
    await publishing;
    await rm(home, { recursive: true, force: true });
  });
  await Promise.race([ready.promise, publishing]);
  const tunnel = await openTestPeer("svc:agent");
  const stream = await tunnel.openStream("svc:agent");
  const reader = stream.readable.getReader();
  const read = async () => {
    let data = "";
    while (!data.includes("\n")) {
      const { value, done } = await reader.read();
      if (done) throw new Error("Stream closed");
      data += new TextDecoder().decode(value);
    }
    return JSON.parse(data) as unknown;
  };
  expect(await read()).toEqual({
    input: 100,
    window: 258400,
    bytes: { instructions: 0, assistant: 0, user: 0, calls: 0, results: 7 },
  });
  await appendFile(
    path,
    row("compacted", {
      replacement_history: [
        { type: "message", role: "user", content: [{ text: "新" }] },
      ],
    }) + usage(30),
  );
  expect(await read()).toEqual({
    input: 30,
    window: 258400,
    bytes: { instructions: 0, assistant: 0, user: 3, calls: 0, results: 0 },
  });
  tunnel.close();
  await tunnel.closed;
  controller.abort();
  await publishing;
});
