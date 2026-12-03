import { command, state } from "ccstate";
import { object, string, uuid } from "zod";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  billingEntryAttribution$,
  readBillingReturnAttribution,
} from "../billing-attribution.ts";
import { sessionStorageSignals } from "../external/session-storage.ts";
import { pathname$, searchParams$ } from "../route.ts";
import { jsonParseOr } from "../utils.ts";

const snapshotSchema = object({
  attemptId: uuid(),
  owner: string(),
  path: string(),
  slideCount: string().nullable(),
});
const storage = sessionStorageSignals("presentation_checkout_return");

export const rememberPresentationCheckout$ = command(
  ({ get, set }, slideCount: string | null) => {
    const entry = get(billingEntryAttribution$);
    const owner = get(authenticatedSessionKey$);
    if (entry?.entry_point === "presentation_slide_count" && owner) {
      set(
        storage.set$,
        JSON.stringify({
          attemptId: entry.billing_attempt_id,
          owner,
          path: get(pathname$),
          slideCount,
        }),
      );
    }
  },
);

const checkoutReturn$ = state<ReturnType<typeof snapshotSchema.parse> | null>(
  null,
);

/** Billing can consume the return URL before the original composer mounts. */
export const capturePresentationCheckoutReturn$ = command(({ get, set }) => {
  const params = get(searchParams$);
  const entry = readBillingReturnAttribution(params);
  if (
    entry?.entry_point !== "presentation_slide_count" ||
    !params.has("billing")
  ) {
    return;
  }
  const snapshot = snapshotSchema.safeParse(
    jsonParseOr(set(storage.readFresh$) ?? "null", null),
  );
  if (
    snapshot.success &&
    snapshot.data.attemptId === entry.billing_attempt_id &&
    snapshot.data.owner === get(authenticatedSessionKey$) &&
    snapshot.data.path === get(pathname$)
  ) {
    set(storage.clear$);
    set(checkoutReturn$, snapshot.data);
  }
});

export const takePresentationCheckoutReturn$ = command(({ get, set }) => {
  set(capturePresentationCheckoutReturn$);
  const snapshot = get(checkoutReturn$);
  if (
    !snapshot ||
    snapshot.owner !== get(authenticatedSessionKey$) ||
    snapshot.path !== get(pathname$)
  ) {
    return undefined;
  }
  set(checkoutReturn$, null);
  return snapshot.slideCount;
});
