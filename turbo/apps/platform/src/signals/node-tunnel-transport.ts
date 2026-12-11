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
  openLoopbackTunnel,
  openRelayTunnel,
} from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import { command, computed, state } from "ccstate";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { rootSignal$, rootVersion$ } from "./root-signal.ts";
import { detach, Reason } from "./utils.ts";

const LOCAL_CONNECT_TIMEOUT_MS = 150;
const LOCAL_RETRY_AFTER_MS = 15_000;
const TICKET_REFRESH_MARGIN_MS = 30_000;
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

    const pipe = await accept(
      get(apiClient$)(nodeTunnelContract).createPipe({
        body: { connectionId },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 409, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (pipe.status !== 200) {
      return apiFailure(pipe.status, pipe.body);
    }
    const [relay] = await Promise.allSettled([
      openRelayTunnel({
        grant: pipe.body,
        ticket: ticket.ticket,
        expectedNodeId: ticket.nodeId,
        client: TUNNEL_CLIENT,
        signal,
      }),
    ]);
    signal.throwIfAborted();
    return relay.status === "fulfilled"
      ? { session: relay.value }
      : { kind: "transport-error" };
  },
);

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
      const [fetched] = await Promise.allSettled([
        fetchNodeJson(session, path, ticket, signal),
      ]);
      signal.throwIfAborted();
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

async function fetchNodeJson(
  session: NodeTunnelSession,
  path: string,
  ticket: string,
  signal: AbortSignal,
): Promise<{ readonly status: number; readonly body: unknown }> {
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
