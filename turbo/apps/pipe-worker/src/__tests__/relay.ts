import { createHmac, randomBytes } from "node:crypto";
import { ReadableStream } from "node:stream/web";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { afterAll, beforeAll, expect, type TestContext } from "vitest";

type Role = "client" | "host";

interface CloseableSocket {
  readonly readyState: number;
  close(code?: number, reason?: string): void;
}

const SIGNING_SECRET_PATTERN = /^[0-9a-f]{64}$/i;

export function pipeId() {
  return Buffer.from(randomBytes(32)).toString("base64url");
}

// Model the external grant issuer at the v4 tunnel protocol boundary.
export function grant(
  ttlSeconds = 3600,
  id = pipeId(),
  managed = false,
  secret = Buffer.from(randomBytes(32)).toString("hex"),
) {
  const key = Buffer.from(secret, "hex");
  const subject = "org_example:user_alice";
  const expires = Math.floor(Date.now() / 1000) + ttlSeconds;
  function url(
    role: Role,
    overrides: { subject?: string; expires?: number; id?: string } = {},
  ) {
    const targetId = overrides.id ?? id;
    const sub = overrides.subject ?? subject;
    const exp = String(overrides.expires ?? expires);
    const port = managed ? "17" : "1";
    const sig = createHmac("sha256", key)
      .update(
        `${managed ? "v5" : "v4"}:tunnel:${targetId}:${sub}:${role}:${port}:${exp}`,
      )
      .digest("base64url");
    const target = new URL(`https://pipe.example/v1/pipes/${targetId}`);
    target.search = new URLSearchParams({
      mode: "tunnel",
      role,
      sub,
      port,
      exp,
      sig,
    }).toString();
    return target;
  }
  return { id, expires, secret: key.toString("hex"), url };
}

function observe(socket: WebSocket) {
  socket.binaryType = "arraybuffer";
  const messages = new ReadableStream<unknown>({
    start(controller) {
      socket.addEventListener("message", (event: MessageEvent) => {
        controller.enqueue(event.data);
      });
      function closeStream() {
        controller.close();
      }
      socket.addEventListener("close", closeStream);
      socket.addEventListener("error", () => {
        // An abnormal WebSocket close can fire error followed by close.
        socket.removeEventListener("close", closeStream);
        controller.error(new Error("Pipe WebSocket failed"));
      });
    },
  }).getReader();
  const closed = new Promise<{ code: number; reason: string }>((resolve) => {
    socket.addEventListener("close", ({ code, reason }) => {
      resolve({ code, reason });
    });
  });
  async function next() {
    const frame = await messages.read();
    if (frame.done) throw new Error("Pipe closed before the expected message");
    return frame.value;
  }
  async function control(): Promise<unknown> {
    const data = await next();
    if (typeof data !== "string")
      throw new Error("Expected a text control frame");
    return JSON.parse(data);
  }
  return { socket, next, control, closed };
}

// Miniflare runs workerd in a separate process. In this case only, move
// its wall clock to a specified instant when the platform receives an alarm
// for that instant. workerd still owns delivery, cancellation and storage.
function workerSource(advanceTo?: number, mockContainer = false) {
  const dist = fileURLToPath(new URL("../../dist/", import.meta.url).href);
  const path = join(dist, "index.js");
  if (advanceTo === undefined && !mockContainer) {
    return { scriptPath: path, modules: true };
  }
  const clockOverride =
    advanceTo === undefined
      ? `export { PipeRendezvous } from "./index.js";`
      : `
          import { PipeRendezvous as Relay } from "./index.js";
          const realNow = Date.now.bind(Date);
          export class PipeRendezvous extends Relay {
            constructor(state, env) {
              super(state, env);
              const storage = state.storage;
              const schedule = storage.setAlarm.bind(storage);
              storage.setAlarm = (time, options) => {
                if (Number(time) !== ${advanceTo}) return schedule(time, options);
                const now = realNow();
                Date.now = () => Number(time);
                return schedule(now, options);
              };
            }
            async alarm() {
              try {
                return await super.alarm();
              } finally {
                Date.now = realNow;
              }
            }
          }
      `;
  const containerOverride = mockContainer
    ? `
          import { DurableObject } from "cloudflare:workers";
          export class IrohRelayContainer extends DurableObject {
            constructor(state, env) {
              super(state, env);
              this.activeSockets = new Set();
              this.destroyCalls = 0;
              this.unexpectedControlCalls = 0;
              this.lastHeaders = {};
            }
            async destroy() {
              this.destroyCalls += 1;
              for (const ws of this.activeSockets) {
                try { ws.close(1012, "destroyed"); } catch {}
              }
              this.activeSockets.clear();
            }
            async fetch(request) {
              const url = new URL(request.url);
              if (url.pathname === "/internal/mock-state") {
                return Response.json({
                  destroyCalls: this.destroyCalls,
                  unexpectedControlCalls: this.unexpectedControlCalls,
                  activeSockets: this.activeSockets.size,
                  lastHeaders: this.lastHeaders,
                });
              }
              if (request.headers.get("Upgrade")?.toLowerCase() === "websocket") {
                this.lastHeaders = Object.fromEntries(request.headers.entries());
                const pair = new WebSocketPair();
                const [client, server] = Object.values(pair);
                server.accept();
                this.activeSockets.add(server);
                server.addEventListener("message", (event) => {
                  server.send(event.data);
                });
                server.addEventListener("close", () => {
                  this.activeSockets.delete(server);
                });
                const protocol = request.headers.get("Sec-WebSocket-Protocol")?.split(",")[0]?.trim();
                const headers = new Headers();
                if (protocol) headers.set("Sec-WebSocket-Protocol", protocol);
                return new Response(null, { status: 101, webSocket: client, headers });
              }
              this.unexpectedControlCalls += 1;
              return new Response("Not found", { status: 404 });
            }
          }
      `
    : `export { IrohRelayContainer } from "./index.js";`;
  return {
    modules: [
      {
        type: "ESModule" as const,
        path: join(dist, "test-harness.mjs"),
        contents: `
          export { default, ContainerProxy, IrohRelay, NodeRendezvous } from "./index.js";
          ${clockOverride}
          ${containerOverride}
        `,
      },
      { type: "ESModule" as const, path },
    ],
  };
}

interface IrohRelayTestOptions {
  enabled?: boolean;
  canonicalUrls?: string;
  staticEids?: string;
  rateLimitBps?: number;
  rateLimitBurst?: number;
  maxConnPerIp?: number;
  mockContainer?: boolean;
}

function buildRelayBindings(
  workerSecret: string | null,
  irohRelay: IrohRelayTestOptions | undefined,
): Record<string, string> {
  const bindings: Record<string, string> = {};
  if (workerSecret !== null) {
    bindings.PIPE_SIGNING_SECRET = workerSecret;
  }
  if (!irohRelay) {
    return bindings;
  }
  if (irohRelay.enabled) {
    bindings.IROH_RELAY_ENABLED = "true";
  }
  if (irohRelay.canonicalUrls) {
    bindings.IROH_RELAY_CANONICAL_URLS = irohRelay.canonicalUrls;
  }
  if (irohRelay.staticEids) {
    bindings.IROH_RELAY_STATIC_EIDS = irohRelay.staticEids;
  }
  if (irohRelay.rateLimitBps !== undefined) {
    bindings.IROH_RELAY_RATE_LIMIT_BPS = String(irohRelay.rateLimitBps);
  }
  if (irohRelay.rateLimitBurst !== undefined) {
    bindings.IROH_RELAY_RATE_LIMIT_BURST = String(irohRelay.rateLimitBurst);
  }
  if (irohRelay.maxConnPerIp !== undefined) {
    bindings.IROH_RELAY_MAX_CONN_PER_IP = String(irohRelay.maxConnPerIp);
  }
  return bindings;
}

function buildRelayDurableObjects(
  irohRelay: IrohRelayTestOptions | undefined,
): Record<string, { className: string; useSQLite: boolean }> {
  const durableObjects: Record<
    string,
    { className: string; useSQLite: boolean }
  > = {
    NODE_RENDEZVOUS: { className: "NodeRendezvous", useSQLite: true },
    PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
  };
  if (irohRelay?.enabled) {
    durableObjects.IROH_RELAY = { className: "IrohRelay", useSQLite: true };
    if (irohRelay.mockContainer !== false) {
      durableObjects.IROH_RELAY_CONTAINER = {
        className: "IrohRelayContainer",
        useSQLite: true,
      };
    }
  }
  return durableObjects;
}

export function useRelay(
  options: {
    advanceTo?: number;
    secret?: string | null;
    irohRelay?: IrohRelayTestOptions;
  } = {},
) {
  const defaultSecret = Buffer.from(randomBytes(32)).toString("hex");
  const workerSecret =
    options.secret === undefined ? defaultSecret : options.secret;
  const signingSecret =
    typeof workerSecret === "string" &&
    SIGNING_SECRET_PATTERN.test(workerSecret)
      ? workerSecret
      : defaultSecret;
  const logListeners = new Set<(message: string) => void>();
  let runtime: Miniflare | undefined;
  let origin: URL | undefined;
  let teardown: (() => Promise<void>) | undefined;

  beforeAll(async () => {
    const bindings = buildRelayBindings(workerSecret, options.irohRelay);
    const durableObjects = buildRelayDurableObjects(options.irohRelay);
    const instance = new Miniflare(
      convertV4MiniflareOptions({
        name: "pipe-relay-test",
        host: "127.0.0.1",
        ...workerSource(
          options.advanceTo,
          Boolean(
            options.irohRelay?.enabled &&
            options.irohRelay.mockContainer !== false,
          ),
        ),
        compatibilityDate: "2026-09-03",
        telemetry: { enabled: false },
        cacheAPI: false,
        cf: false,
        bindings,
        durableObjects,
        handleStructuredLogs(log) {
          for (const listener of logListeners) {
            listener(log.message);
          }
        },
      }),
    );
    let disposal: Promise<void> | undefined;
    const dispose = () => {
      if (runtime === instance) {
        runtime = undefined;
        origin = undefined;
        teardown = undefined;
      }
      disposal ??= instance.dispose();
      return disposal;
    };
    // Register teardown before awaiting ready so afterAll still disposes
    // workerd if Vitest aborts beforeAll on HookTimeoutError.
    runtime = instance;
    teardown = dispose;
    try {
      const readyOrigin = await instance.ready;
      if (runtime === instance) {
        origin = readyOrigin;
      }
    } catch (error) {
      if (runtime === instance) {
        try {
          await dispose();
        } catch (disposeError) {
          throw new AggregateError(
            [error, disposeError],
            "Pipe relay startup failed and cleanup threw",
          );
        }
        throw error;
      }
    }
  });

  afterAll(async () => {
    await teardown?.();
  });

  function relayGrant(ttlSeconds = 3600, id = pipeId(), managed = false) {
    return grant(ttlSeconds, id, managed, signingSecret);
  }

  function session(
    context: TestContext,
    sessionOptions: {
      ticket?: ReturnType<typeof grant>;
      managed?: boolean;
      onLog?: (message: string) => void;
    } = {},
  ) {
    if (!runtime || !origin) {
      throw new Error("Pipe relay runtime is not ready");
    }
    const activeRuntime = runtime;
    const activeOrigin = origin;
    const ticket =
      sessionOptions.ticket ??
      relayGrant(3600, pipeId(), sessionOptions.managed ?? false);
    if (sessionOptions.onLog) logListeners.add(sessionOptions.onLog);
    const sockets = new Set<CloseableSocket>();
    context.onTestFinished(() => {
      if (sessionOptions.onLog) logListeners.delete(sessionOptions.onLog);
      for (const socket of sockets) {
        if (
          socket.readyState === WebSocket.OPEN ||
          socket.readyState === WebSocket.CONNECTING
        ) {
          socket.close();
        }
      }
    });
    async function connect(url: URL) {
      const endpoint = new URL(activeOrigin.href);
      endpoint.pathname = url.pathname;
      endpoint.search = url.search;
      const socket = new WebSocket(endpoint.href);
      sockets.add(socket);
      const peer = observe(socket);
      await new Promise<void>((resolve, reject) => {
        socket.addEventListener(
          "open",
          () => {
            resolve();
          },
          { once: true },
        );
        socket.addEventListener(
          "error",
          () => {
            reject(new Error("Pipe upgrade failed"));
          },
          { once: true },
        );
      });
      return peer;
    }
    async function pair(id = ticket.id) {
      const [client, host] = await Promise.all([
        connect(ticket.url("client", { id })),
        connect(ticket.url("host", { id })),
      ]);
      expect(await client.control()).toEqual({ type: "paired" });
      expect(await host.control()).toEqual({ type: "paired" });
      return { client, host };
    }
    async function request(url: URL, upgrade = true) {
      const response = await activeRuntime.dispatchFetch(url.href, {
        headers: upgrade ? { Upgrade: "websocket" } : {},
      });
      return { status: response.status, body: await response.text() };
    }
    async function revoke(id = ticket.id, key = ticket.secret) {
      const exp = Math.floor(Date.now() / 1000) + 60;
      const signature = createHmac("sha256", Buffer.from(key, "hex"))
        .update(`v5:revoke:${id}:${exp}`)
        .digest("base64url");
      const response = await activeRuntime.dispatchFetch(
        `https://pipe.example/v1/pipes/${id}?exp=${exp}`,
        {
          method: "DELETE",
          headers: { "X-Pipe-Revocation": signature },
        },
      );
      return response.status;
    }
    async function upgradeHeaders(role: Role) {
      const response = await activeRuntime.dispatchFetch(
        ticket.url(role).href,
        {
          headers: { Upgrade: "websocket" },
          cf: { country: "JP", colo: "NRT" },
        },
      );
      expect(response.status).toBe(101);
      if (response.webSocket) {
        response.webSocket.accept();
        sockets.add(response.webSocket);
      }
      return response.headers;
    }
    return {
      ticket,
      origin: activeOrigin,
      signingSecret,
      request,
      connect,
      pair,
      revoke,
      upgradeHeaders,
      runtime: activeRuntime,
    };
  }

  return { grant: relayGrant, session };
}
