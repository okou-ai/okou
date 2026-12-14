import { command, computed } from "ccstate";
import { billingAutoRechargeContract } from "@okouai/api-contracts/contracts/billing";

import { badRequestMessage } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import {
  autoRechargeConfig,
  updateAutoRechargeConfig$,
} from "../services/billing.service";
import { triggerAutoRecharge$ } from "../services/credit-recharge.service";
import type { RouteEntry } from "../route-entry";
import { billingAdminRequired } from "./billing-clerk-rate-limit";

const adminRequired = billingAdminRequired(
  "Only org admins can update auto-recharge settings",
);

const getAutoRechargeInner$ = computed(async (get): Promise<unknown> => {
  const auth = get(organizationAuthContext$);
  const body = await get(autoRechargeConfig(auth.orgId));
  return {
    status: 200 as const,
    body,
  };
});

const updateAutoRechargeInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }

    const bodyResult = await get(
      bodyResultOf(billingAutoRechargeContract.update),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const result = await set(
      updateAutoRechargeConfig$,
      {
        orgId: auth.orgId,
        enabled: bodyResult.data.enabled,
        threshold: bodyResult.data.threshold,
        amount: bodyResult.data.amount,
      },
      signal,
    );
    signal.throwIfAborted();

    if (!result.ok) {
      return badRequestMessage(result.error);
    }

    if (bodyResult.data.enabled) {
      await set(triggerAutoRecharge$, auth.orgId, signal);
      signal.throwIfAborted();
    }

    const config = await get(autoRechargeConfig(auth.orgId));
    signal.throwIfAborted();
    return { status: 200 as const, body: config };
  },
);

export const billingAutoRechargeRoutes: readonly RouteEntry[] = [
  {
    route: billingAutoRechargeContract.get,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      getAutoRechargeInner$,
    ),
  },
  {
    route: billingAutoRechargeContract.update,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      updateAutoRechargeInner$,
    ),
  },
];
