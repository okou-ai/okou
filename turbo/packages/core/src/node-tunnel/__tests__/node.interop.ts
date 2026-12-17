import { terminalChannel } from "../terminal";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import {
  createCipheriv,
  createPrivateKey,
  randomBytes,
  randomUUID,
  sign,
} from "node:crypto";
import {
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { WebSocket, WebSocketServer, type RawData } from "ws";
import { openBrowserService, secureDesktopStream } from "../browser";
import { openNodeExec } from "../exec";
import { nodeTunnelFetch } from "../http";
import { openRelayTunnel } from "../index";
import { NodeTunnelError, type NodeTunnelSession } from "../session";
import { connectNodeTunnelV3 } from "../v3/client";
import { verifyBridgeDescriptor } from "../v3/crypto";
import type { WebSocketConstructor, WebSocketLike } from "../v3/bridge-ws";

const repoRoot = fileURLToPath(new URL("../../../../../../", import.meta.url));
const binary = join(repoRoot, "crates/target/debug/okou-node");
const ticketFixture = join(repoRoot, "fixtures/node-tunnel/tickets.json");
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const SEED = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";
const privateKey = createPrivateKey({
  key: Buffer.concat([
    Buffer.from("302e020100300506032b657004220420", "hex"),
    Buffer.from(SEED, "hex"),
  ]),
  format: "der",
  type: "pkcs8",
});
const client = { kind: "cli", version: "interop" } as const;
const encoder = new TextEncoder();

/** Whether `pid` runs; a killed child lingering as a zombie does not count. */
function processRuns(pid: number): boolean {
  if (process.platform === "linux") {
    const status = `/proc/${pid}/status`;
    return (
      existsSync(status) && !/^State:\s+Z/m.test(readFileSync(status, "utf8"))
    );
  }
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

function ticket(overrides: Record<string, unknown> = {}): string {
  const now = Math.floor(Date.now() / 1000);
  const b64 = (value: unknown) => {
    return Buffer.from(JSON.stringify(value)).toString("base64url");
  };
  const input = `${b64({ alg: "EdDSA", typ: "okou-node-ticket", kid: "test" })}.${b64(
    {
      iss: "okou-api",
      aud: NODE_ID,
      sub: "org_1:user_1",
      scope: ["svc:meta", "svc:fs", "svc:exec", "tcp"],
      iat: now,
      exp: now + 300,
      jti: randomUUID(),
      ...overrides,
    },
  )}`;
  return `${input}.${sign(null, Buffer.from(input), privateKey).toString("base64url")}`;
}

/** Loopback stand-in for pipe-worker: pairs host/client by pipe ID. */
class TestRelay {
  readonly server: WebSocketServer;
  readonly sockets = new Map<
    string,
    { host?: WebSocket; client?: WebSocket }
  >();

  constructor() {
    this.server = new WebSocketServer({ host: "127.0.0.1", port: 0 });
    this.server.on("connection", (socket, request) => {
      const url = new URL(request.url ?? "/", "http://relay");
      if (url.searchParams.get("mode") !== "tunnel") {
        socket.close();
        return;
      }
      const pipeId = url.pathname.split("/").pop() ?? "";
      const role = url.searchParams.get("role") === "host" ? "host" : "client";
      const pair = this.sockets.get(pipeId) ?? {};
      pair[role] = socket;
      this.sockets.set(pipeId, pair);
      socket.on("close", () => {
        const peer = role === "host" ? pair.client : pair.host;
        peer?.close();
        this.sockets.delete(pipeId);
      });
      socket.on("message", (data: RawData, isBinary) => {
        const peer = role === "host" ? pair.client : pair.host;
        if (isBinary) {
          if (peer?.readyState === WebSocket.OPEN)
            peer.send(data, { binary: true });
          return;
        }
        if (data.toString() === "ping") {
          socket.send("pong");
          return;
        }
        const message = JSON.parse(data.toString()) as {
          type: string;
          reason: string;
        };
        if (message.type === "close" && peer?.readyState === WebSocket.OPEN) {
          peer.send(JSON.stringify({ type: "closed", reason: message.reason }));
        }
      });
      if (
        pair.host?.readyState === WebSocket.OPEN &&
        pair.client?.readyState === WebSocket.OPEN
      ) {
        pair.host.send(JSON.stringify({ type: "paired" }));
        pair.client.send(JSON.stringify({ type: "paired" }));
      }
    });
  }

  get url(): string {
    const address = this.server.address();
    if (typeof address !== "object" || address === null)
      throw new Error("relay not listening");
    return `ws://127.0.0.1:${address.port}`;
  }

  close(): void {
    for (const client of this.server.clients) client.terminate();
    this.server.close();
  }
}

class NodeProcess {
  readonly child: ChildProcessWithoutNullStreams;
  readonly ready: Promise<void>;

  constructor() {
    const dir = mkdtempSync(join(tmpdir(), "okou-node-interop-"));
    const keys = join(dir, "keys.json");
    writeFileSync(keys, readFileSync(ticketFixture));
    this.child = spawn(
      binary,
      [
        "desktop",
        "--app-version",
        "interop",
        "--dev-node-id",
        NODE_ID,
        "--dev-ticket-keys",
        keys,
      ],
      { stdio: ["pipe", "pipe", "pipe"], env: { ...process.env, HOME: dir } },
    );
    this.child.stderr.resume();
    const lines = createInterface({ input: this.child.stdout });
    this.ready = new Promise<void>((resolve, reject) => {
      lines.on("line", (line) => {
        const message = JSON.parse(line) as { type: string };
        if (message.type === "ready") resolve();
      });
      this.child.once("exit", (code) => {
        reject(new Error(`node exited early (${code})`));
      });
    });
  }

  control(message: unknown): void {
    this.child.stdin.write(`${JSON.stringify(message)}\n`);
  }

  async stop(): Promise<void> {
    if (this.child.exitCode !== null) return;
    const exited = new Promise((resolve) => {
      return this.child.once("exit", resolve);
    });
    this.child.stdin.end();
    await exited;
  }
}

function pipeToken(): string {
  return randomBytes(32).toString("base64url");
}

async function readAll(stream: ReadableStream<Uint8Array>): Promise<string> {
  return new Response(stream).text();
}

if (!existsSync(binary)) {
  throw new Error(
    `okou-node binary not found at ${binary}; build it with cargo build -p okou-node or run from crates/`,
  );
}

describe("Rust node ↔ TypeScript client", () => {
  let node: NodeProcess;
  let pipes: TestRelay;

  beforeAll(async () => {
    node = new NodeProcess();
    await node.ready;
    pipes = new TestRelay();
    await new Promise<void>((resolve) => {
      pipes.server.once("listening", resolve);
    });
  });

  afterAll(async () => {
    pipes.close();
    await node.stop();
  });

  async function connectNode(
    t = ticket(),
    kind: "web" | "cli" = "cli",
  ): Promise<NodeTunnelSession> {
    const pipe = {
      pipeId: pipeToken(),
      sub: "org_1:user_1",
      port: 1,
      exp: Math.floor(Date.now() / 1000) + 300,
      relayUrl: pipes.url,
    };
    node.control({
      type: "devPipeWake",
      payload: { ...pipe, mode: "tunnel", hostSig: pipeToken() },
    });
    return openRelayTunnel({
      grant: { ...pipe, clientSig: pipeToken() },
      ticket: t,
      expectedNodeId: NODE_ID,
      client: { ...client, kind },
      signal: AbortSignal.timeout(5000),
    });
  }

  it("pairs an encrypted terminal stream on an existing browser Control relay and isolates Network revocation", async () => {
    const server = new WebSocketServer({ host: "127.0.0.1", port: 0 });
    await new Promise<void>((resolve) => {
      server.once("listening", resolve);
    });
    const address = server.address();
    if (typeof address === "string" || !address)
      throw new Error("Missing test socket");
    const key = randomBytes(32);
    const connected = new Promise<WebSocket>((resolve) => {
      server.once("connection", resolve);
    });
    node.control({
      type: "rendezvous",
      credentials: {
        url: "ws://127.0.0.1:" + address.port,
        key: key.toString("base64url"),
      },
    });
    const socket = await connected;
    const notify = (name: string, data: unknown) => {
      const nonce = randomBytes(12);
      const cipher = createCipheriv("aes-256-gcm", key, nonce);
      const event = JSON.stringify({
        name,
        data,
        until: Math.floor(Date.now() / 1000) + 60,
      });
      socket.send(
        Buffer.concat([
          nonce,
          cipher.update(event),
          cipher.final(),
          cipher.getAuthTag(),
        ]).toString("base64url"),
      );
    };
    const sub = "org_1:user_1:owner";
    const signed = ticket({
      sub,
      owner: true,
      scope: ["svc:control"],
      operations: ["meta", "resources", "terminal", "desktop"],
    });
    const control = await connectNode(signed, "web");
    const network = await connectNode(
      ticket({ scope: ["svc:network"], operations: ["tcp"] }),
    );
    const agent = await connectNode(
      ticket({ scope: ["svc:control"], operations: ["meta", "exec"] }),
    );
    try {
      expect(control.welcome.services).toStrictEqual(["svc:control"]);
      expect(network.welcome.services).toStrictEqual(["svc:network"]);
      await expect(control.openStream("svc:terminal")).rejects.toMatchObject({
        code: "unauthorized",
      });
      await expect(
        control.openStream("tcp://127.0.0.1:1"),
      ).rejects.toMatchObject({ code: "policy_denied" });
      await expect(network.openStream("svc:exec")).rejects.toMatchObject({
        code: "policy_denied",
      });
      await expect(
        agent.reauth(ticket({ scope: ["svc:network"], operations: ["tcp"] })),
      ).rejects.toMatchObject({ code: "ticket_invalid" });
      const pairId = randomUUID();
      const pairingKey = pipeToken();
      notify("pairStream", {
        ticketId:
          sub + "/" + control.welcome.sessionId + "/svc:terminal/" + pairId,
        pairingKey,
      });
      const stream = await control.openStream("svc:terminal", { pairId });
      const terminal = await terminalChannel(stream, pairingKey);
      await terminal.send({ type: "list" });
      expect(await terminal.receive()).toMatchObject({
        ids: expect.any(Array),
      });
      notify("accessRevoked", "network");
      await network.closed;
      await agent.reauth(
        ticket({
          scope: ["svc:control"],
          operations: ["meta", "exec"],
        }),
      );
      // Restore Network and exercise revocation in the opposite order.
      const restored = await connectNode(
        ticket({ scope: ["svc:network"], operations: ["tcp"] }),
      );
      const echo = createServer((connection) => {
        connection.on("error", () => {
          connection.destroy();
        });
        connection.pipe(connection);
      });
      try {
        await new Promise<void>((resolve) => {
          echo.listen(0, "127.0.0.1", resolve);
        });
        const listener = echo.address();
        if (!listener || typeof listener === "string")
          throw new Error("Missing echo port");
        const destination = "tcp://127.0.0.1:" + listener.port;
        const [left, right] = await Promise.all([
          restored.openStream(destination),
          restored.openStream(destination),
        ]);
        const roundTrip = async (tcp: typeof left, value: string) => {
          const writer = tcp.writable.getWriter();
          await writer.write(encoder.encode(value));
          writer.releaseLock();
          const reader = tcp.readable.getReader();
          const reply = await reader.read();
          reader.releaseLock();
          expect(reply.value).toStrictEqual(encoder.encode(value));
        };
        await Promise.all([roundTrip(left, "A"), roundTrip(right, "B")]);
        left.reset("cancelled", "First listener closed");
        notify("accessRevoked", "control");
        await agent.closed;
        await roundTrip(right, "C");
        right.reset("cancelled", "Done");
      } finally {
        restored.close();
        echo.close();
      }
      stream.reset("cancelled", "Close one view");
      const meta = await nodeTunnelFetch(control, "svc:meta", {
        method: "GET",
        path: "/v1/meta",
        ticket: signed,
      });
      expect(meta.status).toBe(200);
      await meta.json();
    } finally {
      control.close();
      network.close();
      agent.close();
      socket.terminate();
      server.close();
    }
  });

  it("handshakes over Pipe and reads /v1/meta", async () => {
    const t = ticket();
    const session = await connectNode(t);
    expect(session.welcome).toMatchObject({
      version: 2,
      nodeId: NODE_ID,
      kind: "desktop",
    });
    const response = await nodeTunnelFetch(session, "svc:meta", {
      method: "GET",
      path: "/v1/meta",
      ticket: t,
    });
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({
      nodeId: NODE_ID,
      kind: "desktop",
    });
    session.close();
  });

  it.each([
    ["expired", { iat: 1_000, exp: 2_000 }, "ticket_expired"],
    ["wrong audience", { aud: randomUUID() }, "wrong_audience"],
  ])("rejects a %s ticket", async (_name, overrides, code) => {
    await expect(connectNode(ticket(overrides))).rejects.toMatchObject({
      code,
    });
  });

  it("keeps the live resource stream open across an agent revocation", async () => {
    const signed = ticket({
      owner: true,
      sub: "org_1:user_1:owner",
      scope: ["svc:resources"],
    });
    const owner = await connectNode(signed);
    const agent = await connectNode();
    const response = await nodeTunnelFetch(owner, "svc:resources", {
      method: "GET",
      path: "/v1/resources",
      headers: { Accept: "text/event-stream" },
      ticket: signed,
      signal: AbortSignal.timeout(15_000),
    });
    const decoder = new TextDecoder();
    let pending = "";
    const reader = response.body.getReader();
    const next = async () => {
      while (!pending.includes("\n\n")) {
        const { value, done } = await reader.read();
        if (done) throw new Error("Resource subscription ended early");
        pending += decoder.decode(value, { stream: true });
      }
      const boundary = pending.indexOf("\n\n");
      const event = pending.slice(0, boundary);
      pending = pending.slice(boundary + 2);
      return event;
    };
    expect(await next()).toMatch(/^data: .*"cpuIdle":/);
    node.control({ type: "devAgentAccessRevoked" });
    await agent.closed;
    expect(await next()).toMatch(/^(data: |: keepalive)/);
    owner.close();
  });

  it("rejects a forged signature", async () => {
    const forged = `${ticket().slice(0, -4)}AAAA`;
    await expect(connectNode(forged)).rejects.toBeInstanceOf(NodeTunnelError);
  });

  it("resets targets outside the ticket scope with policy_denied", async () => {
    const t = ticket({ scope: ["svc:meta"] });
    const session = await connectNode(t);
    await expect(session.openStream("svc:exec")).rejects.toMatchObject({
      code: "policy_denied",
    });
    await expect(session.openStream("tcp://127.0.0.1:1")).rejects.toMatchObject(
      {
        code: "policy_denied",
      },
    );
    session.close();
  });

  it("multiplexes streams and applies window backpressure to a tcp target", async () => {
    let received = 0;
    const target: { resume: (() => void) | null } = { resume: null };
    const server = createServer((socket) => {
      socket.pause();
      target.resume = () => {
        socket.on("data", (chunk: Buffer) => {
          received += chunk.byteLength;
        });
        socket.resume();
      };
    });
    await new Promise<void>((resolve) => {
      return server.listen(0, "127.0.0.1", resolve);
    });
    const address = server.address();
    if (typeof address !== "object" || address === null)
      throw new Error("no port");

    const t = ticket();
    const session = await connectNode(t);
    const [tcp, meta] = await Promise.all([
      session.openStream(`tcp://127.0.0.1:${address.port}`),
      nodeTunnelFetch(session, "svc:meta", {
        method: "GET",
        path: "/v1/meta",
        ticket: t,
      }),
    ]);
    expect(meta.status).toBe(200);
    await meta.text();

    const writer = tcp.writable.getWriter();
    let written = 0;
    const total = 12 * 1024 * 1024;
    const write = (async () => {
      const chunk = new Uint8Array(256 * 1024);
      while (written < total) {
        await writer.write(chunk);
        written += chunk.byteLength;
      }
    })();
    await new Promise((resolve) => {
      return setTimeout(resolve, 500);
    });
    // The target is not reading, so the writer stalls once windows and the
    // socket buffers fill instead of buffering everything in memory.
    expect(written).toBeLessThan(total);
    target.resume?.();
    await write;
    await writer.close();
    await expect
      .poll(
        () => {
          return received;
        },
        { timeout: 10_000 },
      )
      .toBe(total);
    session.close();
    server.close();
  });

  it("round-trips a file across multiple windows and aborts a stalled reader without losing the session", async () => {
    const dir = mkdtempSync(join(tmpdir(), "tunnel-file-"));
    const path = encodeURIComponent(join(dir, "file"));
    const token = ticket();
    const session = await connectNode(token);
    try {
      const source = randomBytes(8 * 1024 * 1024);
      const upload = await nodeTunnelFetch(session, "svc:fs", {
        ticket: token,
        method: "PUT",
        path: `/v1/fs/write?path=${path}`,
        body: source,
      });
      expect(upload.status).toBe(204);
      const abort = new AbortController();
      const download = (signal?: AbortSignal) => {
        return nodeTunnelFetch(session, "svc:fs", {
          ticket: token,
          method: "GET",
          path: `/v1/fs/read?path=${path}`,
          signal,
        });
      };
      const interrupted = await download(abort.signal);
      const complete = await download();
      const contents = await new Response(complete.body).arrayBuffer();
      expect(source.equals(new Uint8Array(contents))).toBe(true);
      abort.abort();
      await expect(
        new Response(interrupted.body).arrayBuffer(),
      ).rejects.toThrow();
      await session.reauth(ticket());
    } finally {
      session.close();
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("discards a partial upload when the connection is lost", async () => {
    const dir = mkdtempSync(join(tmpdir(), "tunnel-drop-"));
    const path = join(dir, "existing");
    const token = ticket();
    const session = await connectNode(token);
    try {
      writeFileSync(path, "original");
      const stream = await session.openStream("svc:fs");
      const writer = stream.writable.getWriter();
      await writer.write(
        encoder.encode(
          `PUT /v1/fs/write?path=${encodeURIComponent(path)} HTTP/1.1\r\nAuthorization: Bearer ${token}\r\nContent-Length: 123456\r\n\r\npartial`,
        ),
      );
      await expect
        .poll(() => {
          return readdirSync(dir);
        })
        .toHaveLength(2);
      session.close();
      await expect
        .poll(() => {
          return readdirSync(dir);
        })
        .toStrictEqual(["existing"]);
      expect(readFileSync(path, "utf8")).toBe("original");
    } finally {
      session.close();
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("runs a command and kills an argv command when the stream is cancelled", async () => {
    const t = ticket();
    const session = await connectNode(t);
    const echo = await openNodeExec(session, {
      ticket: t,
      argv: ["sh", "-c", "cat; echo done >&2"],
    });
    await echo.writeStdin(encoder.encode("hello"));
    await echo.closeStdin();
    expect(await readAll(echo.stdout)).toBe("hello");
    expect(await readAll(echo.stderr)).toBe("done\n");
    await expect(echo.exit).resolves.toStrictEqual({
      code: 0,
      signal: null,
      timedOut: false,
    });

    const marker = join(mkdtempSync(join(tmpdir(), "okou-exec-")), "pid");
    const sleeper = await openNodeExec(session, {
      ticket: t,
      argv: ["sh", "-c", `echo $$ > ${marker}; exec sleep 60`],
    });
    await expect
      .poll(() => {
        return existsSync(marker) && readFileSync(marker, "utf8").trim() !== "";
      })
      .toBe(true);
    const pid = Number(readFileSync(marker, "utf8").trim());
    sleeper.cancel();
    await expect
      .poll(
        () => {
          return processRuns(pid);
        },
        { timeout: 5000 },
      )
      .toBe(false);
    session.close();
  });

  it("keeps a script running after a cancel until a signal stops it", async () => {
    const t = ticket();
    const session = await connectNode(t);
    let pid = 0;
    const detached = await openNodeExec(session, {
      ticket: t,
      script: "exec sleep 60",
      onStarted: (started) => {
        pid = started.pid;
      },
    });
    await expect
      .poll(() => {
        return pid;
      })
      .toBeGreaterThan(0);
    detached.cancel();
    await new Promise((resolve) => {
      return setTimeout(resolve, 300);
    });
    expect(processRuns(pid)).toBe(true);
    process.kill(-pid, "SIGKILL");
    await expect
      .poll(
        () => {
          return processRuns(pid);
        },
        { timeout: 5000 },
      )
      .toBe(false);

    const stopped = await openNodeExec(session, {
      ticket: t,
      script: "sleep 60",
    });
    await stopped.signal("KILL");
    await expect(stopped.exit).resolves.toMatchObject({
      code: null,
      signal: "KILL",
    });

    const truncations: unknown[] = [];
    const long = await openNodeExec(session, {
      ticket: t,
      script: "head -c 5000 /dev/zero | tr '\\0' x",
      maxTransferBytes: 100,
      onTruncated: (truncated) => {
        truncations.push(truncated);
      },
    });
    expect(await readAll(long.stdout)).toBe("x".repeat(100));
    await expect(long.exit).resolves.toMatchObject({
      code: 0,
      stdoutBytes: 5000,
      stderrBytes: 0,
    });
    expect(truncations).toStrictEqual([
      { stream: "stdout", bytesSent: 100, path: expect.any(String) },
    ]);
    session.close();
  });

  it("re-authenticates a session with a fresh ticket", async () => {
    const session = await connectNode();
    await session.reauth(ticket({ exp: Math.floor(Date.now() / 1000) + 600 }));
    expect(session.welcome.ticketExp).toBeGreaterThan(Date.now() / 1000 + 500);
    session.close();
  });

  it("fails in-flight work when the relay connection drops", async () => {
    const relay = new TestRelay();
    await new Promise<void>((resolve) => {
      return relay.server.once("listening", resolve);
    });
    const pipeId = pipeToken();
    const grant = {
      relayUrl: relay.url,
      pipeId,
      sub: "org_1:user_1",
      port: 1,
      exp: Math.floor(Date.now() / 1000) + 300,
      clientSig: pipeToken(),
    };
    node.control({
      type: "devPipeWake",
      payload: {
        pipeId,
        sub: grant.sub,
        port: grant.port,
        exp: grant.exp,
        hostSig: pipeToken(),
        mode: "tunnel",
        relayUrl: relay.url,
      },
    });
    const t = ticket();
    const session = await openRelayTunnel({
      grant,
      ticket: t,
      client,
      expectedNodeId: NODE_ID,
      signal: AbortSignal.timeout(10_000),
    });
    const before = await nodeTunnelFetch(session, "svc:meta", {
      method: "GET",
      path: "/v1/meta",
      ticket: t,
    });
    expect(before.status).toBe(200);
    await before.text();

    const pending = await session.openStream("svc:fs");
    const during = pending.readable.getReader().read();
    relay.sockets.get(pipeId)?.client?.terminate();
    await expect(during).rejects.toThrow();
    await session.closed;
    await expect(session.openStream("svc:meta")).rejects.toThrow();
    relay.close();
  });

  it("resumes an encrypted PTY and transfers exclusive control between members", async () => {
    const relay = new TestRelay();
    await new Promise<void>((resolve) => {
      relay.server.once("listening", resolve);
    });
    const sessions: NodeTunnelSession[] = [];
    async function open(user: string) {
      const ticketId = randomUUID();
      const pairingKey = pipeToken();
      const sub = "org_1:" + user;
      const pipe = {
        pipeId: pipeToken(),
        sub,
        port: 81,
        exp: Math.floor(Date.now() / 1000) + 300,
        relayUrl: relay.url,
      };
      const authorization = {
        ticket: ticket({
          scope: ["svc:terminal"],
          jti: ticketId,
          owner: true,
          sub: sub + ":owner",
          link: "relay:" + sub + ":81",
        }),
        nodeId: NODE_ID,
      };
      node.control({
        type: "devPipeWake",
        payload: {
          ...pipe,
          mode: "tunnel",
          hostSig: pipeToken(),
          desktop: { ticketId, pairingKey },
        },
      });
      const { session, stream } = await openBrowserService({
        authorization,
        grant: { ...pipe, clientSig: pipeToken() },
        version: "test",
        target: "svc:terminal",
        signal: AbortSignal.timeout(10000),
      });
      sessions.push(session);
      await expect(session.openStream("svc:exec")).rejects.toMatchObject({
        code: "policy_denied",
      });
      const channel = await terminalChannel(stream, pairingKey);
      async function until(pattern: RegExp) {
        let output = "";
        while (!pattern.test(output)) {
          const message = await channel.receive();
          if (message.type === "output")
            output += Buffer.from(message.data, "base64").toString();
          else if (message.type === "detached") throw new Error("PTY stopped");
        }
        return output;
      }
      return { ...channel, session, until };
    }
    try {
      const first = await open("user_a");
      await first.send({ type: "create" });
      const snapshot = await first.receive();
      if (snapshot.type !== "snapshot") throw new Error("Missing PTY");
      const id = snapshot.id;
      await first.send({ type: "resize", id, cols: 101, rows: 33 });
      await first.send({
        type: "input",
        id,
        data: "export VALUE=original; stty size\r",
      });
      await first.until(/33 101/);
      const second = await open("user_b");
      await second.send({ type: "list" });
      expect(await second.receive()).toMatchObject({ ids: [id] });
      await second.send({ type: "attach", id });
      expect(await second.receive()).toMatchObject({
        type: "snapshot",
        cols: 101,
        rows: 33,
      });
      await second.until(/33 101/);
      await second.send({ type: "take", id });
      while (true) {
        const message = await first.receive();
        if (message.type === "control" && !message.control) break;
      }
      await first.send({ type: "input", id, data: "export VALUE=wrong\r" });
      await first.send({ type: "list" });
      while ((await first.receive()).type !== "list") {
        /* drain prior output */
      }
      first.session.close();
      await second.send({ type: "input", id, data: "echo result-$VALUE\r" });
      await second.until(/result-original/);
      second.session.close();
      const resumed = await open("user_a");
      await resumed.send({ type: "attach", id });
      await resumed.until(/result-original/);
      await resumed.send({ type: "end", id });
      await resumed.send({ type: "list" });
      while (true) {
        const message = await resumed.receive();
        if (message.type === "list") {
          expect(message.ids).toStrictEqual([]);
          break;
        }
      }
    } finally {
      for (const session of sessions) session.close();
      relay.close();
    }
  });
  function configureScreen(enabled: boolean, screenRecording = true) {
    node.control({
      type: "configure",
      hostId: NODE_ID,
      workspaces: [],
      permissions: { accessibility: true, screenRecording },
      nativeScreen: enabled,
    });
  }

  async function openNativeScreen() {
    const pairingKey = pipeToken();
    const relay = new TestRelay();
    await new Promise<void>((resolve) => {
      return relay.server.once("listening", resolve);
    });
    const ticketId = randomUUID();
    const pipe = {
      pipeId: pipeToken(),
      sub: "org_1:user_1",
      port: 88,
      exp: Math.floor(Date.now() / 1000) + 300,
      relayUrl: relay.url,
    };
    const authorization = {
      ticket: ticket({
        scope: ["svc:screen"],
        jti: ticketId,
        owner: true,
        sub: pipe.sub + ":owner",
        link: "relay:" + pipe.sub + ":88",
      }),
      nodeId: NODE_ID,
    };
    node.control({
      type: "devPipeWake",
      payload: {
        ...pipe,
        mode: "tunnel",
        hostSig: pipeToken(),
        desktop: { ticketId, pairingKey },
      },
    });
    const { session, stream } = await openBrowserService({
      authorization,
      grant: { ...pipe, clientSig: pipeToken() },
      version: "test",
      target: "svc:screen",
      signal: AbortSignal.timeout(10_000),
    });
    return {
      session,
      pairingKey,
      pair: (key = pairingKey) => {
        return secureDesktopStream(stream, key, "okou-screen-v2");
      },
      close() {
        session.close();
        relay.close();
      },
    };
  }

  it("requires local consent and both permissions before starting native video", async () => {
    for (const [enabled, recording] of [
      [false, true],
      [true, false],
    ] as const) {
      configureScreen(enabled, recording);
      const screen = await openNativeScreen();
      try {
        await expect(screen.pair()).rejects.toThrow();
      } finally {
        screen.close();
        configureScreen(false);
      }
    }
  });

  it("ends an authenticated native stream when the host disables screen access", async () => {
    configureScreen(true);
    const screen = await openNativeScreen();
    try {
      const secure = await screen.pair();
      expect(new TextDecoder().decode(await secure.receive())).toBe("OKS2");
      // While video negotiation is pending the clipboard is queued, with
      // no access to the OS. Revocation must also close this second open.
      const clipboard = await screen.session.openStream("svc:screen");
      const closed = expect(
        secureDesktopStream(clipboard, screen.pairingKey, "okou-clipboard-v1"),
      ).rejects.toThrow();
      configureScreen(false);
      await expect(secure.receive()).rejects.toThrow();
      await closed;
    } finally {
      screen.close();
      configureScreen(false);
    }
  });

  it("restricts desktop tickets to the paired screen stream", async () => {
    configureScreen(true);
    const screen = await openNativeScreen();
    try {
      expect(screen.session.welcome.services).toStrictEqual(["svc:screen"]);
      expect(screen.session.welcome.screenFeatures).toEqual(
        expect.arrayContaining(["resolution", "rtpFeedback"]),
      );
      await expect(screen.session.openStream("svc:fs")).rejects.toMatchObject({
        code: "policy_denied",
      });
      // The relay sees the signed ticket but lacks the private wake key.
      await expect(screen.pair(pipeToken())).rejects.toThrow();
    } finally {
      screen.close();
      configureScreen(false);
    }
  });

  it("binds a managed ticket and renewals to its member and relay service set", async () => {
    const relay = new TestRelay();
    await new Promise<void>((resolve) => {
      relay.server.once("listening", resolve);
    });
    const sub = "org_1:user_1";
    const grant = {
      pipeId: pipeToken(),
      port: 18,
      sub,
      exp: Math.floor(Date.now() / 1000) + 300,
      relayUrl: relay.url,
    };
    const fsTicket = ticket({
      scope: ["svc:meta", "svc:fs"],
      link: "relay:" + sub + ":18",
    });
    try {
      await expect(connectNode(fsTicket)).rejects.toMatchObject({
        code: "ticket_invalid",
      });
      node.control({
        type: "devPipeWake",
        payload: { ...grant, hostSig: pipeToken(), mode: "tunnel" },
      });
      const session = await openRelayTunnel({
        grant: { ...grant, clientSig: pipeToken() },
        ticket: fsTicket,
        expectedNodeId: NODE_ID,
        client,
        signal: AbortSignal.timeout(10000),
      });
      try {
        await expect(
          session.reauth(
            ticket({ link: "relay:" + sub + ":17", scope: ["svc:exec"] }),
          ),
        ).rejects.toMatchObject({ code: "ticket_invalid" });
        await expect(
          session.reauth(
            ticket({
              sub: "org_1:user_2",
              link: "relay:org_1:user_2:18",
              scope: ["svc:fs"],
            }),
          ),
        ).rejects.toMatchObject({ code: "ticket_invalid" });
        const meta = await nodeTunnelFetch(session, "svc:meta", {
          method: "GET",
          path: "/v1/meta",
          ticket: fsTicket,
        });
        expect(await meta.json()).toMatchObject({ nodeId: NODE_ID });
      } finally {
        session.close();
      }
    } finally {
      relay.close();
    }
  });

  it("drains an active stream before closing for upgrade", async () => {
    const session = await connectNode();
    const pending = await session.openStream("svc:meta");
    node.control({ type: "goaway", reason: "upgrade" });
    await expect
      .poll(async () => {
        try {
          const probe = await session.openStream("svc:meta");
          probe.reset("cancelled", "probe");
          return "open";
        } catch (error) {
          return error instanceof NodeTunnelError ? error.code : "other";
        }
      })
      .toBe("going_away");
    const writer = pending.writable.getWriter();
    await writer.write(
      encoder.encode(
        `GET /v1/meta HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer ${ticket()}\r\n\r\n`,
      ),
    );
    await writer.close();
    expect(await readAll(pending.readable)).toContain(NODE_ID);
    await session.closed;
  });

  it("reports going_away when the node closes during a new open", async () => {
    const session = await connectNode();
    node.control({ type: "goaway", reason: "upgrade" });
    await session.openStream("svc:meta").then(
      (stream) => {
        stream.reset("cancelled", "probe");
      },
      () => {
        return undefined;
      },
    );
    await session.closed;
    await expect(session.openStream("svc:meta")).rejects.toMatchObject({
      code: "going_away",
    });
  });
});

describe("Rust node ↔ TypeScript client (Tunnel v3 iroh + local 127.0.0.1 WS bridge)", () => {
  function bridgeToken(params: {
    readonly localEndpointId: string;
    readonly targetEndpointId: string;
    readonly directAddrs: readonly string[];
  }): string {
    const now = Math.floor(Date.now() / 1000);
    const b64 = (value: unknown) => {
      return Buffer.from(JSON.stringify(value)).toString("base64url");
    };
    const input = `${b64({ alg: "EdDSA", typ: "okou-bridge-token", kid: "test" })}.${b64(
      {
        iss: "okou-api",
        aud: params.localEndpointId,
        target: params.targetEndpointId,
        sub: "org_1:user_1",
        iat: now,
        exp: now + 30,
        jti: randomUUID(),
        relayUrls: [],
        directAddrs: params.directAddrs,
      },
    )}`;
    return `${input}.${sign(null, Buffer.from(input), privateKey).toString("base64url")}`;
  }

  function wsWithOrigin(origin: string): WebSocketConstructor {
    return class OriginWebSocket implements WebSocketLike {
      private readonly inner: WebSocket;
      binaryType = "arraybuffer";
      constructor(url: string) {
        this.inner = new WebSocket(url, { headers: { Origin: origin } });
        this.inner.binaryType = "arraybuffer";
      }
      get readyState() {
        return this.inner.readyState;
      }
      send(data: string | Uint8Array<ArrayBuffer>) {
        this.inner.send(data);
      }
      close(code?: number, reason?: string) {
        this.inner.close(code, reason);
      }
      addEventListener(
        type: "open" | "close" | "error" | "message",
        listener: (event: { data?: unknown; reason?: string }) => void,
      ) {
        if (type === "message") {
          this.inner.on("message", (raw: RawData, isBinary: boolean) => {
            if (isBinary) {
              const buf = Buffer.isBuffer(raw)
                ? raw
                : Array.isArray(raw)
                  ? Buffer.concat(raw)
                  : Buffer.from(raw);
              listener({
                data: buf.buffer.slice(
                  buf.byteOffset,
                  buf.byteOffset + buf.byteLength,
                ),
              });
            } else {
              listener({
                data: Buffer.isBuffer(raw) ? raw.toString("utf8") : String(raw),
              });
            }
          });
        } else if (type === "close") {
          this.inner.on("close", (_code, reason) => {
            listener({ reason: reason.toString("utf8") });
          });
        } else if (type === "error") {
          this.inner.on("error", () => {
            listener({});
          });
        } else {
          this.inner.on("open", () => {
            listener({});
          });
        }
      }
    };
  }

  it("connects via Rust local 127.0.0.1 WS bridge (Ed25519 proof + 9B mux) to native iroh QUIC and runs meta, exec, 1MiB fs read, and security negatives", async () => {
    const dir = mkdtempSync(join(tmpdir(), "okou-v3-interop-"));
    const keys = join(dir, "keys.json");
    writeFileSync(keys, readFileSync(ticketFixture));
    const bigFile = join(dir, "payload-1m.bin");
    const bigData = randomBytes(1024 * 1024);
    writeFileSync(bigFile, bigData);

    const child = spawn(
      binary,
      [
        "iroh",
        "serve",
        "--node-id",
        NODE_ID,
        "--ticket-keys",
        keys,
        "--home",
        dir,
        "--bind-addr",
        "127.0.0.1:0",
      ],
      { stdio: ["pipe", "pipe", "pipe"], env: { ...process.env, HOME: dir } },
    );
    child.stderr.resume();

    try {
      const lines = createInterface({ input: child.stdout });
      const ready = await new Promise<{
        nodeId: string;
        endpointId: string;
        directAddrs: string[];
        localBridge: {
          wtPort: number;
          wsPort: number;
          wtCertSha256: string;
          wtCertExp: number;
          bridgeSig: string;
        };
      }>((resolve, reject) => {
        const timer = setTimeout(() => {
          reject(new Error("Timed out waiting for okou-node iroh serve ready"));
        }, 15_000);
        lines.on("line", (line) => {
          try {
            const parsed = JSON.parse(line) as { type?: string };
            if (parsed.type === "ready") {
              clearTimeout(timer);
              resolve(
                parsed as unknown as {
                  nodeId: string;
                  endpointId: string;
                  directAddrs: string[];
                  localBridge: {
                    wtPort: number;
                    wsPort: number;
                    wtCertSha256: string;
                    wtCertExp: number;
                    bridgeSig: string;
                  };
                },
              );
            }
          } catch {
            // ignore non-JSON stdout lines
          }
        });
        child.once("exit", (code) => {
          clearTimeout(timer);
          reject(new Error(`okou-node iroh serve exited early (${code})`));
        });
      });

      // 1. Cross-language Ed25519 bridge descriptor signature verification (Rust -> WebCrypto)
      expect(
        await verifyBridgeDescriptor({
          localEndpointId: ready.endpointId,
          ...ready.localBridge,
        }),
      ).toBe(true);

      const singleUseBridgeToken = bridgeToken({
        localEndpointId: ready.endpointId,
        targetEndpointId: ready.endpointId,
        directAddrs: ready.directAddrs,
      });
      const v3Ticket = ticket({ eid: ready.endpointId });

      // 2. Positive E2E browser connect via TS connectNodeTunnelV3 -> Rust WS bridge -> iroh QUIC
      const result = await connectNodeTunnelV3({
        connect: {
          ticket: v3Ticket,
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          target: {
            nodeId: NODE_ID,
            endpointId: ready.endpointId,
            relayUrls: [],
            directAddrs: ready.directAddrs,
          },
          localBridges: [
            {
              hostId: NODE_ID,
              hostName: "Local V3 Interop",
              localEndpointId: ready.endpointId,
              ...ready.localBridge,
              bridgeToken: singleUseBridgeToken,
            },
          ],
        },
        client: { kind: "web", version: "interop-v3" },
        signal: AbortSignal.timeout(15_000),
        preferWebTransport: false,
        origin: "https://app.okou.ai",
        storage: null,
        WebSocketImpl: wsWithOrigin("https://app.okou.ai"),
      });

      try {
        expect(result.transport).toBe("local-bridge-ws");
        expect(result.bridgeInfo?.path).toBe("direct");
        expect(result.session.welcome.nodeId).toBe(NODE_ID);
        expect(result.session.welcome.endpointId).toBe(ready.endpointId);

        // 3. GET /v1/meta
        const metaResp = await nodeTunnelFetch(result.session, "svc:meta", {
          method: "GET",
          path: "/v1/meta",
          ticket: v3Ticket,
        });
        expect(metaResp.status).toBe(200);
        expect(await metaResp.json()).toMatchObject({ nodeId: NODE_ID });

        // 4. 1 MiB file transfer across 9-byte binary mux (exercises WINDOW flow control)
        const fsResp = await nodeTunnelFetch(result.session, "svc:fs", {
          method: "GET",
          path: `/v1/fs/read?path=${encodeURIComponent(bigFile)}`,
          ticket: v3Ticket,
        });
        expect(fsResp.status).toBe(200);
        const downloaded = Buffer.from(
          await new Response(fsResp.body).arrayBuffer(),
        );
        expect(downloaded.equals(bigData)).toBe(true);

        // 5. Security invariant: browser sessions cannot open svc:exec
        await expect(
          openNodeExec(result.session, {
            argv: ["sh", "-c", "printf 'should-not-run'"],
            ticket: v3Ticket,
            signal: AbortSignal.timeout(5_000),
          }),
        ).rejects.toMatchObject({ code: "policy_denied" });
      } finally {
        result.session.close("interop done");
      }

      // 6. CLI session over the same V3 bridge + iroh QUIC runs svc:exec end-to-end
      const cliResult = await connectNodeTunnelV3({
        connect: {
          ticket: v3Ticket,
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          target: {
            nodeId: NODE_ID,
            endpointId: ready.endpointId,
            relayUrls: [],
            directAddrs: ready.directAddrs,
          },
          localBridges: [
            {
              hostId: NODE_ID,
              hostName: "Local V3 Interop",
              localEndpointId: ready.endpointId,
              ...ready.localBridge,
              bridgeToken: bridgeToken({
                localEndpointId: ready.endpointId,
                targetEndpointId: ready.endpointId,
                directAddrs: ready.directAddrs,
              }),
            },
          ],
        },
        client: { kind: "cli", version: "interop-v3" },
        signal: AbortSignal.timeout(15_000),
        preferWebTransport: false,
        origin: "https://app.okou.ai",
        storage: null,
        WebSocketImpl: wsWithOrigin("https://app.okou.ai"),
      });
      try {
        const execHandle = await openNodeExec(cliResult.session, {
          argv: ["sh", "-c", "printf 'v3-interop-ok'"],
          ticket: v3Ticket,
          signal: AbortSignal.timeout(10_000),
        });
        const stdout = await readAll(execHandle.stdout);
        const exit = await execHandle.exit;
        expect(exit.code).toBe(0);
        expect(stdout).toBe("v3-interop-ok");
      } finally {
        cliResult.session.close("cli interop done");
      }

      // 7. Security negative: replayed single-use bridgeToken must be rejected
      await expect(
        connectNodeTunnelV3({
          connect: {
            ticket: v3Ticket,
            ticketExp: Math.floor(Date.now() / 1000) + 300,
            target: {
              nodeId: NODE_ID,
              endpointId: ready.endpointId,
              relayUrls: [],
              directAddrs: ready.directAddrs,
            },
            localBridges: [
              {
                hostId: NODE_ID,
                hostName: "Local V3 Interop",
                localEndpointId: ready.endpointId,
                ...ready.localBridge,
                bridgeToken: singleUseBridgeToken,
              },
            ],
          },
          client: { kind: "web", version: "interop-v3" },
          signal: AbortSignal.timeout(5000),
          preferWebTransport: false,
          origin: "https://app.okou.ai",
          storage: null,
          WebSocketImpl: wsWithOrigin("https://app.okou.ai"),
        }),
      ).rejects.toBeInstanceOf(NodeTunnelError);

      // 8. Security negative: evil Origin (*.okou.app) must be rejected at WS upgrade
      await expect(
        connectNodeTunnelV3({
          connect: {
            ticket: v3Ticket,
            ticketExp: Math.floor(Date.now() / 1000) + 300,
            target: {
              nodeId: NODE_ID,
              endpointId: ready.endpointId,
              relayUrls: [],
              directAddrs: ready.directAddrs,
            },
            localBridges: [
              {
                hostId: NODE_ID,
                hostName: "Local V3 Interop",
                localEndpointId: ready.endpointId,
                ...ready.localBridge,
                bridgeToken: bridgeToken({
                  localEndpointId: ready.endpointId,
                  targetEndpointId: ready.endpointId,
                  directAddrs: ready.directAddrs,
                }),
              },
            ],
          },
          client: { kind: "web", version: "interop-v3" },
          signal: AbortSignal.timeout(5000),
          preferWebTransport: false,
          origin: "https://evil.okou.app",
          storage: null,
          WebSocketImpl: wsWithOrigin("https://evil.okou.app"),
        }),
      ).rejects.toBeInstanceOf(NodeTunnelError);
    } finally {
      child.stdin.end();
      child.kill("SIGTERM");
      await new Promise((resolve) => {
        child.once("exit", resolve);
      });
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
