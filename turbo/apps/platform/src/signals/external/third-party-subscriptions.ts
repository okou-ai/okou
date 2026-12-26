import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import { accountRequests$ } from "./account-reads.ts";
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

export const thirdPartySubscriptions$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(personalModelProviderAccountRevision$);
  return get(accountRequests$).subscriptions();
});
