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
import { PassThrough } from "node:stream";
import { CANONICAL_WORKING_DIR } from "@okouai/api-contracts/contracts/runners";
import { runDiagnosticsSchema } from "@okouai/api-contracts/validators/run-diagnostics";
import type { NodeService } from "@okouai/core/node-tunnel/host";
import {
  contextService,
  piContextService,
  acpContextService,
} from "../agent-context";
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

async function withContextStream(
  context: NodeService,
  check: (read: () => Promise<unknown>) => Promise<void>,
) {
  const controller = new AbortController();
  const { relay, openTestPeer } = await setupRelay(controller);
  const ready = deferred<void>();
  const publishing = publishSandbox(
    {
      ports: [],
      context,
      log: console.error,
      ready: () => {
        return ready.resolve();
      },
    },
    controller.signal,
  );
  try {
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
      return runDiagnosticsSchema.parse(JSON.parse(data)).context;
    };
    await check(read);
    tunnel.close();
    await tunnel.closed;
  } finally {
    controller.abort();
    for (const socket of relay.clients) socket.terminate();
    relay.close();
    await publishing;
  }
}

it("streams only the selected Codex thread's last input and resets text shares after compaction", async ({
  onTestFinished,
}) => {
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
  onTestFinished(() => {
    return rm(home, { recursive: true, force: true });
  });
  await withContextStream(contextService(home, thread), async (read) => {
    expect(await read()).toEqual({
      runtime: "codex",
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
      runtime: "codex",
      input: 30,
      window: 258400,
      bytes: { instructions: 0, assistant: 0, user: 3, calls: 0, results: 0 },
    });
  });
});

it("streams the Claude parent session, counts cache reads and writes once, and discards pre-compaction messages", async ({
  onTestFinished,
}) => {
  const home = await mkdtemp(join(tmpdir(), "claude-context-"));
  onTestFinished(() => {
    return rm(home, { recursive: true, force: true });
  });
  const folder = join(
    home,
    "projects",
    CANONICAL_WORKING_DIR.replaceAll("/", "-"),
  );
  await mkdir(folder, { recursive: true });
  const thread = randomUUID();
  const path = join(folder, thread + ".jsonl");
  const line = (value: unknown) => {
    return JSON.stringify(value) + "\n";
  };
  const message = { role: "user", content: "hello" };
  const answer = {
    role: "assistant",
    content: [{ type: "text", text: "新" }],
    usage: {
      input_tokens: 47,
      cache_creation_input_tokens: 31,
      cache_read_input_tokens: 220,
    },
  };
  await writeFile(
    path,
    line({
      type: "api-request-shape",
      shape: { system: [{ type: "text", text: "sys" }] },
    }) +
      line({ type: "api-request-blob", message }) +
      line({ type: "user", message }) +
      line({ type: "assistant", message: answer }) +
      line({
        type: "assistant",
        isSidechain: true,
        message: { ...answer, usage: { input_tokens: 999 } },
      }),
  );
  await withContextStream(contextService(home, thread, true), async (read) => {
    expect(await read()).toEqual({
      runtime: "claude-code",
      input: 298,
      window: null,
      bytes: { instructions: 3, user: 5, assistant: 3, calls: 0, results: 0 },
    });
    await appendFile(
      path,
      line({ type: "system", subtype: "compact_boundary" }) +
        line({ type: "user", message: { role: "user", content: "sum" } }),
    );
    expect(await read()).toEqual({
      runtime: "claude-code",
      input: null,
      window: null,
      bytes: { instructions: 3, user: 3, assistant: 0, calls: 0, results: 0 },
    });
  });
});

it("uses the Pi SDK projection and clears stale usage while compaction settles", async () => {
  let compact = false;
  const service = piContextService(() => {
    return {
      tokens: compact ? null : 511,
      contextWindow: 1000,
      systemPrompt: "sys",
      messages: compact
        ? [{ role: "compactionSummary", summary: "short" }]
        : [
            { role: "user", content: "u" },
            {
              role: "assistant",
              content: [
                { type: "thinking", thinking: "hidden" },
                { type: "toolCall", arguments: { x: 1 } },
              ],
            },
            {
              role: "toolResult",
              content: [
                { type: "text", text: "ok" },
                { type: "image", data: "ignored" },
              ],
            },
          ],
    };
  });
  await withContextStream(service, async (read) => {
    expect(await read()).toEqual({
      runtime: "pi",
      input: 511,
      window: 1000,
      bytes: { instructions: 3, user: 1, assistant: 0, calls: 7, results: 2 },
    });
    compact = true;
    expect(await read()).toEqual({
      runtime: "pi",
      input: null,
      window: 1000,
      bytes: { instructions: 8, user: 0, assistant: 0, calls: 0, results: 0 },
    });
  });
});

it("passes the most recent ACP window through the relay and stops on malformed frames", async () => {
  const input = new PassThrough();
  const controller = new AbortController();
  const service = acpContextService(
    input,
    () => {
      return controller.abort();
    },
    controller.signal,
  );
  const frame = {
    runtime: "antigravity",
    input: 31,
    window: 4096,
    bytes: { instructions: 0, user: 3, assistant: 2, calls: 4, results: 5 },
  };
  input.write(JSON.stringify(frame) + "\n");
  await withContextStream(service, async (read) => {
    expect(await read()).toEqual(frame);
    input.write(JSON.stringify({ ...frame, input: 20 }) + "\n");
    expect(await read()).toEqual({ ...frame, input: 20 });
  });
  input.write(JSON.stringify({ ...frame, content: "private" }) + "\n");
  expect(controller.signal.aborted).toBe(true);
  input.destroy();
});
