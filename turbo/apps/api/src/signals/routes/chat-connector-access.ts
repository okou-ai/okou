import { checkReverification$ } from "../auth/reverification";
import { command, computed } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { publishConnectorAccountAccessChangedSafely$ } from "../external/realtime";
import type { RouteEntry } from "../route-entry";

import {
  connectorAccountPolicies,
  updateConnectorAccountPolicy$,
} from "../services/chat-connector-access.service";

const ownerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;
const missing = notFound("Chat or connector account not found");
const owner$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return { orgId: auth.orgId, userId: auth.userId };
});

const policies$ = connectorAccountPolicies(
  computed((get) => {
    return {
      ...get(owner$),
      target: get(queryOf(chatConnectorAccessContract.accountPolicies)),
    };
  }),
);
const readPoliciesHandler$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const body = await get(policies$);
    signal.throwIfAborted();
    return { status: 200 as const, body };
  },
);

const updatePolicyHandler$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const body = await get(
      bodyResultOf(chatConnectorAccessContract.updateAccountPolicy),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (body.data.policy !== "deny") {
      const denied = await set(checkReverification$, "accountAccess");
      signal.throwIfAborted();
      if (denied) {
        return denied;
      }
    }
    const { connectionId } = get(
      pathParamsOf(chatConnectorAccessContract.updateAccountPolicy),
    );
    const owner = get(owner$);
    const result = await set(
      updateConnectorAccountPolicy$,
      { ...owner, target: body.data.target },
      connectionId,
      body.data.policy,
      signal,
    );
    signal.throwIfAborted();
    if (result) {
      await set(publishConnectorAccountAccessChangedSafely$, owner);
      signal.throwIfAborted();
    }
    return result ? { status: 200 as const, body: result } : missing;
  },
);
export const chatConnectorAccessRoutes: readonly RouteEntry[] = [
  {
    route: chatConnectorAccessContract.accountPolicies,
    handler: authRoute(ownerAuth, readPoliciesHandler$),
  },
  {
    route: chatConnectorAccessContract.updateAccountPolicy,
    handler: authRoute(ownerAuth, updatePolicyHandler$),
  },
];
