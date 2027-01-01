import { personalModelProvidersMainContract } from "@okouai/api-contracts/client/personal-model-providers";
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
  const client = get(apiClient$)(personalModelProvidersMainContract);
  const result = await accept(client.list(), [200]);
  return { revision, subscriptions: result.body.modelProviders };
});
