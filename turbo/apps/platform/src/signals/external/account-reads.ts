import { billingStatusContract } from "@okouai/api-contracts/client/billing";
import { builtinTemplatesContract } from "@okouai/api-contracts/client/builtin-templates";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import { modelsV2Contract } from "@okouai/api-contracts/client/models";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/client/third-party-subscriptions";
import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { sessionTokenExpired } from "../api-client-base.ts";

export async function loadUserModels(
  client: ApiClientFactory,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const result = await accept(
    client(modelsV2Contract).list({ fetchOptions: { signal } }),
    [200],
    signal,
  );
  signal.throwIfAborted();
  return result.body;
}

export function loadIndicators(client: ApiClientFactory, signal: AbortSignal) {
  signal.throwIfAborted();
  return client(chatThreadsContract).indicators({ fetchOptions: { signal } });
}

// Multiple pages can consume the same response. Bootstrap supplies the lifetime,
// while each resource's computed owns its cache and invalidation.
function accountRequests(client: ApiClientFactory, signal: AbortSignal) {
  return {
    async billingStatus() {
      signal.throwIfAborted();
      const result = await accept(
        client(billingStatusContract).get({ fetchOptions: { signal } }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return result.body;
    },
    async templates() {
      signal.throwIfAborted();
      const result = await accept(
        client(builtinTemplatesContract).get({ fetchOptions: { signal } }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return result.body;
    },
    models() {
      return loadUserModels(client, signal);
    },
    async subscriptions() {
      signal.throwIfAborted();
      const result = await accept(
        client(thirdPartySubscriptionsMainContract).list({
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return result.body;
    },
    // Only an expired session should subscribe to the next Clerk update.
    // A profile refresh must preserve successful reads and composer choices.
    async indicators(onExpired: () => void) {
      const result = await accept(
        loadIndicators(client, signal),
        [200],
        signal,
        {
          onUnauthorized(response) {
            if (sessionTokenExpired(response)) {
              onExpired();
            }
          },
        },
      );
      signal.throwIfAborted();
      return result.body;
    },
    async workflows(onExpired: () => void) {
      signal.throwIfAborted();
      const result = await accept(
        client(workflowsCollectionContract).composer({
          query: {},
          fetchOptions: { signal },
        }),
        [200],
        signal,
        {
          onUnauthorized(response) {
            if (sessionTokenExpired(response)) {
              onExpired();
            }
          },
        },
      );
      signal.throwIfAborted();
      return result.body;
    },
  };
}

const requests$ = state<ReturnType<typeof accountRequests> | null>(null);
export const setupAccountReads$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(requests$, accountRequests(get(apiClient$), signal));
  },
);
export const accountRequests$ = computed((get) => {
  const requests = get(requests$);
  if (!requests) {
    throw new Error("Account reads require application bootstrap");
  }
  return requests;
});
