import { command } from "ccstate";
import { billingRestoreContract } from "@okouai/api-contracts/contracts/billing";

import { env } from "../../lib/env";
import { billingRedirectAllowed } from "../../lib/billing-redirect";
import { badRequestMessage, conflict } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { bodyResultOf } from "../context/request";
import { restoreSubscription$ } from "../services/billing-restore.service";
import type { RouteEntry } from "../route-entry";
import { stripeBillingAdminRoute } from "./billing-clerk-rate-limit";

const restoreAuthed$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(bodyResultOf(billingRestoreContract.create));
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const returnUrl = bodyResult.data.returnUrl ?? env("APP_URL");
  if (!billingRedirectAllowed(returnUrl)) {
    return badRequestMessage("returnUrl must match the platform origin");
  }

  const result = await set(
    restoreSubscription$,
    { orgId: auth.orgId, returnUrl },
    signal,
  );
  signal.throwIfAborted();

  if (!result.ok) {
    if (result.reason === "billing_changed") {
      return conflict("Billing changed while restoring; refresh and try again");
    }
    if (result.reason === "no_subscription") {
      return conflict("Org has no active subscription");
    }
    return conflict("Subscription has no scheduled billing change");
  }

  return {
    status: 200 as const,
    body:
      result.status === "restored"
        ? { status: "restored" as const }
        : {
            status: "payment_method_required" as const,
            checkoutUrl: result.checkoutUrl,
          },
  };
});

export const billingRestoreRoutes: readonly RouteEntry[] = [
  {
    route: billingRestoreContract.create,
    handler: stripeBillingAdminRoute(restoreAuthed$),
  },
];
