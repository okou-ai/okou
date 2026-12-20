/**
 * Type-safe API client for Platform → Okou API calls.
 *
 * Replaces raw fetch$ usage with typed tRPC-backed clients that provide
 * compile-time type checking for request/response shapes.
 */
import { command, computed, state } from "ccstate";
import { featureSwitchesContract } from "@okouai/api-contracts/client/feature-switches";
import type {
  ClientRouter,
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { getCapturedPreviewBypassForTarget } from "../lib/preview-bypass-cookie.ts";
import { resolveApiBaseForTarget } from "./api-base.ts";
import {
  createAuthedContractClient,
  type AuthTokenProvider,
} from "./api-client-base.ts";
import { clerk$ } from "./auth.ts";
import { readClerkToken } from "./clerk-token.ts";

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
  readonly getToken?: AuthTokenProvider;
  /** Capture request auth state before a token read and validate it afterwards. */
  readonly getTokenGuard?: () => () => void;
}

function createClerkTokenProvider(
  clerk: Promise<Parameters<typeof readClerkToken>[0]>,
): AuthTokenProvider {
  return async (requestSignal) => {
    const resolvedClerk = await clerk;
    requestSignal?.throwIfAborted();
    return await readClerkToken(resolvedClerk, requestSignal);
  };
}

function createApiClientFactory(
  getToken: AuthTokenProvider,
  useCloudflare: boolean,
): ApiClientFactory {
  return <T extends ClientRouter>(contract: T, options?: ApiClientOptions) => {
    const apiBaseUrl = resolveApiBaseForTarget(options?.apiBase ?? "api");
    return createAuthedContractClient(contract, {
      getToken: options?.getToken ?? getToken,
      getTokenGuard: options?.getTokenGuard,
      baseUrl: apiBaseUrl,
      clientVersion: __OKOU_APP_VERSION__,
      useCloudflare,
      resolvePath: (path) => {
        const url = new URL(path, apiBaseUrl);
        return `${apiBaseUrl}${url.pathname}${url.search}${url.hash}`;
      },
      getVercelProtectionBypass: () => {
        return getCapturedPreviewBypassForTarget(apiBaseUrl) ?? undefined;
      },
    });
  };
}

// Keep bootstrap, update and reset independent of the route they control.
export const featureSwitchClient$ = computed((get) => {
  const getToken = createClerkTokenProvider(get(clerk$));
  return createApiClientFactory(getToken, false)(featureSwitchesContract);
});

const cloudflareApi$ = state(false);

export const setCloudflareApi$ = command(({ set }, enabled: boolean) => {
  set(cloudflareApi$, enabled);
});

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
  const getToken = createClerkTokenProvider(get(clerk$));
  return createApiClientFactory(getToken, get(cloudflareApi$));
});
