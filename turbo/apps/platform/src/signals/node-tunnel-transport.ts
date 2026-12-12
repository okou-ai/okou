import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import type { NodeTunnelService } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  workspaceFileSearchResponseSchema,
  type WorkspaceFileSearchResponse,
} from "@okouai/api-contracts/validators/workspaces";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import {
  RelayWakeTimeoutError,
  openLoopbackTunnel,
  openWokenRelayTunnel,
} from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import { command, computed, state } from "ccstate";
import { accept } from "../lib/accept.ts";
import { monotonicNow, now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { rootSignal$, rootVersion$ } from "./root-signal.ts";
import { detach, Reason, waitLoopUntil } from "./utils.ts";

const LOCAL_CONNECT_TIMEOUT_MS = 150;
const LOCAL_RETRY_AFTER_MS = 15_000;
const TICKET_REFRESH_MARGIN_MS = 30_000;
// Relay attempts wake the node at 0, 2.5 and 6.5 s and give up after 16 s,
// like the directories pipe the tunnel replaces (`lib/pipe-directories.ts`).
const RELAY_WAKE_WINDOWS_MS = [2500, 4000, 9500] as const;
// A node request gets the same budget as a directories pipe request.
const NODE_REQUEST_TIMEOUT_MS = 16_000;
const TIMED_OUT = Symbol("timed out");
const TUNNEL_SERVICES = [
  "svc:meta",
  "svc:fs",
] as const satisfies readonly NodeTunnelService[];
const TUNNEL_CLIENT = {
  kind: "web",
  version: __OKOU_APP_VERSION__,
} as const;

interface ActiveTunnel {
  readonly session: NodeTunnelSession;
  readonly nodeId: string;
  readonly ticket: string;
  readonly ticketExp: number;
}

interface TunnelHostEntry {
  readonly tunnel: ActiveTunnel | null;
  /** Loopback is skipped until this time after a failed local attempt. */
  readonly localRetryAt: number;
  /** The API answered that this connection cannot use the tunnel. */
  readonly unsupported?: true;
}

type TunnelApiStatus = 400 | 403 | 409 | 503;

export type NodeTunnelOutcome<T> =
  | { readonly kind: "ok"; readonly value: T }
  /**
   * The connection cannot use the tunnel; use the legacy transport.
   *
   * N2: remove. The API answers NODE_TUNNEL_UNSUPPORTED for a host from before
   * the node tunnel, and while the `nodeTunnel` switch is off; both keep the
   * legacy transports. Gates (docs/fallback.md section 7): the switch is on
   * for everyone and removed, and the minimum supported Desktop/Gateway
   * release includes the node tunnel. An API from before the tunnel routes
   * maps here as well, with its own gate in `apiFailure`.
   */
  | { readonly kind: "unsupported" }
  | {
      readonly kind: "api-error";
      readonly status: TunnelApiStatus;
      readonly code: string | undefined;
    }
  | {
      readonly kind: "node-error";
      readonly status: number;
      readonly code: string | undefined;
    }
  /** The node did not pair after any wake, or did not answer in time. */
  | { readonly kind: "timeout" }
  | { readonly kind: "transport-error" };

type ResolvedTunnel =
  | {
      readonly kind: "tunnel";
      readonly tunnel: ActiveTunnel;
      readonly reused: boolean;
    }
  | Exclude<NodeTunnelOutcome<never>, { readonly kind: "ok" | "node-error" }>;

/**
 * Tunnel sessions per Remote Device connection, scoped to the signed-in
 * session. Sessions are reused across directory listings and `@` searches.
 */
const tunnelCache$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return state<ReadonlyMap<string, TunnelHostEntry>>(new Map());
});

export const invalidateNodeTunnels$ = command(
  ({ get, set }, hostId?: string) => {
    const cache$ = get(tunnelCache$);
    const current = get(cache$);
    if (!hostId) {
      for (const entry of current.values()) {
        entry.tunnel?.session.close("Remote Devices changed");
      }
      set(cache$, new Map());
      return;
    }
    current.get(hostId)?.tunnel?.session.close("Remote Device changed");
    const next = new Map(current);
    next.delete(hostId);
    set(cache$, next);
  },
);

/** Closes every cached session when the app lifetime that owns them ends. */
export const closeNodeTunnelsOnExit$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(invalidateNodeTunnels$);
      },
      { once: true },
    );
  },
);

const dropTunnel$ = command(
  ({ get, set }, connectionId: string, session: NodeTunnelSession) => {
    session.close("Request failed");
    const cache$ = get(tunnelCache$);
    const entry = get(cache$).get(connectionId);
    if (!entry || entry.tunnel?.session !== session) {
      return;
    }
    const next = new Map(get(cache$));
    next.set(connectionId, { ...entry, tunnel: null });
    set(cache$, next);
  },
);

/**
 * Forgets a cached session once its link closes on its own: the relay ends a
 * pipe at its expiry, and a node can restart. The next request then opens a
 * new session instead of waiting on a dead one.
 */
const evictClosedTunnel$ = command(
  async (
    { set },
    connectionId: string,
    session: NodeTunnelSession,
    signal: AbortSignal,
  ) => {
    await session.closed;
    signal.throwIfAborted();
    set(dropTunnel$, connectionId, session);
  },
);

/** Stores an entry; a session it replaces is closed rather than orphaned. */
const storeTunnelEntry$ = command(
  ({ get, set }, connectionId: string, entry: TunnelHostEntry) => {
    const cache$ = get(tunnelCache$);
    const previous = get(cache$).get(connectionId)?.tunnel?.session;
    const stored = entry.tunnel?.session;
    if (previous && previous !== stored) {
      previous.close("Replaced by a newer tunnel");
    }
    const next = new Map(get(cache$));
    next.set(connectionId, entry);
    set(cache$, next);
    if (stored && stored !== previous) {
      detach(
        set(evictClosedTunnel$, connectionId, stored, get(rootSignal$)),
        Reason.Daemon,
        "evict a closed node tunnel session",
      );
    }
  },
);

/**
 * Remembers that the API called a connection unsupported, so later requests
 * skip the ticket round trip. `invalidateNodeTunnels$` forgets it when the
 * Remote Devices change.
 */
const rememberUnsupported$ = command(({ get, set }, connectionId: string) => {
  const cache$ = get(tunnelCache$);
  const entry = get(cache$).get(connectionId);
  entry?.tunnel?.session.close("Node tunnel is not available");
  const next = new Map(get(cache$));
  next.set(connectionId, {
    tunnel: null,
    localRetryAt: entry?.localRetryAt ?? 0,
    unsupported: true,
  });
  set(cache$, next);
});

/** Maps a ticket or pipe response other than 200 to its tunnel outcome. */
function apiFailure(
  status: TunnelApiStatus | 404,
  body: unknown,
): ResolvedTunnel {
  // N2: remove. Rollout fallback, new app -> old API: during a deployment or
  // after a rollback, a newly promoted app can reach an API version from
  // before the additive node tunnel routes existed, which answers 404 with a
  // body that is not this route's error shape. Use the legacy transports;
  // they report their own error when the connection really does not exist.
  // Remove after that API is neither serving nor retained as a production
  // rollback target.
  if (status === 404) {
    return { kind: "unsupported" };
  }
  const code = errorCode(body);
  if (status === 409 && code === "NODE_TUNNEL_UNSUPPORTED") {
    return { kind: "unsupported" };
  }
  return { kind: "api-error", status, code };
}

const openTunnel$ = command(
  async (
    { get, set },
    connectionId: string,
    ticket: { readonly nodeId: string; readonly ticket: string },
    localPort: number | null,
    signal: AbortSignal,
  ): Promise<{ readonly session: NodeTunnelSession } | ResolvedTunnel> => {
    const entry = get(get(tunnelCache$)).get(connectionId);
    let localRetryAt = entry?.localRetryAt ?? 0;
    if (localPort !== null && now() >= localRetryAt) {
      const [local] = await Promise.allSettled([
        openLoopbackTunnel({
          port: localPort,
          ticket: ticket.ticket,
          expectedNodeId: ticket.nodeId,
          client: TUNNEL_CLIENT,
          signal,
          connectTimeoutMs: LOCAL_CONNECT_TIMEOUT_MS,
        }),
      ]);
      signal.throwIfAborted();
      if (local.status === "fulfilled") {
        return { session: local.value };
      }
      localRetryAt = now() + LOCAL_RETRY_AFTER_MS;
      set(storeTunnelEntry$, connectionId, {
        tunnel: get(get(tunnelCache$)).get(connectionId)?.tunnel ?? null,
        localRetryAt,
      });
    }

    const [relay] = await Promise.allSettled([
      openWokenRelayTunnel({
        requestPipe: async () => {
          const pipe = await accept(
            get(apiClient$)(nodeTunnelContract).createPipe({
              body: { connectionId },
              fetchOptions: { signal },
            }),
            [200, 400, 403, 404, 409, 503],
            signal,
            { showErrorToast: false },
          );
          if (pipe.status !== 200) {
            throw new PipeRefusedError(apiFailure(pipe.status, pipe.body));
          }
          return pipe.body;
        },
        windowsMs: RELAY_WAKE_WINDOWS_MS,
        ticket: ticket.ticket,
        expectedNodeId: ticket.nodeId,
        client: TUNNEL_CLIENT,
        signal,
        elapse: elapseMonotonic,
      }),
    ]);
    signal.throwIfAborted();
    if (relay.status === "fulfilled") {
      return { session: relay.value };
    }
    if (relay.reason instanceof PipeRefusedError) {
      return relay.reason.outcome;
    }
    return relay.reason instanceof RelayWakeTimeoutError
      ? { kind: "timeout" }
      : { kind: "transport-error" };
  },
);

/** A pipe request the API answered with an error; it ends the relay open. */
class PipeRefusedError extends Error {
  constructor(readonly outcome: ResolvedTunnel) {
    super("The API refused the relay pipe");
  }
}

/** Waits `ms` on the elapsed-time clock, so a system clock change cannot. */
async function elapseMonotonic(ms: number, signal: AbortSignal): Promise<void> {
  const until = monotonicNow() + ms;
  await waitLoopUntil(
    () => {
      return monotonicNow() >= until;
    },
    250,
    signal,
    { testIntervalMs: 0 },
  );
  signal.throwIfAborted();
}

/**
 * Re-authenticates a cached session with a new ticket. A session that fails is
 * dropped here, before the caller's abort check, so a request cancelled
 * meanwhile does not leave it in the cache for the next one.
 */
async function reauthOrDrop(
  session: NodeTunnelSession,
  ticket: string,
  drop: () => void,
): Promise<boolean> {
  const [reauthed] = await Promise.allSettled([session.reauth(ticket)]);
  if (reauthed.status === "rejected") {
    drop();
  }
  return reauthed.status === "fulfilled";
}

/**
 * Returns a usable tunnel for one connection: a cached session (re-authenticated
 * before its ticket expires), a loopback session when this browser runs on the
 * node's machine, or a relay session through pipe-worker.
 */
const resolveTunnel$ = command(
  async (
    { get, set },
    connectionId: string,
    allowReuse: boolean,
    signal: AbortSignal,
  ): Promise<ResolvedTunnel> => {
    const entry = get(get(tunnelCache$)).get(connectionId);
    const existing = allowReuse ? (entry?.tunnel ?? null) : null;
    if (
      existing &&
      existing.ticketExp * 1000 - now() > TICKET_REFRESH_MARGIN_MS
    ) {
      return { kind: "tunnel", tunnel: existing, reused: true };
    }

    const issued = await accept(
      get(apiClient$)(nodeTunnelContract).createTicket({
        body: { connectionId, services: [...TUNNEL_SERVICES] },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 409, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (issued.status !== 200) {
      return apiFailure(issued.status, issued.body);
    }
    const ticket = issued.body;

    if (existing?.nodeId === ticket.nodeId) {
      const reauthed = await reauthOrDrop(
        existing.session,
        ticket.ticket,
        () => {
          set(dropTunnel$, connectionId, existing.session);
        },
      );
      signal.throwIfAborted();
      if (reauthed) {
        const tunnel = {
          ...existing,
          ticket: ticket.ticket,
          ticketExp: ticket.ticketExp,
        };
        set(storeTunnelEntry$, connectionId, {
          tunnel,
          localRetryAt: entry?.localRetryAt ?? 0,
        });
        return { kind: "tunnel", tunnel, reused: true };
      }
    } else if (entry?.tunnel) {
      set(dropTunnel$, connectionId, entry.tunnel.session);
    }

    const opened = await set(
      openTunnel$,
      connectionId,
      ticket,
      ticket.localPort,
      signal,
    );
    signal.throwIfAborted();
    if (!("session" in opened)) {
      return opened;
    }
    const raced = get(get(tunnelCache$)).get(connectionId)?.tunnel;
    if (raced?.nodeId === ticket.nodeId) {
      // A concurrent request stored its tunnel first; share that one.
      opened.session.close("Superseded by a concurrent tunnel");
      return { kind: "tunnel", tunnel: raced, reused: true };
    }
    const tunnel = {
      session: opened.session,
      nodeId: ticket.nodeId,
      ticket: ticket.ticket,
      ticketExp: ticket.ticketExp,
    };
    set(storeTunnelEntry$, connectionId, {
      tunnel,
      localRetryAt: get(get(tunnelCache$)).get(connectionId)?.localRetryAt ?? 0,
    });
    return { kind: "tunnel", tunnel, reused: false };
  },
);

/** Sends one `svc:fs` GET and returns the decoded JSON body. */
const requestNodeFs$ = command(
  async (
    { get, set },
    connectionId: string,
    path: string,
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<unknown>> => {
    const features = await get(featureSwitches$);
    signal.throwIfAborted();
    // The switch gates the tunnel in the client as well. An account without
    // it, or a connection the API already called unsupported, goes straight to
    // the legacy transports instead of asking the API on every request.
    if (
      !features[FeatureSwitchKey.NodeTunnel] ||
      get(get(tunnelCache$)).get(connectionId)?.unsupported
    ) {
      return { kind: "unsupported" };
    }
    let allowReuse = true;
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const resolved = await set(
        resolveTunnel$,
        connectionId,
        allowReuse,
        signal,
      );
      signal.throwIfAborted();
      if (resolved.kind === "unsupported") {
        set(rememberUnsupported$, connectionId);
      }
      if (resolved.kind !== "tunnel") {
        return resolved;
      }
      const { session, ticket } = resolved.tunnel;
      const fetched = await fetchNodeJsonWithin(session, path, ticket, signal);
      signal.throwIfAborted();
      if (fetched === TIMED_OUT) {
        // The session may be stuck; the next request opens a fresh one.
        set(dropTunnel$, connectionId, session);
        return { kind: "timeout" };
      }
      if (fetched.status === "fulfilled") {
        const { status, body } = fetched.value;
        return status === 200
          ? { kind: "ok", value: body }
          : { kind: "node-error", status, code: errorCode(body) };
      }
      set(dropTunnel$, connectionId, session);
      if (!resolved.reused) {
        return { kind: "transport-error" };
      }
      // A cached session may have died silently; retry once on a fresh one.
      allowReuse = false;
    }
    return { kind: "transport-error" };
  },
);

/**
 * `fetchNodeJson`, settled, or `TIMED_OUT` once `NODE_REQUEST_TIMEOUT_MS`
 * pass without an answer. The caller closes a timed-out session, which ends
 * the request; an answer ends the deadline at its next check.
 */
async function fetchNodeJsonWithin(
  session: NodeTunnelSession,
  path: string,
  ticket: string,
  signal: AbortSignal,
): Promise<PromiseSettledResult<NodeJsonResponse> | typeof TIMED_OUT> {
  const until = monotonicNow() + NODE_REQUEST_TIMEOUT_MS;
  let answered = false;
  async function request() {
    const [result] = await Promise.allSettled([
      fetchNodeJson(session, path, ticket, signal),
    ]);
    answered = true;
    return result;
  }
  async function deadline(): Promise<typeof TIMED_OUT> {
    await waitLoopUntil(
      () => {
        return answered || monotonicNow() >= until;
      },
      250,
      signal,
      { testIntervalMs: 0 },
    );
    return TIMED_OUT;
  }
  return await Promise.race([request(), deadline()]);
}

interface NodeJsonResponse {
  readonly status: number;
  readonly body: unknown;
}

async function fetchNodeJson(
  session: NodeTunnelSession,
  path: string,
  ticket: string,
  signal: AbortSignal,
): Promise<NodeJsonResponse> {
  const response = await nodeTunnelFetch(session, "svc:fs", {
    method: "GET",
    path,
    ticket,
    signal,
  });
  return { status: response.status, body: await response.json() };
}

function errorCode(body: unknown): string | undefined {
  if (
    typeof body === "object" &&
    body !== null &&
    "error" in body &&
    typeof body.error === "object" &&
    body.error !== null &&
    "code" in body.error &&
    typeof body.error.code === "string"
  ) {
    return body.error.code;
  }
  return undefined;
}

function parsedOutcome<T>(
  outcome: NodeTunnelOutcome<unknown>,
  parse: (value: unknown) => T | null,
): NodeTunnelOutcome<T> {
  if (outcome.kind !== "ok") {
    return outcome;
  }
  const value = parse(outcome.value);
  return value === null ? { kind: "transport-error" } : { kind: "ok", value };
}

export const browseNodeDirectories$ = command(
  async (
    { set },
    connectionId: string,
    path: string | null,
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<WorkspaceDirectoryListing>> => {
    const query = path ? `?path=${encodeURIComponent(path)}` : "";
    const outcome = await set(
      requestNodeFs$,
      connectionId,
      `/v1/fs/list${query}`,
      signal,
    );
    signal.throwIfAborted();
    return parsedOutcome(outcome, (value) => {
      const parsed = workspaceDirectoryListingSchema.safeParse(value);
      return parsed.success ? parsed.data : null;
    });
  },
);

export const searchNodeWorkspaceFiles$ = command(
  async (
    { set },
    params: {
      readonly connectionId: string;
      readonly workspacePath: string;
      readonly query: string;
      readonly limit: number;
    },
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<WorkspaceFileSearchResponse>> => {
    const searchParams = new URLSearchParams({
      workspace: params.workspacePath,
      q: params.query,
      limit: String(params.limit),
    });
    const outcome = await set(
      requestNodeFs$,
      params.connectionId,
      `/v1/fs/search?${searchParams.toString()}`,
      signal,
    );
    signal.throwIfAborted();
    return parsedOutcome(outcome, (value) => {
      const parsed = workspaceFileSearchResponseSchema.safeParse(value);
      return parsed.success ? parsed.data : null;
    });
  },
);
