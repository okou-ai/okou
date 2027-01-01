import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/client/third-party-subscriptions";
import { command, computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  invalidateUserModels$,
  invalidateSubscriptions$,
  subscriptionReload$,
} from "./user-models.ts";

export const reloadThirdPartySubscriptions$ = command(({ set }) => {
  set(invalidateUserModels$);
  set(invalidateSubscriptions$);
});

export const thirdPartySubscriptions$ = computed(async (get) => {
  const revision = get(subscriptionReload$);
  const client = get(apiClient$)(thirdPartySubscriptionsMainContract);
  const result = await accept(client.list(), [200]);
  const { subscriptions, grokAccounts = [] } = result.body;
  return { revision, subscriptions, grokAccounts };
});
