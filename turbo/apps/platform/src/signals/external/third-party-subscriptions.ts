import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/client/third-party-subscriptions";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  invalidateUserModels$,
  runModelsPushRevision$,
} from "./user-models.ts";

const internalReloadThirdPartySubscriptions$ = state(0);

/** Account reads outside the shared list share its mutation and realtime invalidations. */
export const personalModelProviderAccountRevision$ = computed((get) => {
  return (
    get(internalReloadThirdPartySubscriptions$) + get(runModelsPushRevision$)
  );
});

export const reloadThirdPartySubscriptions$ = command(({ set }) => {
  set(invalidateUserModels$);
  set(internalReloadThirdPartySubscriptions$, (value) => {
    return value + 1;
  });
});

export const thirdPartySubscriptions$ = computed(async (get) => {
  get(personalModelProviderAccountRevision$);
  const createClient = get(apiClient$);
  const client = createClient(thirdPartySubscriptionsMainContract);
  const result = await accept(client.list(), [200]);
  return result.body;
});
