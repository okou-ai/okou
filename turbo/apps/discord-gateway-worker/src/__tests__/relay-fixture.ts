import { randomUUID } from "node:crypto";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  convertV4MiniflareOptions,
  Miniflare,
  Response,
  WebSocket,
  WebSocketPair,
  type Request,
} from "miniflare";
import { afterAll, beforeEach, expect, type TestContext } from "vitest";
import {
  boolean,
  number,
  object,
  string,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

export const APPLICATION_ID = "100000000000000001";
// Older applications have a bot user ID distinct from the application ID.
export const BOT_USER_ID = "100000000000000008";
export const GUILD_ID = "100000000000000002";
export const CHANNEL_ID = "100000000000000003";
export const MESSAGE_ID = "100000000000000004";
export const CONTROL_SECRET = "test-gateway-control-secret-32-characters";
export const GATEWAY_SECRET = "test-api-hmac-secret-32-characters";
export const BOT_TOKEN = "test-discord-bot-token";

const TEST_RELAY_HEADER = "x-test-relay-id";

const packetSchema = object({ op: number(), d: zUnknown() });
type Packet = zInfer<typeof packetSchema>;

const healthObservationSchema = object({
  running: boolean(),
  pending: number(),
  connection: object({ stage: string() }),
});

function defaultBindings(bindings: Record<string, string> = {}) {
  return {
    DISCORD_GATEWAY_ENVIRONMENT: "test",
    DISCORD_GATEWAY_ENABLED: "true",
    DISCORD_GATEWAY_SHARD_ID: "0",
    DISCORD_GATEWAY_SHARD_COUNT: "1",
    DISCORD_APPLICATION_ID: APPLICATION_ID,
    DISCORD_BOT_TOKEN: BOT_TOKEN,
    DISCORD_GATEWAY_SECRET: GATEWAY_SECRET,
    DISCORD_GATEWAY_CONTROL_SECRET: CONTROL_SECRET,
    DISCORD_API_ORIGIN: "https://api.example.test",
    ...bindings,
  };
}

function workerPath(): string {
  return fileURLToPath(new URL("../../dist/index.js", import.meta.url).href);
}

// Isolate each test in its own Durable Object on a shared Miniflare runtime
// without modifying the production Worker or DiscordGateway class.
function isolatedWorkerSource() {
  const dist = fileURLToPath(new URL("../../dist/", import.meta.url).href);
  const path = join(dist, "index.js");
  return {
    modules: [
      {
        type: "ESModule" as const,
        path: join(dist, "relay-isolation.mjs"),
        contents: `
          import worker, { DiscordGateway } from "./index.js";
          export { DiscordGateway };
          const HEADER = ${JSON.stringify(TEST_RELAY_HEADER)};
          export default {
            fetch(request, env, ctx) {
              const relayId = request.headers.get(HEADER);
              if (!relayId) return worker.fetch(request, env, ctx);
              const headers = new Headers(request.headers);
              headers.delete(HEADER);
              const cleanRequest = new Request(request, { headers });
              const namespace = env.DISCORD_GATEWAY;
              const isolatedNamespace = {
                idFromName(name) {
                  return namespace.idFromName(\`\${relayId}:\${name}\`);
                },
                get(id) {
                  return namespace.get(id);
                },
              };
              const isolatedEnv = new Proxy(env, {
                get(target, prop) {
                  if (prop === "DISCORD_GATEWAY") return isolatedNamespace;
                  return Reflect.get(target, prop, target);
                },
              });
              return worker.fetch(cleanRequest, isolatedEnv, ctx);
            },
          };
        `,
      },
      { type: "ESModule" as const, path },
    ],
  };
}

class Events<T> {
  private readonly buffered: T[] = [];
  private readonly waiting: Array<{
    resolve: (event: T) => void;
    reject: (error: Error) => void;
  }> = [];
  private closed: Error | null = null;

  push(event: T): void {
    const waiter = this.waiting.shift();
    if (waiter) waiter.resolve(event);
    else this.buffered.push(event);
  }

  close(error: Error): void {
    this.closed = error;
    for (const waiter of this.waiting.splice(0)) waiter.reject(error);
  }

  async next(): Promise<T> {
    const event = this.buffered.shift();
    if (event !== undefined) return event;
    if (this.closed) throw this.closed;
    return new Promise((resolve, reject) => {
      this.waiting.push({ resolve, reject });
    });
  }
}

export class GatewayConnection {
  readonly client: WebSocket;
  readonly socket: WebSocket;
  readonly closed = Promise.withResolvers<{ code: number; reason: string }>();
  readonly packets: Packet[] = [];
  autoAcknowledge = true;
  private readonly incoming = new Events<Packet>();

  constructor() {
    const pair = new WebSocketPair();
    this.client = pair[0];
    this.socket = pair[1];
    this.socket.accept();
    this.socket.addEventListener("message", (event) => {
      const packet = packetSchema.parse(JSON.parse(String(event.data)));
      this.packets.push(packet);
      this.incoming.push(packet);
      // A queued heartbeat can reach this listener after either end closes.
      if (
        packet.op === 1 &&
        this.autoAcknowledge &&
        this.socket.readyState === WebSocket.READY_STATE_OPEN
      )
        this.send({ op: 11, d: null });
    });
    this.socket.addEventListener("close", (event) => {
      this.closed.resolve({ code: event.code, reason: event.reason });
      this.incoming.close(
        new Error(`Gateway socket closed (${event.code}: ${event.reason})`),
      );
    });
  }

  send(packet: object): void {
    this.socket.send(JSON.stringify(packet));
  }

  hello(interval = 10_000): void {
    this.send({ op: 10, d: { heartbeat_interval: interval } });
  }

  ready(sessionId = "discord-session", sequence = 1): void {
    this.send({
      op: 0,
      t: "READY",
      s: sequence,
      d: {
        session_id: sessionId,
        resume_gateway_url: "wss://gateway.discord.gg",
        application: { id: APPLICATION_ID },
        user: { id: BOT_USER_ID },
      },
    });
  }

  message(sequence = 2, id = MESSAGE_ID): void {
    this.send({
      op: 0,
      t: "MESSAGE_CREATE",
      s: sequence,
      d: {
        id,
        channel_id: CHANNEL_ID,
        guild_id: GUILD_ID,
        author: { id: "100000000000000005", username: "member", bot: false },
        content: `<@${BOT_USER_ID}> Hello`,
        mentions: [{ id: BOT_USER_ID, username: "okou", bot: true }],
        attachments: [],
        type: 0,
      },
    });
  }

  async next(
    op: number,
    matches?: (packet: Packet) => boolean,
  ): Promise<Packet> {
    for (;;) {
      const packet = await this.incoming.next();
      if (packet.op === op && (!matches || matches(packet))) return packet;
    }
  }
}

export interface Delivery {
  url: string;
  rawBody: string;
  timestamp: string | null;
  signature: string | null;
  contentType: string | null;
  method: string;
}

export abstract class RelayFixture {
  readonly connections = new Events<GatewayConnection>();
  readonly discoveries = new Events<{ authorization: string | null }>();
  readonly applications = new Events<{ authorization: string | null }>();
  readonly deliveries = new Events<Delivery>();
  readonly forwarded: Delivery[] = [];
  readonly opened: GatewayConnection[] = [];
  readonly unhandled: string[] = [];
  reply: (delivery: Delivery) => Response | Promise<Response> = () => {
    return Response.json({ ok: true, outcome: "accepted" });
  };
  // Overrides Discord's /gateway/bot response when set.
  gatewayReply: (() => Response) | null = null;
  applicationReply: (() => Response) | null = null;
  handshakeReply: (() => Response) | null = null;
  applicationMetadata: { id: string; flags?: number; flags_new?: string } = {
    id: APPLICATION_ID,
    flags: 0,
  };
  gatewayMetadata = {
    url: "wss://gateway.discord.gg",
    shards: 1,
    session_start_limit: {
      total: 1000,
      remaining: 1000,
      reset_after: 86_400_000,
      max_concurrency: 1,
    },
  };
  protected stopping = false;
  protected touched = false;
  private readonly stopped = Promise.withResolvers<Response>();

  constructor(protected readonly context: TestContext) {}

  protected abstract getRuntime(): Miniflare;

  protected extraHeaders(): Record<string, string> {
    return {};
  }

  protected markStopping(): void {
    if (this.stopping) return;
    this.stopping = true;
    this.stopped.resolve(
      new Response("Relay session stopped", { status: 599 }),
    );
  }

  protected closeConnections(): void {
    for (const connection of this.opened) {
      if (
        connection.socket.readyState === WebSocket.READY_STATE_OPEN ||
        connection.socket.readyState === WebSocket.READY_STATE_CONNECTING
      ) {
        connection.socket.close(1000, "Test finished");
      }
    }
  }

  async handleExternalRequest(request: Request): Promise<Response> {
    if (this.stopping) {
      return new Response("Relay session stopped", { status: 599 });
    }
    if (request.url === "https://discord.com/api/v10/gateway/bot") {
      expect(request.headers.get("Authorization")).toBe(`Bot ${BOT_TOKEN}`);
      this.discoveries.push({
        authorization: request.headers.get("Authorization"),
      });
      return this.gatewayReply?.() ?? Response.json(this.gatewayMetadata);
    }
    if (request.url === "https://discord.com/api/v10/applications/@me") {
      expect(request.headers.get("Authorization")).toBe(`Bot ${BOT_TOKEN}`);
      this.applications.push({
        authorization: request.headers.get("Authorization"),
      });
      return (
        this.applicationReply?.() ?? Response.json(this.applicationMetadata)
      );
    }
    if (request.url === "https://gateway.discord.gg/?v=10&encoding=json") {
      expect(request.headers.get("Upgrade")).toBe("websocket");
      if (this.handshakeReply) return this.handshakeReply();
      const connection = new GatewayConnection();
      this.opened.push(connection);
      this.connections.push(connection);
      return new Response(null, { status: 101, webSocket: connection.client });
    }
    if (
      request.url === "https://api.example.test/api/internal/discord/gateway" ||
      request.url === "https://api.example.test/api/internal/discord/gateway/v2"
    ) {
      const delivery: Delivery = {
        url: request.url,
        rawBody: await request.text(),
        timestamp: request.headers.get("x-discord-gateway-timestamp"),
        signature: request.headers.get("x-discord-gateway-signature"),
        contentType: request.headers.get("Content-Type"),
        method: request.method,
      };
      if (this.stopping) {
        return new Response("Relay session stopped", { status: 599 });
      }
      this.forwarded.push(delivery);
      this.deliveries.push(delivery);
      return Promise.race([
        Promise.resolve().then(() => {
          return this.reply(delivery);
        }),
        this.stopped.promise,
      ]);
    }
    this.unhandled.push(`${request.method} ${request.url}`);
    return new Response("Unhandled external request", { status: 599 });
  }

  request(
    path: string,
    token: string | null = CONTROL_SECRET,
    signal?: AbortSignal,
  ) {
    this.touched = true;
    const headers: Record<string, string> = { ...this.extraHeaders() };
    if (token !== null) headers.Authorization = `Bearer ${token}`;
    return this.getRuntime().dispatchFetch(
      `https://relay.example.test${path}`,
      {
        method: ["/health", "/dead-letters"].includes(path) ? "GET" : "POST",
        headers,
        signal,
      },
    );
  }

  async health() {
    const response = await this.request("/health");
    expect(response.status).toBe(200);
    return response.json();
  }

  async waitForHealth(
    expected: object,
    options: { exact?: boolean } = {},
  ): Promise<void> {
    let phase = "waiting for health headers";
    let lastStatus: number | null = null;
    let lastHealth: zInfer<typeof healthObservationSchema> | null = null;
    let complete = false;
    this.context.onTestFailed(() => {
      if (complete) return;
      console.error("Discord relay health wait", {
        phase,
        lastStatus,
        lastHealth,
      });
    });

    // Bound health convergence by the test's own timeout instead of Vitest's
    // 1,000 ms default poll deadline.
    const polled = expect.poll(
      async ({ signal }) => {
        const requestSignal = AbortSignal.any([this.context.signal, signal]);
        requestSignal.throwIfAborted();
        phase = "waiting for health headers";
        const response = await this.request(
          "/health",
          CONTROL_SECRET,
          requestSignal,
        );
        requestSignal.throwIfAborted();
        lastStatus = response.status;
        if (response.status !== 200) {
          await response.body?.cancel();
          expect(response.status).toBe(200);
        }
        phase = "reading health body";
        const health = await response.json();
        requestSignal.throwIfAborted();
        phase = "matching health state";
        const observation = healthObservationSchema.safeParse(health);
        lastHealth = observation.success ? observation.data : null;
        return health;
      },
      { timeout: this.context.task.timeout },
    );
    if (options.exact) await polled.toEqual(expected);
    else await polled.toMatchObject(expected);
    complete = true;
  }

  async start(): Promise<GatewayConnection> {
    const response = await this.request("/start");
    await response.body?.cancel();
    expect(response.status).toBe(200);
    return this.connections.next();
  }
}

class RelaySession extends RelayFixture {
  constructor(
    context: TestContext,
    private readonly runtime: Miniflare,
    private readonly relayId: string,
  ) {
    super(context);
  }

  protected override getRuntime(): Miniflare {
    return this.runtime;
  }

  protected override extraHeaders(): Record<string, string> {
    return { [TEST_RELAY_HEADER]: this.relayId };
  }

  async teardown(): Promise<void> {
    this.markStopping();
    try {
      if (this.touched) {
        const response = await this.request(
          "/stop",
          CONTROL_SECRET,
          AbortSignal.timeout(5_000),
        );
        await response.body?.cancel();
        expect(response.status).toBe(200);
      }
    } finally {
      this.closeConnections();
    }
  }
}

export function useRelay(options: { bindings?: Record<string, string> } = {}) {
  const bindings = defaultBindings(options.bindings);
  let runtime: Miniflare | undefined;
  let activeSession: RelaySession | null = null;
  const strayRequests: string[] = [];

  beforeEach(async () => {
    if (runtime) return;
    // Miniflare owns the workerd process and real SQLite Durable Object storage.
    // Its external service boundary also supports WebSocket upgrades, unlike
    // Node HTTP interception, so HTTP and Discord frames share this handler.
    const instance = new Miniflare(
      convertV4MiniflareOptions({
        name: "discord-relay-test",
        ...isolatedWorkerSource(),
        compatibilityDate: "2026-09-01",
        cf: false,
        telemetry: { enabled: false },
        durableObjects: {
          DISCORD_GATEWAY: { className: "DiscordGateway", useSQLite: true },
        },
        bindings,
        outboundService: (request, source) => {
          if (source === runtime && activeSession) {
            return activeSession.handleExternalRequest(request);
          }
          strayRequests.push(`${request.method} ${request.url}`);
          return new Response("No active relay session", { status: 599 });
        },
      }),
    );
    try {
      await instance.ready;
      runtime = instance;
    } catch (error) {
      await instance.dispose();
      throw error;
    }
  });

  afterAll(async () => {
    const current = runtime;
    runtime = undefined;
    activeSession = null;
    if (current) await current.dispose();
    expect(strayRequests).toEqual([]);
  });

  function session(context: TestContext): RelayFixture {
    if (!runtime) {
      throw new Error("Discord relay runtime is not ready");
    }
    if (activeSession !== null) {
      throw new Error("Another Discord relay test session is already active");
    }
    const instance = runtime;
    const current = new RelaySession(context, instance, randomUUID());
    activeSession = current;
    context.onTestFinished(async () => {
      try {
        await current.teardown();
      } catch (error) {
        // An aborted /stop can still finish in workerd. Its old object could
        // otherwise open a socket through the next session's outbound service.
        runtime = undefined;
        await instance.dispose();
        throw error;
      } finally {
        if (activeSession === current) activeSession = null;
      }
      expect(current.unhandled).toEqual([]);
    });
    return current;
  }

  return { session };
}

export class RestartableRelay extends RelayFixture {
  private runtime: Miniflare;

  constructor(
    context: TestContext,
    private readonly directory: string,
    private readonly bindings: Record<string, string>,
  ) {
    super(context);
    this.runtime = this.createRuntime();
  }

  private createRuntime(): Miniflare {
    return new Miniflare(
      convertV4MiniflareOptions({
        name: "discord-relay-test",
        scriptPath: workerPath(),
        modules: true,
        compatibilityDate: "2026-09-01",
        cf: false,
        telemetry: { enabled: false },
        resourcePersistencePath: this.directory,
        durableObjects: {
          DISCORD_GATEWAY: { className: "DiscordGateway", useSQLite: true },
        },
        bindings: this.bindings,
        outboundService: (request) => {
          return this.handleExternalRequest(request);
        },
      }),
    );
  }

  protected override getRuntime(): Miniflare {
    return this.runtime;
  }

  async ready(): Promise<void> {
    await this.runtime.ready;
  }

  async durableObjectHealth(name: string) {
    const namespace =
      await this.runtime.getDurableObjectNamespace("DISCORD_GATEWAY");
    const response = await namespace
      .get(namespace.idFromName(name))
      .fetch("https://relay.example.test/health", {
        headers: { Authorization: `Bearer ${CONTROL_SECRET}` },
      });
    expect(response.status).toBe(200);
    return response.json();
  }

  async restart(
    bindings: Record<string, string | undefined> = {},
  ): Promise<void> {
    // Dispose before closing peer sockets so process replacement matches
    // abrupt isolate eviction without triggering a close handler beforehand.
    await this.runtime.dispose();
    this.closeConnections();
    for (const [key, value] of Object.entries(bindings)) {
      if (value === undefined) delete this.bindings[key];
      else this.bindings[key] = value;
    }
    this.runtime = this.createRuntime();
    await this.runtime.ready;
  }

  async dispose(): Promise<void> {
    this.markStopping();
    try {
      await this.runtime.dispose();
    } finally {
      this.closeConnections();
      await rm(this.directory, { recursive: true, force: true });
    }
  }
}

export async function createRestartableRelay(
  context: TestContext,
  bindings: Record<string, string> = {},
): Promise<RestartableRelay> {
  const directory = await mkdtemp(join(tmpdir(), "discord-gateway-test-"));
  const relay = new RestartableRelay(
    context,
    directory,
    defaultBindings(bindings),
  );
  try {
    await relay.ready();
  } catch (error) {
    await relay.dispose();
    throw error;
  }
  context.onTestFinished(async () => {
    await relay.dispose();
    expect(relay.unhandled).toEqual([]);
  });
  return relay;
}
