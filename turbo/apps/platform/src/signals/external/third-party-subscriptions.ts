import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/client/third-party-subscriptions";
import { command, computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { SubscriptionLinkingProvider } from "../okou-page/subscription-linking.ts";
import {
  invalidateUserModels$,
  invalidateSubscriptions$,
  subscriptionReload$,
} from "./user-models.ts";

export const reloadThirdPartySubscriptions$ = command(
  ({ set }, onlyProvider?: SubscriptionLinkingProvider) => {
    set(invalidateUserModels$);
    set(invalidateSubscriptions$, onlyProvider);
  },
);

export const thirdPartySubscriptions$ = computed(async (get) => {
  get(subscriptionReload$);
  const client = get(apiClient$)(thirdPartySubscriptionsMainContract);
  const result = await accept(client.list(), [200]);
  return result.body;
});
