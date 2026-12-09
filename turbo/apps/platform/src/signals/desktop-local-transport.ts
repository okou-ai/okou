import { workspacesContract } from "@okouai/api-contracts/client/workspaces";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import {
  workspaceFileSearchResponseSchema,
  type WorkspaceFileSearchResponse,
  type WorkspaceLocalConnection,
} from "@okouai/api-contracts/validators/workspaces";
import { command, computed, state } from "ccstate";
import { accept } from "../lib/accept.ts";
import { fetchResource } from "../lib/resource-fetch.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { rootVersion$ } from "./root-signal.ts";

const LOCAL_PROBE_TIMEOUT_MS = 150;
const LOCAL_REQUEST_TIMEOUT_MS = 3000;
const NEGATIVE_PROBE_TTL_MS = 15_000;

interface VerifiedLoopbackEndpoint {
  readonly hostId: string;
  readonly port: number;
  readonly token: string;
}

type ProbeCacheEntry =
  | { readonly status: "ready"; readonly endpoint: VerifiedLoopbackEndpoint }
  | { readonly status: "unavailable"; readonly expiresAt: number };

const probeCache$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return state<ReadonlyMap<string, ProbeCacheEntry>>(new Map());
});

export const invalidateLocalDesktopTransport$ = command(
  ({ get, set }, hostId?: string) => {
    const cache$ = get(probeCache$);
    if (!hostId) {
      set(cache$, new Map());
      return;
    }
    const next = new Map(get(cache$));
    next.delete(hostId);
    set(cache$, next);
  },
);

async function fetchLoopbackJson(
  url: string,
  token: string,
  timeoutMs: number,
  parentSignal: AbortSignal,
): Promise<{ readonly status: number; readonly body: unknown } | null> {
  if (parentSignal.aborted) {
    return null;
  }
  const requestSignal = AbortSignal.any([
    parentSignal,
    AbortSignal.timeout(timeoutMs),
  ]);

  const [fetched] = await Promise.allSettled([
    fetchResource(
      url,
      {
        method: "GET",
        mode: "cors",
        headers: {
          Authorization: `Bearer ${token}`,
        },
        targetAddressSpace: "loopback",
      },
      requestSignal,
    ),
  ]);
  parentSignal.throwIfAborted();
  if (fetched.status === "rejected") {
    return null;
  }
  const [parsed] = await Promise.allSettled([
    fetched.value.json() as Promise<unknown>,
  ]);
  parentSignal.throwIfAborted();
  return {
    status: fetched.value.status,
    body: parsed.status === "fulfilled" ? parsed.value : null,
  };
}

async function probeEndpoint(
  connection: WorkspaceLocalConnection,
  signal: AbortSignal,
): Promise<VerifiedLoopbackEndpoint | null> {
  const response = await fetchLoopbackJson(
    `http://127.0.0.1:${connection.localPort}/ping`,
    connection.localToken,
    LOCAL_PROBE_TIMEOUT_MS,
    signal,
  );
  if (
    !response ||
    response.status !== 200 ||
    typeof response.body !== "object" ||
    response.body === null ||
    !("hostId" in response.body) ||
    response.body.hostId !== connection.hostId
  ) {
    return null;
  }
  return {
    hostId: connection.hostId,
    port: connection.localPort,
    token: connection.localToken,
  };
}

/**
 * On-demand probe verifying whether the selected Desktop connection is running
 * on this exact machine. Never probes until the user invokes directory browse
 * or `@` file search.
 */
const resolveLocalEndpoint$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
  ): Promise<VerifiedLoopbackEndpoint | null> => {
    const cache$ = get(probeCache$);
    const cached = get(cache$).get(connectionId);
    if (cached?.status === "ready") {
      return cached.endpoint;
    }
    if (cached?.status === "unavailable" && now() < cached.expiresAt) {
      return null;
    }

    const response = await accept(
      get(apiClient$)(workspacesContract).localConnections({
        fetchOptions: { signal },
      }),
      [200, 401, 403],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();

    const candidate =
      response.status === 200
        ? response.body.connections.find((item) => {
            return item.hostId === connectionId;
          })
        : undefined;
    if (!candidate) {
      const next = new Map(get(cache$));
      next.set(connectionId, {
        status: "unavailable",
        expiresAt: now() + NEGATIVE_PROBE_TTL_MS,
      });
      set(cache$, next);
      return null;
    }

    const verified = await probeEndpoint(candidate, signal);
    signal.throwIfAborted();
    const next = new Map(get(cache$));
    if (verified) {
      next.set(connectionId, { status: "ready", endpoint: verified });
    } else {
      next.set(connectionId, {
        status: "unavailable",
        expiresAt: now() + NEGATIVE_PROBE_TTL_MS,
      });
    }
    set(cache$, next);
    return verified;
  },
);

export const browseLocalDirectories$ = command(
  async (
    { set },
    connectionId: string,
    path: string | null,
    signal: AbortSignal,
  ): Promise<WorkspaceDirectoryListing | null> => {
    const endpoint = await set(resolveLocalEndpoint$, connectionId, signal);
    signal.throwIfAborted();
    if (!endpoint) {
      return null;
    }
    const query = path ? `?path=${encodeURIComponent(path)}` : "";
    const response = await fetchLoopbackJson(
      `http://127.0.0.1:${endpoint.port}/directories${query}`,
      endpoint.token,
      LOCAL_REQUEST_TIMEOUT_MS,
      signal,
    );
    signal.throwIfAborted();
    if (!response) {
      set(invalidateLocalDesktopTransport$, connectionId);
      return null;
    }
    if (response.status !== 200) {
      if (response.status === 401) {
        set(invalidateLocalDesktopTransport$, connectionId);
      }
      return null;
    }
    const parsed = workspaceDirectoryListingSchema.safeParse(response.body);
    return parsed.success ? parsed.data : null;
  },
);

export const searchLocalWorkspaceFiles$ = command(
  async (
    { set },
    params: {
      readonly connectionId: string;
      readonly workspaceId: string;
      readonly query: string;
      readonly limit?: number;
    },
    signal: AbortSignal,
  ): Promise<WorkspaceFileSearchResponse | null> => {
    const endpoint = await set(
      resolveLocalEndpoint$,
      params.connectionId,
      signal,
    );
    signal.throwIfAborted();
    if (!endpoint) {
      return null;
    }
    const searchParams = new URLSearchParams({
      workspaceId: params.workspaceId,
      q: params.query,
      limit: String(params.limit ?? 30),
    });
    const response = await fetchLoopbackJson(
      `http://127.0.0.1:${endpoint.port}/files/search?${searchParams.toString()}`,
      endpoint.token,
      LOCAL_REQUEST_TIMEOUT_MS,
      signal,
    );
    signal.throwIfAborted();
    if (!response) {
      set(invalidateLocalDesktopTransport$, params.connectionId);
      return null;
    }
    if (response.status !== 200) {
      if (response.status === 401) {
        set(invalidateLocalDesktopTransport$, params.connectionId);
      }
      return null;
    }
    const parsed = workspaceFileSearchResponseSchema.safeParse(response.body);
    return parsed.success ? parsed.data : null;
  },
);
