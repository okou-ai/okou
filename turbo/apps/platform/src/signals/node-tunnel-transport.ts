import { readChromeProfiles } from "@okouai/core/node-tunnel/chrome";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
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
import { rootVersion$ } from "./root-signal.ts";
import { throwIfAbort } from "./utils.ts";

import { createControlPool } from "@okouai/core/node-tunnel/control-pool";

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
  | { readonly kind: "transport-error" };

// close() drops every entry and cancels in-flight dials. The pool can then
// accept a new lease without retaining a session from the previous identity.
const controlPool$ = computed((get) => {
  get(rootVersion$);
  return createControlPool(now);
});
export const releaseSessionTunnels$ = command(({ get }) => {
  get(controlPool$).close();
});

export const closeNodeTunnelsOnExit$ = command(
  ({ get }, signal: AbortSignal) => {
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
  readonly expectedEndpoint?: string;
  readonly chromeProfiles?: boolean;
  readonly api: InitClientReturn<typeof nodeTunnelContract, InitClientArgs>;
  readonly connectionId: string;
  readonly started: number;
  readonly owner: AbortSignal;
  readonly existing: NodeTunnelSession | undefined;
  readonly pureBrowserDialer: PureBrowserIrohDialer;
}): Promise<NodeTunnelSession> {
  const { api, connectionId, started, owner, existing, pureBrowserDialer } =
    params;
  using loopback =
    existing || params.expectedEndpoint
      ? undefined
      : await probeLoopback(owner);
  const v3Response = await accept(
    api.connectV3({
      body: {
        connectionId,
        ...(loopback ? { bridge: loopback.proof } : {}),
        services: params.chromeProfiles
          ? ["svc:chrome-profiles"]
          : ["svc:meta", "svc:fs", "svc:resources"],
      },
      query: {
        service: "control",
        renewEndpoint: existing?.welcome.endpointId,
      },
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
  if (
    params.expectedEndpoint &&
    params.expectedEndpoint !== v3Response.body.target.endpointId
  ) {
    throw new Error("Agent host changed");
  }
  if (existing) {
    const { ticket, target } = v3Response.body;
    const endpointMismatch = existing.welcome.endpointId !== target.endpointId;
    if (existing.welcome.nodeId !== target.nodeId || endpointMismatch) {
      throw new Error("Control host changed");
    }
    await existing.reauth(ticket);
    return existing;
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
  return connected.session;
}

// Profile discovery needs an agent Control grant even for the signed-in owner.
// Keep its short-lived ticket out of the regular owner session pool.
export const listChromeProfiles$ = command(
  async ({ get }, connectionId: string, signal: AbortSignal) => {
    const switches = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!switches[FeatureSwitchKey.OkouChromeExtension]) {
      return [];
    }
    const session = await acquireControlV3({
      api: get(apiClient$)(nodeTunnelContract),
      connectionId,
      started: monotonicNow(),
      owner: signal,
      existing: undefined,
      pureBrowserDialer: get(pureBrowserIrohDialer$),
      chromeProfiles: true,
    });
    if (signal.aborted) {
      cancel();
      signal.throwIfAborted();
    }

    // Discovery owns this session even while the profile stream is opening.
    function cancel() {
      session.close("Chrome profile discovery cancelled");
    }
    signal.addEventListener("abort", cancel, { once: true });
    return await readChromeProfiles(session, signal).finally(() => {
      signal.removeEventListener("abort", cancel);
      // A reset can reject a pending read with a transport error.
      signal.throwIfAborted();
      session.close("Chrome profile discovery finished");
    });
  },
);

function createControlAcquisition(dedicated: boolean) {
  return command(async ({ get }, connectionId: string, signal: AbortSignal) => {
    const started = monotonicNow();
    signal.throwIfAborted();
    const api = get(apiClient$)(nodeTunnelContract);
    const pureBrowserDialer = get(pureBrowserIrohDialer$);

    const pool = dedicated ? createControlPool(now) : get(controlPool$);
    const lease = await pool.acquire(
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
  });
}
function createControlAttempt(dedicated: boolean) {
  return command(
    async (
      { get },
      connection: string | { id: string; endpoint: string },
      signal: AbortSignal,
    ) => {
      const connectionId =
        typeof connection === "string" ? connection : connection.id;
      const expectedEndpoint =
        typeof connection === "string" ? undefined : connection.endpoint;
      const started = monotonicNow();
      signal.throwIfAborted();
      const api = get(apiClient$)(nodeTunnelContract);
      const pureBrowserDialer = get(pureBrowserIrohDialer$);

      const pool = dedicated ? createControlPool(now) : get(controlPool$);
      const result = await pool.tryAcquire(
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
            expectedEndpoint,
          });
        },
      );
      signal.throwIfAborted();
      return result;
    },
  );
}
export const acquireControl$ = createControlAcquisition(false);
export const tryAcquireControl$ = createControlAttempt(false);
export const tryAcquireDedicatedControl$ = createControlAttempt(true);

/** Sends one `svc:fs` GET and returns the decoded JSON body. */
export const requestNodeFs$ = command(
  async (
    { set },
    connectionId: string,
    path: string,
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<unknown>> => {
    // The folder picker consumes a typed outcome even for plain dial errors
    // (not just NodeTunnelError) and truncated or invalid JSON responses.
    const [control] = await Promise.allSettled([
      set(acquireControl$, connectionId, signal),
    ]);
    signal.throwIfAborted();
    if (control.status === "rejected") {
      throwIfAbort(control.reason);
      if (control.reason instanceof ControlRefused) {
        return {
          kind: "api-error",
          status: control.reason.response.status,
          code: control.reason.response.body.error.code,
        };
      }
      return { kind: "transport-error" };
    }
    const { session, release } = control.value;
    return await set(readNodeFs$, { session }, path, signal).finally(release);
  },
);

// Panels keep a dedicated connection across requests. Check its ticket
// before opening a new stream. A one-shot read has just acquired a ticket.
export interface NodeFsTunnel {
  readonly session: NodeTunnelSession;
  readonly ensureFresh?: () => Promise<void>;
}

const readNodeFs$ = command(
  async (
    _context,
    session: NodeFsTunnel,
    path: string,
    signal: AbortSignal,
  ): Promise<NodeTunnelOutcome<unknown>> => {
    const [fetched] = await Promise.allSettled([
      fetchNodeJson(session, path, signal),
    ]);
    signal.throwIfAborted();
    if (fetched.status === "rejected") {
      throwIfAbort(fetched.reason);
      return { kind: "transport-error" };
    }
    return fetched.value;
  },
);

export async function fetchNodeJson(
  tunnel: NodeFsTunnel,
  path: string,
  signal?: AbortSignal,
): Promise<NodeTunnelOutcome<unknown>> {
  if (tunnel.ensureFresh) {
    await tunnel.ensureFresh();
    signal?.throwIfAborted();
  }
  const response = await nodeTunnelFetch(tunnel.session, "svc:fs", {
    method: "GET",
    path,
    signal,
  });
  const body: unknown = await response.json();
  return response.status === 200
    ? { kind: "ok", value: body }
    : { kind: "node-error", status: response.status, code: errorCode(body) };
}

export function errorCode(body: unknown): string | undefined {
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
