import { command, computed } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import { accountRequests$ } from "./account-reads.ts";
import {
  invalidateUserModels$,
  invalidateProviderAccounts$,
  personalModelProviderAccountRevision$,
} from "./user-models.ts";

export { personalModelProviderAccountRevision$ };

export const reloadThirdPartySubscriptions$ = command(({ set }) => {
  set(invalidateUserModels$);
  set(invalidateProviderAccounts$);
});

export const thirdPartySubscriptions$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(personalModelProviderAccountRevision$);
  return get(accountRequests$).subscriptions();
});
