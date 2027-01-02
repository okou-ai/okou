/**
 * Type-safe API client for Platform → Okou API calls.
 *
 * Replaces raw fetch$ usage with typed tRPC-backed clients that provide
 * compile-time type checking for request/response shapes.
 */
import { computed } from "ccstate";
import { artifactSyncContract } from "@okouai/api-contracts/client/artifact-sync";
import {
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/client/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/client/composer-draft";
import { modelControlsContract } from "@okouai/api-contracts/client/model-controls";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import { pushSubscriptionsContract } from "@okouai/api-contracts/client/push-subscriptions";
import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import type {
  ClientRoute,
  ClientRouter,
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { getCapturedPreviewBypassForTarget } from "../lib/preview-bypass-cookie.ts";
import { resolveApiBase } from "./api-base.ts";
import { throwIfAbort } from "./utils.ts";
import {
  createAuthedContractClient,
  createExpiryReports,
  type RequestAuth,
} from "./api-client-base.ts";
import { authenticatedSessionKey, clerk$ } from "./auth.ts";
import { sessionTokenReader$ } from "./clerk-token.ts";

/**
 * Type alias for the factory function returned by `get(apiClient$)`.
 * Useful for shared helper functions that accept the client factory
 * as a parameter (e.g. `createThread`).
 */
export type ApiClientFactory = <T extends ClientRouter>(
  contract: T,
  options?: ApiClientOptions,
) => InitClientReturn<T, InitClientArgs>;

interface ApiClientOptions {
  /** A prefetched response can belong to the member active at navigation time. */
  readonly acceptBootstrap?: (body: unknown) => boolean;
  /** Pin an exchange to its freshly activated session, or make it unauthenticated. */
  readonly getToken?: (signal?: AbortSignal) => Promise<string | null>;
  /** Only a custom provider pinned to the active member can opt into refresh. */
  readonly refreshToken?: (owner: string) => Promise<string | null>;
  /** Capture request auth state before a token read and validate it afterwards. */
  readonly getTokenGuard?: () => () => void;
}

// Match exact contract operations, including the cursor-only POST for event
// catch-up. A new route (even a GET) must be reviewed before it can be replayed.
const recoverableQueries: readonly ClientRoute[] = Object.freeze([
  chatThreadsContract.indicators,
  workflowsCollectionContract.composer,
  modelControlsContract.models,
]);
const recoverableRequests: readonly ClientRoute[] = Object.freeze([
  artifactSyncContract.read,
  chatThreadsContract.snapshot,
  chatThreadsContract.events,
  chatThreadEventsContract.rows,
  chatThreadEventsContract.snapshot,
  chatThreadEventsContract.catchUp,
  projectsContract.snapshot,
  projectsContract.events,
  workflowsCollectionContract.recent,
  chatThreadDraftContract.get,
  composerDraftContract.get,
  // Registration upserts the same endpoint for the same session owner.
  pushSubscriptionsContract.register,
]);

function createRequestAuth(
  clerkPromise: ReturnType<typeof clerk$.read>,
  readToken: ReturnType<typeof sessionTokenReader$.read>,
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
    const owner = authenticatedSessionKey(clerk);
    const readCurrentToken = () => {
      return options?.getToken
        ? options.getToken(signal)
        : readToken(clerk, signal);
    };
    const token = await readCurrentToken();
    if (!owner || !token) {
      return { token };
    }
    if (!canRecover) {
      return { token, owner };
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
      owner,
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
            return await readToken(clerk, signal, {
              organizationId: clerk.organization?.id,
              refreshOwner: owner,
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
  const clerk = get(clerk$);
  const readToken = get(sessionTokenReader$);
  const trackExpiry = createExpiryReports();
  return <T extends ClientRouter>(contract: T, options?: ApiClientOptions) => {
    const apiBaseUrl = resolveApiBase();
    return createAuthedContractClient(contract, {
      trackExpiry,
      recoverableRequests,
      recoverableQueries,
      getAuth: createRequestAuth(clerk, readToken, options),
      getTokenGuard: options?.getTokenGuard,
      acceptBootstrap: options?.acceptBootstrap,
      baseUrl: apiBaseUrl,
      clientVersion: __OKOU_APP_VERSION__,
      resolvePath: (path) => {
        const url = new URL(path, apiBaseUrl);
        return `${apiBaseUrl}${url.pathname}${url.search}${url.hash}`;
      },
      getVercelProtectionBypass: () => {
        return getCapturedPreviewBypassForTarget(apiBaseUrl) ?? undefined;
      },
    });
  };
});
