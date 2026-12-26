/**
 * Type-safe API client for Platform → Okou API calls.
 *
 * Replaces raw fetch$ usage with typed tRPC-backed clients that provide
 * compile-time type checking for request/response shapes.
 */
import { command, computed, state } from "ccstate";
import {
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/client/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/client/composer-draft";
import { modelsV2Contract } from "@okouai/api-contracts/client/models";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import type {
  ClientRoute,
  ClientRouter,
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { getCapturedPreviewBypassForTarget } from "../lib/preview-bypass-cookie.ts";
import { resolveApiBaseForTarget } from "./api-base.ts";
import { throwIfAbort } from "./utils.ts";
import {
  createAuthedContractClient,
  type RequestAuth,
} from "./api-client-base.ts";
import { authenticatedSessionKey, clerk$ } from "./auth.ts";
import { createSessionTokenRefresh, readClerkToken } from "./clerk-token.ts";

export type ContractClient<T extends ClientRouter> = InitClientReturn<
  T,
  InitClientArgs
>;

/**
 * Type alias for the factory function returned by `get(apiClient$)`.
 * Useful for shared helper functions that accept the client factory
 * as a parameter (e.g. `createThread`).
 */
export type ApiClientFactory = <T extends ClientRouter>(
  contract: T,
  options?: ApiClientOptions,
) => InitClientReturn<T, InitClientArgs>;

export interface ApiClientOptions {
  readonly apiBase?: "api";
  /** Pin an exchange to its freshly activated session, or make it unauthenticated. */
  readonly getToken?: (signal?: AbortSignal) => Promise<string | null>;
  /** Only a custom provider pinned to the active member can opt into refresh. */
  readonly refreshToken?: (owner: string) => Promise<string | null>;
  /** Capture request auth state before a token read and validate it afterwards. */
  readonly getTokenGuard?: () => () => void;
}

// Match exact contract operations, including the cursor-only POST for event
// catch-up. A new route (even a GET) must be reviewed before it can be replayed.
const recoverableReads: readonly ClientRoute[] = Object.freeze([
  chatThreadsContract.indicators,
  chatThreadsContract.snapshot,
  chatThreadsContract.events,
  chatThreadEventsContract.rows,
  chatThreadEventsContract.snapshot,
  chatThreadEventsContract.catchUp,
  projectsContract.snapshot,
  projectsContract.events,
  workflowsCollectionContract.composer,
  workflowsCollectionContract.recent,
  chatThreadDraftContract.get,
  composerDraftContract.get,
  modelsV2Contract.list,
]);

function createRequestAuth(
  clerkPromise: ReturnType<typeof clerk$.read>,
  forceRefresh: ReturnType<typeof createSessionTokenRefresh>,
  options?: ApiClientOptions,
) {
  return async (
    canRecover: boolean,
    signal?: AbortSignal,
  ): Promise<RequestAuth> => {
    if (options?.getToken && !options.refreshToken) {
      return { token: await options.getToken(signal) };
    }
    const clerk = await clerkPromise;
    signal?.throwIfAborted();
    const owner = canRecover ? authenticatedSessionKey(clerk) : null;
    const readCurrentToken = () => {
      return options?.getToken
        ? options.getToken(signal)
        : readClerkToken(clerk, signal);
    };
    const token = await readCurrentToken();
    if (!owner || !token) {
      return { token };
    }
    const validate = () => {
      signal?.throwIfAborted();
      if (authenticatedSessionKey(clerk) !== owner) {
        throw new DOMException("Authenticated session changed", "AbortError");
      }
    };
    validate();
    return {
      token,
      recovery: {
        validate,
        async refresh() {
          // Clerk often rotates the token while the browser is waiting.
          const read = async () => {
            const current = await readCurrentToken();
            validate();
            if (current !== token) {
              return current;
            }
            if (options?.refreshToken) {
              return await options.refreshToken(owner);
            }
            return await forceRefresh(owner, () => {
              return readClerkToken(clerk, undefined, { skipCache: true });
            });
          };
          // Recovery is optional only after an explicit expired-token 401.
          // Preserve that denial if Clerk is offline, never after cancellation.
          const [recovery] = await Promise.allSettled([read()]);
          validate();
          if (recovery.status === "rejected") {
            throwIfAbort(recovery.reason);
            return null;
          }
          return recovery.value;
        },
      },
    };
  };
}

function createApiClient(clerk: ReturnType<typeof clerk$.read>) {
  const forceRefresh = createSessionTokenRefresh();
  return <T extends ClientRouter>(
    contract: T,
    options?: ApiClientOptions,
    signal?: AbortSignal,
  ) => {
    const apiBaseUrl = resolveApiBaseForTarget(options?.apiBase ?? "api");
    return createAuthedContractClient(
      contract,
      {
        recoverableReads,
        getAuth: createRequestAuth(clerk, forceRefresh, options),
        getTokenGuard: options?.getTokenGuard,
        baseUrl: apiBaseUrl,
        clientVersion: __OKOU_APP_VERSION__,
        resolvePath: (path) => {
          const url = new URL(path, apiBaseUrl);
          return `${apiBaseUrl}${url.pathname}${url.search}${url.hash}`;
        },
        getVercelProtectionBypass: () => {
          return getCapturedPreviewBypassForTarget(apiBaseUrl) ?? undefined;
        },
      },
      signal,
    );
  };
}

/**
 * Factory signal for creating typed tRPC-backed clients.
 *
 * Returns a function that accepts any tRPC-backed contract and returns
 * a fully configured client with auth token injection and base URL
 * resolution.
 *
 * @example
 * ```ts
 * const createClient = get(apiClient$);
 * const client = createClient(chatThreadByIdContract);
 * const result = await client.get({ params: { id: threadId } });
 * if (result.status === 200) {
 *   console.log(result.body.title);
 * }
 * ```
 */
export const apiClient$ = computed((get) => {
  return createApiClient(get(clerk$));
});

// App-wide reads share the transport until the application exits. Panel and
// action commands pass their own, shorter lifetime at the call site.
const appClient$ = state<ApiClientFactory | null>(null);
export const setupAppApiClient$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const client = get(apiClient$);
    const appClient: ApiClientFactory = (contract, options) => {
      return client(contract, options, signal);
    };
    set(appClient$, () => {
      return appClient;
    });
  },
);
export const appApiClient$ = computed((get) => {
  const client = get(appClient$);
  if (!client) {
    throw new Error("App client requires application bootstrap");
  }
  return client;
});
