import {
  generateKeyPairSync,
  randomBytes,
  randomUUID,
  sign,
} from "node:crypto";
import { once } from "node:events";
import { createServer as httpServer } from "node:http";
import { createConnection, createServer, type AddressInfo } from "node:net";
import { http, HttpResponse, ws } from "msw";
import { it, expect } from "vitest";
import { WebSocketServer, type WebSocket } from "ws";
import { exchange, listen } from "../../../commands/__tests__/forwarding";
import { deferred } from "../../../test-fixtures/ably-realtime";
import { testContext } from "../../../test/cli-context";
import { publishSandbox } from "../sandbox-node";
import { openCliTunnel } from "../tunnel";
import { serveTunnelForward } from "../tunnel-forward";

const cli = testContext();
const origin = "https://api.okou.ai/api/node-tunnel/sandbox/";
function encode(data: unknown) {
  return Buffer.from(JSON.stringify(data)).toString("base64url");
}

it("carries HTTP and a separately scoped Agent over real relay sessions and closes them on unpublish", async ({
  onTestFinished,
}) => {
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
  let instanceId = "";
  let released = false;
  function common() {
    return { mode: "tunnel", pipeId, sub, port: 1, exp, relayUrl };
  }
  cli.use(
    ws.link(relayUrl + "/*").addEventListener("connection", ({ server }) => {
      return server.connect();
    }),
    http.post(origin + "offer", async ({ request }) => {
      const body = (await request.json()) as { nodeId: string };
      instanceId = body.nodeId;
      nodeId = "sandbox:" + runId + ":" + body.nodeId;
      pipeId = randomBytes(32).toString("base64url");
      return HttpResponse.json({
        keys,
        runId,
        nodeId: body.nodeId,
        leaseSeconds: 60,
        grant: { ...common(), hostSig: "h".repeat(43) },
      });
    }),
    http.post(origin + "connect", async ({ request }) => {
      const body = (await request.json()) as { target: string };
      const input =
        encode({ alg: "EdDSA", typ: "okou-node-ticket", kid: "test" }) +
        "." +
        encode({
          iss: "okou-api",
          sub,
          aud: nodeId,
          scope: [body.target],
          exp,
          iat: exp - 300,
          jti: randomUUID(),
        });
      const ticket =
        input +
        "." +
        sign(null, Buffer.from(input), privateKey).toString("base64url");
      return HttpResponse.json({
        instanceId,
        authorization: { nodeId, localPort: null, ticket, ticketExp: exp },
        grant: { ...common(), clientSig: "c".repeat(43) },
      });
    }),
    http.post(origin + "release", () => {
      released = true;
      return HttpResponse.json({ ok: true });
    }),
  );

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
  const controller = new AbortController();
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
  const webTunnel = await openCliTunnel({ sandbox: { runId, target }, log });
  expect(webTunnel.session.welcome.kind).toBe("sandbox");
  await expect(webTunnel.session.openStream("svc:agent")).rejects.toThrow(
    "not authorized",
  );
  const proxy = await serveTunnelForward(webTunnel, 0, target, log, "Test");
  onTestFinished(() => {
    proxy.close();
  });
  const httpPort = (proxy.address() as AddressInfo).port;
  const replies = await Promise.all(
    [1, 2].map(async () => {
      const socket = createConnection(httpPort, "127.0.0.1");
      socket.write(
        "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
      );
      const chunks: Buffer[] = [];
      for await (const bytes of socket) chunks.push(Buffer.from(bytes));
      return Buffer.concat(chunks).toString();
    }),
  );
  for (const response of replies)
    expect(response).toContain("sandbox http body");
  const agentTunnel = await openCliTunnel({
    sandbox: { runId, target: "svc:agent" },
    log,
  });
  const agentProxy = await serveTunnelForward(
    agentTunnel,
    0,
    "svc:agent",
    log,
    "Test",
  );
  onTestFinished(() => {
    agentProxy.close();
  });
  await expect(
    exchange((agentProxy.address() as AddressInfo).port),
  ).resolves.toBe("agent: request and EOF");
  await new Promise<void>((resolve) => {
    web.close(() => {
      resolve();
    });
  });
  await expect(webTunnel.session.openStream(target)).rejects.toMatchObject({
    code: "refused",
  });
  controller.abort();
  await publishing;
  expect(released).toBe(true);
  await Promise.all([webTunnel.session.closed, agentTunnel.session.closed]);
});
