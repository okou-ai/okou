import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import type { NodeTunnelService } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  workspaceFileSearchResponseSchema,
  type WorkspaceFileSearchResponse,
} from "@okouai/api-contracts/validators/workspaces";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import {
  connectNodeTunnelV3,
  type PureBrowserIrohDialer,
} from "@okouai/core/node-tunnel/v3/client";
import {
  NodeTunnelError,
  type NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { probeLoopback } from "@okouai/core/node-tunnel/v3/loopback";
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
import { rootVersion$ } from "./root-signal.ts";
import { waitLoopUntil } from "./utils.ts";

import { createControlPool } from "@okouai/core/node-tunnel/control-pool";

const NODE_REQUEST_TIMEOUT_MS = 16_000;
const TIMED_OUT = Symbol("timed out");
const TUNNEL_CLIENT = {
  kind: "web",
  version: __OKOU_APP_VERSION__,
} as const;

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
  | { readonly kind: "timeout" }
  | { readonly kind: "transport-error" };

/** Closes every cached session when the app lifetime that owns them ends. */
export const closeNodeTunnelsOnExit$ = command(
  ({ get }, signal: AbortSignal) => {
    // Agent grant changes must not close an authenticated user's desktop.
    // On root shutdown close only the sessions owned by this app lifetime.
    const pool = get(controlPool$);
    signal.addEventListener(
      "abort",
      () => {
        pool.close();
      },
      { once: true },
    );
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

const defaultPureBrowserIrohDialer = createIrohWasmDialer();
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

export class ControlRefused extends NodeTunnelError {
  constructor(
    readonly response: {
      status: 400 | 403 | 404 | 409 | 503;
      body: { error: { code?: string; message: string } };
    },
  ) {
    super(
      errorCode(response.body) ?? "connect_v3_failed",
      `Tunnel v3 connect refused (${response.status})`,
    );
  }
}

async function acquireControlV3(params: {
  readonly api: InitClientReturn<typeof nodeTunnelContract, InitClientArgs>;
  readonly connectionId: string;
  readonly started: number;
  readonly owner: AbortSignal;
  readonly existing: ControlSessionEntry | undefined;
  readonly pureBrowserDialer: PureBrowserIrohDialer;
}): Promise<ControlSessionEntry> {
  const { api, connectionId, started, owner, existing, pureBrowserDialer } =
    params;
  using loopback = existing ? undefined : await probeLoopback(owner);
  const v3Response = await accept(
    api.connectV3({
      body: {
        connectionId,
        ...(loopback ? { bridge: loopback.proof } : {}),
        services: controlServices(),
      },
      query: { service: "control" },
      fetchOptions: { signal: owner },
    }),
    [200, 400, 403, 404, 409, 503],
    owner,
    { showErrorToast: false },
  );
  owner.throwIfAborted();
  if (v3Response.status !== 200) {
    throw new ControlRefused(v3Response);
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
  const connected = await connectNodeTunnelV3({
    connect: v3Response.body,
    client: TUNNEL_CLIENT,
    signal: owner,
    pureBrowserDialer,
    loopback,
  });
  if (
    connected.session.welcome.services.length !== 1 ||
    connected.session.welcome.services[0] !== "svc:control"
  ) {
    connected.session.close("Control negotiation failed");
    throw new Error("Expected a Control session");
  }
  const direct = connected.session.welcome.transportPath === "direct";
  captureNodeSession(direct, Math.round(monotonicNow() - started));
  return {
    session: connected.session,
    direct,
    ticket: v3Response.body.ticket,
    ticketExp: v3Response.body.ticketExp,
  };
}

export const acquireControl$ = command(
  async ({ get }, connectionId: string, signal: AbortSignal) => {
    const started = monotonicNow();
    signal.throwIfAborted();
    const api = get(apiClient$)(nodeTunnelContract);
    const pureBrowserDialer = get(pureBrowserIrohDialer$);

    const lease = await get(controlPool$).acquire(
      connectionId,
      signal,
      async (owner, existing) => {
        return await acquireControlV3({
          api,
          connectionId,
          started,
          owner,
          existing,
          pureBrowserDialer,
        });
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
      set(acquireControl$, connectionId, signal),
    ]);
    signal.throwIfAborted();
    if (control.status === "rejected") {
      if (control.reason instanceof ControlRefused) {
        return {
          kind: "api-error",
          status: control.reason.response.status,
          code: control.reason.response.body.error.code,
        };
      }
      return { kind: "transport-error" };
    }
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
