import { answerNode, prepareTrickle } from "@okouai/core/node-tunnel/trickle";
import { rtcSignaling$ } from "./realtime.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import type {
  NodeTunnelService,
  NodeTunnelPipeGrant,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  workspaceFileSearchResponseSchema,
  type WorkspaceFileSearchResponse,
} from "@okouai/api-contracts/validators/workspaces";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import {
  type TunnelStage,
  RelayWakeTimeoutError,
  openWokenRelayTunnel,
} from "@okouai/core/node-tunnel/index";
import {
  connectNodeTunnelV3,
  type PureBrowserIrohDialer,
} from "@okouai/core/node-tunnel/v3/client";
import {
  NodeTunnelError,
  type NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { createIrohWasmDialer } from "@okouai/tunnel-wasm";
import { command, computed, state } from "ccstate";
import { captureNodeSession } from "../lib/posthog.ts";
import { accept } from "../lib/accept.ts";
import { monotonicNow, now } from "../lib/time.ts";
import type {
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { rootSignal$, rootVersion$ } from "./root-signal.ts";
import { detach, Reason, waitLoopUntil } from "./utils.ts";

import { remoteDeviceDirectory$ } from "./remote-device-directory.ts";
import { createControlPool } from "@okouai/core/node-tunnel/control-pool";

const TICKET_REFRESH_MARGIN_MS = 30_000;
// Relay attempts wake the node at 0, 2.5 and 6.5 s and give up after 16 s.
const RELAY_WAKE_WINDOWS_MS = [2500, 4000, 9500] as const;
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

type TunnelApiStatus = 400 | 403 | 404 | 409 | 503;

export type NodeTunnelOutcome<T> =
  | { readonly kind: "ok"; readonly value: T }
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
  return state<ReadonlyMap<string, ActiveTunnel>>(new Map());
});

export const invalidateNodeTunnels$ = command(({ get, set }) => {
  const cache$ = get(tunnelCache$);
  for (const entry of get(cache$).values()) {
    entry.session.close("Remote Devices changed");
  }
  set(cache$, new Map());
});

/** Closes every cached session when the app lifetime that owns them ends. */
export const closeNodeTunnelsOnExit$ = command(
  ({ get, set }, signal: AbortSignal) => {
    // Agent grant changes must not close an authenticated user's desktop.
    // On root shutdown close only the sessions owned by this app lifetime.
    const pool = get(controlPool$);
    signal.addEventListener(
      "abort",
      () => {
        pool.close();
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
    if (!entry || entry.session !== session) {
      return;
    }
    const next = new Map(get(cache$));
    next.delete(connectionId);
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
  ({ get, set }, connectionId: string, entry: ActiveTunnel) => {
    const cache$ = get(tunnelCache$);
    const previous = get(cache$).get(connectionId)?.session;
    const stored = entry.session;
    if (previous && previous !== stored) {
      previous.close("Replaced by a newer tunnel");
    }
    const next = new Map(get(cache$));
    next.set(connectionId, entry);
    set(cache$, next);
    if (stored !== previous) {
      detach(
        set(evictClosedTunnel$, connectionId, stored, get(rootSignal$)),
        Reason.Daemon,
        "evict a closed node tunnel session",
      );
    }
  },
);

/** Maps a ticket or pipe response other than 200 to its tunnel outcome. */
function apiFailure(status: TunnelApiStatus, body: unknown): ResolvedTunnel {
  const code = errorCode(body);
  return { kind: "api-error", status, code };
}

export const openTunnel$ = command(
  async (
    { get },
    connectionId: string,
    ticket: {
      readonly nodeId: string;
      readonly ticket: string;
      readonly grant?: NodeTunnelPipeGrant;
    },
    options: {
      readonly control?: boolean;
      readonly services?: NodeTunnelService[];
      readonly rtc?: ReturnType<typeof prepareTrickle>;
      readonly onStage?: (stage: TunnelStage) => void;
    },
    signal: AbortSignal,
  ): Promise<{ readonly session: NodeTunnelSession } | ResolvedTunnel> => {
    // Older APIs issue only the ticket. Every retry needs a fresh wake.
    let firstGrant = ticket.grant;
    let session = options.rtc?.session;
    const [relay] = await Promise.allSettled([
      openWokenRelayTunnel({
        answerNode,
        onStage: options.onStage,
        rtc: options.rtc,
        requestPipe: async () => {
          const rtcSession = session;
          session = undefined;
          if (firstGrant) {
            const grant = firstGrant;
            firstGrant = undefined;
            return grant;
          }
          const pipe = await accept(
            get(apiClient$)(nodeTunnelContract).createPipe({
              query: {
                service: options.control ? "control" : undefined,
                rtcSocket:
                  !options.control && globalThis.RTCPeerConnection
                    ? "1"
                    : undefined,
                rtcSession,
              },
              body: { connectionId, services: options.services },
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

/** Reuse a live session when possible, renewing its ticket before expiry. */
const resolveTunnel$ = command(
  async (
    { get, set },
    connectionId: string,
    allowReuse: boolean,
    signal: AbortSignal,
  ): Promise<ResolvedTunnel> => {
    const entry = get(get(tunnelCache$)).get(connectionId);
    const existing = allowReuse ? entry : null;
    if (
      existing &&
      existing.ticketExp * 1000 - now() > TICKET_REFRESH_MARGIN_MS
    ) {
      return { kind: "tunnel", tunnel: existing, reused: true };
    }

    using rtc = prepareTrickle(get(rtcSignaling$), signal);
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
        set(storeTunnelEntry$, connectionId, tunnel);
        return { kind: "tunnel", tunnel, reused: true };
      }
    } else if (entry) {
      set(dropTunnel$, connectionId, entry.session);
    }

    const opened = await set(
      openTunnel$,
      connectionId,
      ticket,
      { rtc },
      signal,
    );
    signal.throwIfAborted();
    if (!("session" in opened)) {
      return opened;
    }
    const raced = get(get(tunnelCache$)).get(connectionId);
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
    set(storeTunnelEntry$, connectionId, tunnel);
    return { kind: "tunnel", tunnel, reused: false };
  },
);

const controlPool$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return createControlPool(now);
});

function controlServices(): NodeTunnelService[] {
  return ["svc:meta", "svc:fs", "svc:resources"];
}

type ControlSessionEntry = {
  session: NodeTunnelSession;
  direct: boolean;
  ticket: string;
  ticketExp: number;
};

function parseBrowserRelayAllowlist(): readonly string[] {
  const raw: unknown = (
    import.meta as unknown as { env?: Record<string, unknown> }
  ).env?.VITE_OKOU_IROH_RELAY_ALLOWLIST;
  if (typeof raw !== "string" || !raw.trim()) {
    return [];
  }
  return raw
    .split(",")
    .map((entry) => {
      return entry.trim();
    })
    .filter((entry) => {
      return entry.length > 0;
    });
}

const defaultPureBrowserIrohDialer = createIrohWasmDialer({
  allowedRelayOrigins: parseBrowserRelayAllowlist(),
});
const pureBrowserIrohDialerState$ = state<{
  readonly dial: PureBrowserIrohDialer;
}>({
  dial: defaultPureBrowserIrohDialer,
});
export const pureBrowserIrohDialer$ = computed((get) => {
  return get(pureBrowserIrohDialerState$).dial;
});

/** Replaces the Path 2 pure-browser `iroh-wasm` dialer (used by tests). */
export const setPureBrowserIrohDialer$ = command(
  ({ set }, dialer: PureBrowserIrohDialer = defaultPureBrowserIrohDialer) => {
    set(pureBrowserIrohDialerState$, { dial: dialer });
  },
);

/**
 * Establishes or renews a Tunnel v3 Control session.
 *
 * Strictly fail-closed (Red Line 2): once a host advertises Tunnel v3, any
 * connectV3 API error, unreachable local bridge, or pure-browser iroh-wasm
 * failure throws rather than falling back to Tunnel v2.
 */
async function acquireControlV3(params: {
  readonly api: InitClientReturn<typeof nodeTunnelContract, InitClientArgs>;
  readonly connectionId: string;
  readonly started: number;
  readonly onStage: ((stage: TunnelStage) => void) | undefined;
  readonly owner: AbortSignal;
  readonly existing: ControlSessionEntry | undefined;
  readonly pureBrowserDialer: PureBrowserIrohDialer;
}): Promise<ControlSessionEntry> {
  const {
    api,
    connectionId,
    started,
    onStage,
    owner,
    existing,
    pureBrowserDialer,
  } = params;
  const v3Response = await accept(
    api.connectV3({
      body: { connectionId, services: controlServices() },
      query: { service: "control" },
      fetchOptions: { signal: owner },
    }),
    [200, 400, 403, 404, 409, 503],
    owner,
    { showErrorToast: false },
  );
  owner.throwIfAborted();
  if (v3Response.status !== 200) {
    throw new NodeTunnelError(
      errorCode(v3Response.body) ?? "connect_v3_failed",
      `Tunnel v3 connect refused (${v3Response.status})`,
    );
  }
  if (existing) {
    const { ticket, ticketExp, target } = v3Response.body;
    const endpointMismatch =
      existing.session.welcome.endpointId &&
      existing.session.welcome.endpointId !== target.endpointId;
    if (existing.session.welcome.nodeId !== target.nodeId || endpointMismatch) {
      throw new Error("Control host changed");
    }
    await existing.session.reauth(ticket);
    return { ...existing, ticket, ticketExp };
  }
  onStage?.("grant");
  const connected = await connectNodeTunnelV3({
    connect: v3Response.body,
    client: TUNNEL_CLIENT,
    signal: owner,
    pureBrowserDialer,
  });
  if (
    connected.session.welcome.services.length !== 1 ||
    connected.session.welcome.services[0] !== "svc:control"
  ) {
    connected.session.close("Control negotiation failed");
    throw new Error("Expected a Control session");
  }
  const direct = connected.bridgeInfo?.path === "direct";
  captureNodeSession(
    direct,
    direct ? "grant" : "relay",
    Math.round(monotonicNow() - started),
  );
  return {
    session: connected.session,
    direct,
    ticket: v3Response.body.ticket,
    ticketExp: v3Response.body.ticketExp,
  };
}

export const acquireControl$ = command(
  async (
    { get, set },
    connectionId: string,
    onStage: ((stage: TunnelStage) => void) | undefined,
    signal: AbortSignal,
  ) => {
    const started = monotonicNow();
    const devices = await get(remoteDeviceDirectory$);
    signal.throwIfAborted();
    const targetDevice = devices.find((device) => {
      return (
        (device.serviceSessions || device.supportsTunnelV3) &&
        device.connections.some((connection) => {
          return connection.id === connectionId;
        })
      );
    });
    if (!targetDevice) {
      return;
    }
    const supportsTunnelV3 = targetDevice.supportsTunnelV3 === true;
    const services = controlServices();
    const api = get(apiClient$)(nodeTunnelContract);
    const pureBrowserDialer = get(pureBrowserIrohDialer$);

    const lease = await get(controlPool$).acquire(
      connectionId,
      signal,
      async (owner, existing) => {
        if (supportsTunnelV3) {
          return await acquireControlV3({
            api,
            connectionId,
            started,
            onStage,
            owner,
            existing,
            pureBrowserDialer,
          });
        }
        const issued = await accept(
          api.createTicket({
            body: { connectionId, services },
            query: {
              service: "control",
              wake: existing ? undefined : "resources",
              rtcSocket: globalThis.RTCPeerConnection ? "1" : undefined,
            },
            fetchOptions: { signal: owner },
          }),
          [200, 400, 403, 404, 409, 503],
          owner,
          { showErrorToast: false },
        );
        owner.throwIfAborted();
        if (issued.status !== 200 || issued.body.service !== "control") {
          throw new Error("Control ticket refused");
        }
        const { ticket, ticketExp, nodeId } = issued.body;
        if (existing) {
          if (existing.session.welcome.nodeId !== nodeId) {
            throw new Error("Control host changed");
          }
          await existing.session.reauth(ticket);
          return { ...existing, ticket, ticketExp };
        }
        let direct = true;
        let lastStage: TunnelStage = "grant";
        const opened = await set(
          openTunnel$,
          connectionId,
          issued.body,
          {
            control: true,
            services,
            onStage(stage) {
              if (stage === "relay") {
                direct = false;
              } else {
                lastStage = stage;
              }
              onStage?.(stage);
            },
          },
          owner,
        );
        if (!("session" in opened)) {
          throw new Error("Control session failed");
        }
        if (
          opened.session.welcome.services.length !== 1 ||
          opened.session.welcome.services[0] !== "svc:control"
        ) {
          opened.session.close("Control negotiation failed");
          throw new Error("Expected a Control session");
        }
        captureNodeSession(
          direct,
          lastStage,
          Math.round(monotonicNow() - started),
        );
        return { session: opened.session, direct, ticket, ticketExp };
      },
    );
    signal.throwIfAborted();
    return lease;
  },
);

/** Sends one `svc:fs` GET and returns the decoded JSON body. */
const requestNodeFs$ = command(
  async (
    { set },
    connectionId: string,
    path: string,
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<unknown>> => {
    const [control] = await Promise.allSettled([
      set(acquireControl$, connectionId, undefined, signal),
    ]);
    signal.throwIfAborted();
    if (control.status === "rejected") {
      return { kind: "transport-error" };
    }
    if (control.value) {
      const { session, ticket, release } = control.value;
      const fetched = await fetchNodeJsonWithin(
        session,
        path,
        ticket,
        signal,
      ).finally(release);
      signal.throwIfAborted();
      if (fetched === TIMED_OUT) {
        return { kind: "timeout" };
      }
      if (fetched.status === "rejected") {
        return { kind: "transport-error" };
      }
      const { status, body } = fetched.value;
      return status === 200
        ? { kind: "ok", value: body }
        : { kind: "node-error", status, code: errorCode(body) };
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
