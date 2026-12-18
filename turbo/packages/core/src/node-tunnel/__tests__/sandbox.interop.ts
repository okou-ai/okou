import { spawn } from "node:child_process";
import {
  generateKeyPairSync,
  randomBytes,
  randomUUID,
  sign,
} from "node:crypto";
import { once } from "node:events";
import { createServer as httpServer } from "node:http";
import {
  createConnection,
  createServer,
  type AddressInfo,
  type Server,
} from "node:net";
import { fileURLToPath } from "node:url";
import { it, expect } from "vitest";
import { WebSocketServer, type WebSocket } from "ws";
import {
  dialGuestIrohV3,
  dialProcessIrohV3,
  type IrohV3Target,
} from "../v3/local";
import { dialGuestRelay } from "../guest-relay";
import { localChannel } from "../local-channel";
import { openRelayTunnel } from "../index";
import type { NodeTunnelSession } from "../session";
const binary = fileURLToPath(
  new URL("../../../../../../crates/target/debug/okou-node", import.meta.url),
);
async function listen(server: Server) {
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return (server.address() as AddressInfo).port;
}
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
  // The Guest advertises one independently rotating pipe per target.
  const offers = new Map<string, { pipeId: string; nodeId: string }>();
  let released = false;
  function common(pipeId: string) {
    return { mode: "tunnel", pipeId, sub, port: 1, exp, relayUrl } as const;
  }
  // Only this fixture issues peer credentials, using the test key trusted by the host.
  async function openTestPeer(target: string, native = false) {
    await expect
      .poll(() => {
        return waiting.has("/v1/pipes/" + offers.get(target)?.pipeId);
      })
      .toBe(true);
    const offer = offers.get(target);
    if (!offer) throw new Error("Missing target offer");
    const { nodeId, pipeId } = offer;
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
    const dial = native ? dialGuestRelay(runId) : openRelayTunnel;
    return dial({
      grant: { ...common(pipeId), clientSig: "c".repeat(43) },
      ticket,
      expectedNodeId: nodeId,
      client: { kind: "cli", version: "test" },
      signal: controller.signal,
    });
  }

  const api = httpServer((request, response) => {
    expect(request.headers.authorization).toBe("Bearer sandbox-test");
    response.setHeader("content-type", "application/json");
    if (request.url?.endsWith("/release")) {
      released = true;
      response.end(JSON.stringify({ ok: true }));
      return;
    }
    const chunks: Buffer[] = [];
    request.on("data", (chunk: Buffer) => {
      chunks.push(chunk);
    });
    request.once("end", () => {
      const body: { nodeId: string; targets: string[] } = JSON.parse(
        Buffer.concat(chunks).toString(),
      );
      const pipeId = randomBytes(32).toString("base64url");
      const nodeId = "sandbox:" + runId + ":" + body.nodeId;
      for (const target of body.targets) offers.set(target, { nodeId, pipeId });
      response.end(
        JSON.stringify({
          keys,
          runId,
          nodeId: body.nodeId,
          leaseSeconds: 60,
          grant: { ...common(pipeId), hostSig: "h".repeat(43) },
        }),
      );
    });
  });
  const port = await listen(api);
  const child = spawn(binary, ["sandbox", runId], {
    env: {
      ...process.env,
      OKOU_TUNNEL_V3: "0",
      OKOU_TOKEN: "sandbox-test",
      OKOU_API_BACKEND_URL: "http://127.0.0.1:" + port,
    },
  });
  const exit = once(child, "exit");
  await once(child.stdout, "data");
  const socket = createConnection("/tmp/okou-node-" + runId + ".sock");
  const channel = localChannel(socket);
  return {
    relay,
    openTestPeer,
    channel,
    socket,
    child,
    exit,
    api,
    wasReleased: () => {
      return released;
    },
  };
}

it("serves exact targets over Rust and browser Yamux and closes on Guest exit", async ({
  onTestFinished,
}) => {
  const controller = new AbortController();
  const {
    relay,
    openTestPeer,
    channel,
    socket,
    child,
    exit,
    api,
    wasReleased,
  } = await setupRelay(controller);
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
  onTestFinished(async () => {
    controller.abort();
    socket.destroy();
    child.stdin.end();
    web.close();
    agent.close();
    api.close();
    for (const peer of relay.clients) peer.terminate();
    relay.close();
    await exit;
  });
  await channel.sendHeader({ ports: [webPort], agentPort, context: false });
  const ready = await channel.readHeader();
  expect(ready.targets).toContain("svc:agent");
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
  const agentTunnel = await openTestPeer("svc:agent", true);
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
  child.stdin.end();
  expect(await exit).toEqual([0, null]);
  await Promise.all([webTunnel.closed, agentTunnel.closed]);
  expect(wasReleased()).toBe(true);
});

it("ends a live native session when its V3 Sandbox publication is released", async ({
  onTestFinished,
}) => {
  const runId = randomUUID();
  const { privateKey, publicKey } = generateKeyPairSync("ed25519");
  const sub = "org:user";
  let offer: { nodeId: string; irohTransport: IrohV3Target } | undefined;
  const api = httpServer((request, response) => {
    if (request.url?.endsWith("/release")) {
      response.end("{}");
      return;
    }
    const chunks: Buffer[] = [];
    request.on("data", (chunk: Buffer) => {
      chunks.push(chunk);
    });
    request.once("end", () => {
      const body: { nodeId: string; irohTransport: IrohV3Target } = JSON.parse(
        Buffer.concat(chunks).toString(),
      );
      offer = body;
      response.end(
        JSON.stringify({
          keys: [
            { kid: "test", publicKey: publicKey.export({ format: "jwk" }).x },
          ],
          runId,
          nodeId: body.nodeId,
          leaseSeconds: 60,
          leaseId: randomUUID(),
          subject: sub,
          irohRelays: ["https://127.0.0.1:1"],
          irohRelayToken: "local-test",
        }),
      );
    });
  });
  const port = await listen(api);
  const web = httpServer((_request, response) => {
    response.end("native sandbox");
  });
  const webPort = await listen(web);
  const child = spawn(binary, ["sandbox", runId], {
    env: {
      ...process.env,
      OKOU_TUNNEL_V3: "1",
      OKOU_TOKEN: "sandbox-test",
      OKOU_API_BACKEND_URL: "http://127.0.0.1:" + port,
    },
  });
  const exit = once(child, "exit");
  onTestFinished(async () => {
    child.stdin.end();
    await exit;
    web.close();
    api.close();
  });
  await once(child.stdout, "data");
  const socket = createConnection("/tmp/okou-node-" + runId + ".sock");
  const channel = localChannel(socket);
  await channel.sendHeader({ ports: [webPort], context: false });
  const ready = await channel.readHeader();
  const target = "tcp://127.0.0.1:" + webPort;
  expect(ready.targets).toEqual([target]);
  if (!offer) throw new Error("Guest did not publish its endpoint");
  const { nodeId, irohTransport } = offer;
  const aud = "sandbox:" + runId + ":" + nodeId;
  const iat = Math.floor(Date.now() / 1000);
  const input =
    encode({ alg: "EdDSA", typ: "okou-node-ticket", kid: "test" }) +
    "." +
    encode({
      iss: "okou-api",
      sub,
      aud,
      eid: irohTransport.endpointId,
      scope: [target],
      iat,
      exp: iat + 60,
      jti: randomUUID(),
    });
  const session = await dialProcessIrohV3(binary)({
    target: irohTransport,
    ticket:
      input +
      "." +
      sign(null, Buffer.from(input), privateKey).toString("base64url"),
    expectedNodeId: aud,
    client: { kind: "cli", version: "test" },
    signal: AbortSignal.timeout(10000),
  });
  onTestFinished(() => {
    session.close();
  });
  expect(session.welcome).toMatchObject({ kind: "sandbox", version: 3 });
  const request =
    "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
  await expect(exchange(session, target, request)).resolves.toContain(
    "native sandbox",
  );
  socket.destroy();
  await session.closed;
  expect(child.exitCode).toBeNull();
});

it("returns a safe V3 dial cause to the CLI without echoing private address hints", async () => {
  const runId = randomUUID();
  const child = spawn(binary, ["sandbox", runId], {
    env: { ...process.env, OKOU_TOKEN: "sandbox-test" },
  });
  const exit = once(child, "exit");
  try {
    await once(child.stdout, "data");
    await expect(
      dialGuestIrohV3(runId)({
        client: { kind: "cli", version: "1" },
        expectedNodeId: "node",
        ticket: "private-ticket",
        target: {
          endpointId: Buffer.from(
            generateKeyPairSync("ed25519").publicKey.export({
              type: "spki",
              format: "der",
            }),
          )
            .subarray(-32)
            .toString("hex"),
          relayUrls: ["https://user:secret@relay.example"],
          directAddrs: ["10.0.0.1:4444"],
        },
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({
      code: "invalid_address",
      message: "Invalid relay or direct address",
    });
  } finally {
    child.stdin.end();
    await exit;
  }
});
