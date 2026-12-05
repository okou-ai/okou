import "./initialize-fetch.node.ts";
import type { Socket } from "node:net";
import type { TLSSocket } from "node:tls";
import { Agent, buildConnector } from "undici";
import { safeSync } from "./signals/utils";

// Stay below Caddy's 5-minute default idle_timeout while covering burst gaps.
const IDLE_MS = 240_000;
const MAX_WARM_CONNECTIONS = 4;
const DEFAULT_WARM_SOCKET_LIFETIME_MS = 5000;
type FetchDispatcher = NonNullable<RequestInit["dispatcher"]>;
type WarmSocket = Socket | TLSSocket;

interface WarmOriginWaiter {
  readonly opts: buildConnector.Options;
  readonly callback: buildConnector.Callback;
}

interface ConnectingWarmOrigin {
  readonly state: "connecting";
  waiter?: WarmOriginWaiter;
}

interface ReadyWarmOrigin {
  readonly state: "ready";
  readonly socket: WarmSocket;
  readonly detach: () => void;
}

type WarmOriginEntry = ConnectingWarmOrigin | ReadyWarmOrigin;

interface WarmOriginStore {
  readonly warmOrigins: Map<string, WarmOriginEntry>;
  readonly inFlightWarmSockets: Set<WarmSocket>;
  readonly baseConnect: buildConnector.connector;
  readonly warmSocketLifetimeMs: number;
  destroyed: boolean;
}

export interface RunnerDispatchPoolOptions {
  readonly warmSocketLifetimeMs?: number;
}

function isSocket(value: unknown): value is WarmSocket {
  return (
    typeof value === "object" &&
    value !== null &&
    "destroy" in value &&
    typeof value.destroy === "function"
  );
}

function isReusableWarmSocket(socket: WarmSocket): boolean {
  return (
    !socket.destroyed &&
    !socket.errored &&
    socket.writable &&
    socket.readable &&
    socket.readableLength === 0
  );
}

function destroySocket(socket: WarmSocket, error?: Error): void {
  if (!socket.destroyed) {
    socket.destroy(error);
  }
}

function parseWarmHttpsOrigin(origin: string): URL | undefined {
  const parsed = URL.parse(origin);
  return parsed?.protocol === "https:" &&
    parsed.hostname &&
    !parsed.username &&
    !parsed.password
    ? parsed
    : undefined;
}

function unbracketHostname(hostname: string): string {
  return hostname.startsWith("[") && hostname.endsWith("]")
    ? hostname.slice(1, -1)
    : hostname;
}

function warmOriginKey(opts: buildConnector.Options): string | undefined {
  if (
    opts.protocol !== "https:" ||
    opts.localAddress ||
    opts.socketPath ||
    opts.httpSocket
  ) {
    return undefined;
  }
  if (
    opts.servername &&
    opts.servername.toLowerCase() !== opts.hostname.toLowerCase()
  ) {
    return undefined;
  }
  const hostname = opts.hostname.toLowerCase();
  const bracketed =
    hostname.includes(":") && !hostname.startsWith("[")
      ? `[${hostname}]`
      : hostname;
  const port = opts.port && opts.port !== "443" ? `:${opts.port}` : "";
  return `https://${bracketed}${port}`;
}

function retainReadyWarmSocket(
  store: WarmOriginStore,
  key: string,
  socket: WarmSocket,
): void {
  const dispose = () => {
    if (store.warmOrigins.get(key) !== readyEntry) {
      return;
    }
    store.warmOrigins.delete(key);
    readyEntry.detach();
    destroySocket(socket);
  };
  const expiry = AbortSignal.timeout(store.warmSocketLifetimeMs);
  const readyEntry: ReadyWarmOrigin = {
    state: "ready",
    socket,
    detach() {
      expiry.removeEventListener("abort", dispose);
      socket.off("error", dispose);
      socket.off("close", dispose);
      socket.off("end", dispose);
    },
  };
  store.warmOrigins.set(key, readyEntry);
  expiry.addEventListener("abort", dispose, { once: true });
  socket.once("error", dispose);
  socket.once("close", dispose);
  socket.once("end", dispose);
}

function settleWarmWaiter(
  store: WarmOriginStore,
  waiter: WarmOriginWaiter,
  err: Error | null,
  socket: WarmSocket | null,
): void {
  if (store.destroyed) {
    if (socket) {
      destroySocket(socket);
    }
    waiter.callback(err ?? new Error("Runner dispatch pool destroyed"), null);
    return;
  }
  if (err) {
    if (socket) {
      destroySocket(socket);
    }
    waiter.callback(err, null);
    return;
  }
  if (!socket || !isReusableWarmSocket(socket)) {
    if (socket) {
      destroySocket(socket);
    }
    store.baseConnect(waiter.opts, waiter.callback);
    return;
  }
  waiter.callback(null, socket);
}

function connectWithWarmCache(
  store: WarmOriginStore,
  opts: buildConnector.Options,
  callback: buildConnector.Callback,
): void {
  const key = warmOriginKey(opts);
  const entry = key ? store.warmOrigins.get(key) : undefined;
  if (key && entry) {
    store.warmOrigins.delete(key);
    if (entry.state === "connecting") {
      entry.waiter = { opts, callback };
      return;
    }
    entry.detach();
    const { socket } = entry;
    if (isReusableWarmSocket(socket)) {
      // Undici's Client._resume holds kResuming=2 across connect(); a sync
      // callback would be ignored and stall the queued request.
      queueMicrotask(() => {
        if (store.destroyed) {
          destroySocket(socket);
          callback(new Error("Runner dispatch pool destroyed"), null);
          return;
        }
        if (!isReusableWarmSocket(socket)) {
          destroySocket(socket);
          store.baseConnect(opts, callback);
          return;
        }
        callback(null, socket);
      });
      return;
    }
    destroySocket(socket);
  }
  store.baseConnect(opts, callback);
}

function startWarmOrigin(
  store: WarmOriginStore,
  origin: string,
  hasFreeSocket: (origin: string) => boolean,
): void {
  if (store.destroyed) {
    return;
  }
  const parsed = parseWarmHttpsOrigin(origin);
  if (!parsed) {
    return;
  }
  const key = parsed.origin;
  if (hasFreeSocket(key)) {
    return;
  }
  for (const [entryKey, entry] of store.warmOrigins) {
    if (entry.state === "ready" && !isReusableWarmSocket(entry.socket)) {
      store.warmOrigins.delete(entryKey);
      entry.detach();
      destroySocket(entry.socket);
    }
  }
  if (
    store.warmOrigins.has(key) ||
    store.warmOrigins.size >= MAX_WARM_CONNECTIONS
  ) {
    return;
  }

  const entry: ConnectingWarmOrigin = { state: "connecting" };
  store.warmOrigins.set(key, entry);

  let inFlightSocket: WarmSocket | undefined;
  let settled = false;
  const onConnect: buildConnector.Callback = (err, socket) => {
    settled = true;
    if (inFlightSocket) {
      store.inFlightWarmSockets.delete(inFlightSocket);
      inFlightSocket = undefined;
    }
    if (entry.waiter) {
      const waiter = entry.waiter;
      entry.waiter = undefined;
      settleWarmWaiter(store, waiter, err, socket);
      return;
    }
    if (store.destroyed || store.warmOrigins.get(key) !== entry) {
      if (socket) {
        destroySocket(socket);
      }
      return;
    }
    if (err || !socket || !isReusableWarmSocket(socket) || hasFreeSocket(key)) {
      store.warmOrigins.delete(key);
      if (socket) {
        destroySocket(socket);
      }
      return;
    }
    retainReadyWarmSocket(store, key, socket);
  };

  const started = safeSync(() => {
    return Reflect.apply(store.baseConnect, undefined, [
      {
        host: parsed.host,
        hostname: unbracketHostname(parsed.hostname),
        protocol: parsed.protocol,
        port: parsed.port,
      },
      onConnect,
    ]);
  });
  if ("error" in started) {
    if (store.warmOrigins.get(key) === entry) {
      store.warmOrigins.delete(key);
    }
    return;
  }
  if (!settled && isSocket(started.ok)) {
    inFlightSocket = started.ok;
    store.inFlightWarmSockets.add(started.ok);
  }
}

function destroyWarmStore(store: WarmOriginStore): void {
  store.destroyed = true;
  for (const entry of store.warmOrigins.values()) {
    if (entry.state === "ready") {
      entry.detach();
      destroySocket(entry.socket);
    }
  }
  store.warmOrigins.clear();
  const error = new Error("Runner dispatch pool destroyed");
  for (const socket of store.inFlightWarmSockets) {
    destroySocket(socket, error);
  }
  store.inFlightWarmSockets.clear();
}

export function createRunnerDispatchPool(options?: RunnerDispatchPoolOptions) {
  const store: WarmOriginStore = {
    warmOrigins: new Map(),
    inFlightWarmSockets: new Set(),
    baseConnect: buildConnector({ allowH2: false }),
    warmSocketLifetimeMs:
      options?.warmSocketLifetimeMs ?? DEFAULT_WARM_SOCKET_LIFETIME_MS,
    destroyed: false,
  };

  const dispatcher = new Agent({
    allowH2: false,
    // Open another socket immediately when all HTTP/1.1 sockets are busy.
    connections: null,
    pipelining: 1,
    keepAliveTimeout: IDLE_MS,
    keepAliveMaxTimeout: IDLE_MS,
    connect(opts, callback) {
      connectWithWarmCache(store, opts, callback);
    },
  });
  // Native Fetch uses dispatch. Its bundled types also describe a different
  // version of Undici's compose API.
  const fetchDispatcher: Pick<FetchDispatcher, "dispatch"> = dispatcher;

  function poolStats(origin: string) {
    const stats = dispatcher.stats[origin];
    return {
      connected: Number(stats?.connected ?? 0),
      free: stats && "free" in stats ? stats.free : 0,
      pending: stats?.pending ?? 0,
    };
  }

  return {
    request(url: string, options: RequestInit) {
      return fetch(url, {
        ...options,
        dispatcher: fetchDispatcher as FetchDispatcher,
      });
    },
    poolStats,
    warmOrigin(origin: string) {
      startWarmOrigin(store, origin, (key) => {
        return poolStats(key).free > 0;
      });
    },
    destroy() {
      destroyWarmStore(store);
      return dispatcher.destroy();
    },
  };
}
