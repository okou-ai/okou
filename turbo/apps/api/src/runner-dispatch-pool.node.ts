import "./initialize-fetch.node.ts";
import type { Socket } from "node:net";
import type { TLSSocket } from "node:tls";
import { Agent, buildConnector } from "undici";
import {
  runnerDispatchWarmSocketOutcomes,
  type RunnerDispatchWarmOrigin,
  type RunnerDispatchWarmSocketOutcome,
} from "./signals/external/runner-dispatch-transport";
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

interface WarmOriginAttempt {
  readonly origin: string;
  state: RunnerDispatchWarmOrigin["state"];
}

interface ConnectingWarmOrigin {
  readonly state: "connecting";
  readonly attempt: WarmOriginAttempt;
  waiter?: WarmOriginWaiter;
}

interface ReadyWarmOrigin {
  readonly state: "ready";
  readonly attempt: WarmOriginAttempt;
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
  attempt: WarmOriginAttempt,
  socket: WarmSocket,
): void {
  const key = attempt.origin;
  const dispose = (reason: "expired" | "peer_closed") => {
    if (store.warmOrigins.get(key) !== readyEntry) {
      return;
    }
    attempt.state = reason;
    store.warmOrigins.delete(key);
    readyEntry.detach();
    destroySocket(socket);
  };
  const onExpiry = () => {
    dispose("expired");
  };
  const onPeerClose = () => {
    dispose("peer_closed");
  };
  const expiry = AbortSignal.timeout(store.warmSocketLifetimeMs);
  const readyEntry: ReadyWarmOrigin = {
    state: "ready",
    attempt,
    socket,
    detach() {
      expiry.removeEventListener("abort", onExpiry);
      socket.off("error", onPeerClose);
      socket.off("close", onPeerClose);
      socket.off("end", onPeerClose);
    },
  };
  attempt.state = "ready";
  store.warmOrigins.set(key, readyEntry);
  expiry.addEventListener("abort", onExpiry, { once: true });
  socket.once("error", onPeerClose);
  socket.once("close", onPeerClose);
  socket.once("end", onPeerClose);
}

function connectCold(
  store: WarmOriginStore,
  opts: buildConnector.Options,
  callback: buildConnector.Callback,
  outcome: RunnerDispatchWarmSocketOutcome,
): void {
  store.baseConnect(opts, (err, socket) => {
    if (err !== null) {
      callback(err, null);
      return;
    }
    runnerDispatchWarmSocketOutcomes().set(socket, outcome);
    callback(null, socket);
  });
}

function settleWarmWaiter(
  store: WarmOriginStore,
  waiter: WarmOriginWaiter,
  attempt: WarmOriginAttempt,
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
    attempt.state = "connect_error";
    if (socket) {
      destroySocket(socket);
    }
    waiter.callback(err, null);
    return;
  }
  if (!socket || !isReusableWarmSocket(socket)) {
    attempt.state = "unusable";
    if (socket) {
      destroySocket(socket);
    }
    connectCold(store, waiter.opts, waiter.callback, "miss_unusable");
    return;
  }
  runnerDispatchWarmSocketOutcomes().set(socket, "connecting_hit");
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
    entry.attempt.state = "claimed";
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
          entry.attempt.state = "unusable";
          destroySocket(socket);
          connectCold(store, opts, callback, "miss_unusable");
          return;
        }
        runnerDispatchWarmSocketOutcomes().set(socket, "ready_hit");
        callback(null, socket);
      });
      return;
    }
    entry.attempt.state = "unusable";
    destroySocket(socket);
    connectCold(store, opts, callback, "miss_unusable");
    return;
  }
  connectCold(
    store,
    opts,
    callback,
    key ? "miss_no_entry" : "miss_incompatible",
  );
}

function startWarmOrigin(
  store: WarmOriginStore,
  origin: string,
  hasFreeSocket: (origin: string) => boolean,
): RunnerDispatchWarmOrigin | undefined {
  if (store.destroyed) {
    return;
  }
  const parsed = parseWarmHttpsOrigin(origin);
  if (!parsed) {
    return;
  }
  const key = parsed.origin;
  if (hasFreeSocket(key)) {
    return { origin: key, state: "skipped_free" };
  }
  for (const [entryKey, entry] of store.warmOrigins) {
    if (entry.state === "ready" && !isReusableWarmSocket(entry.socket)) {
      entry.attempt.state = "unusable";
      store.warmOrigins.delete(entryKey);
      entry.detach();
      destroySocket(entry.socket);
    }
  }
  const existing = store.warmOrigins.get(key);
  if (existing) {
    return existing.attempt;
  }
  if (store.warmOrigins.size >= MAX_WARM_CONNECTIONS) {
    return { origin: key, state: "skipped_cap" };
  }

  const attempt: WarmOriginAttempt = { origin: key, state: "connecting" };
  const entry: ConnectingWarmOrigin = { state: "connecting", attempt };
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
      settleWarmWaiter(store, waiter, attempt, err, socket);
      return;
    }
    if (store.destroyed || store.warmOrigins.get(key) !== entry) {
      if (socket) {
        destroySocket(socket);
      }
      return;
    }
    if (err || !socket || !isReusableWarmSocket(socket)) {
      attempt.state = err ? "connect_error" : "unusable";
      store.warmOrigins.delete(key);
      if (socket) {
        destroySocket(socket);
      }
      return;
    }
    if (hasFreeSocket(key)) {
      attempt.state = "skipped_free";
      store.warmOrigins.delete(key);
      destroySocket(socket);
      return;
    }
    retainReadyWarmSocket(store, attempt, socket);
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
    attempt.state = "connect_error";
    if (store.warmOrigins.get(key) === entry) {
      store.warmOrigins.delete(key);
    }
    return attempt;
  }
  if (!settled && isSocket(started.ok)) {
    inFlightSocket = started.ok;
    store.inFlightWarmSockets.add(started.ok);
  }
  return attempt;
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
      return startWarmOrigin(store, origin, (key) => {
        return poolStats(key).free > 0;
      });
    },
    destroy() {
      destroyWarmStore(store);
      return dispatcher.destroy();
    },
  };
}
