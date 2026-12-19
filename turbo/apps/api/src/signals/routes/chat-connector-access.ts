import { checkReverification$ } from "../auth/reverification";
import { command, computed } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { publishConnectorAccountAccessChangedSafely } from "../external/realtime";
import type { RouteEntry } from "../route-entry";

import {
  connectorAccountPolicies,
  grantMemberConnectorAccount$,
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

const approveAccountHandler$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const route = chatConnectorAccessContract.approveAccount;
    const body = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const owner = get(owner$);
    const result = await set(
      grantMemberConnectorAccount$,
      { ...owner, target: body.data.target },
      get(pathParamsOf(route)).connectionId,
      body.data.expiresIn ?? "1h",
      signal,
    );
    signal.throwIfAborted();
    if (result) {
      await publishConnectorAccountAccessChangedSafely(owner.userId);
      signal.throwIfAborted();
    }
    return result ? { status: 200 as const, body: result } : missing;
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
      await publishConnectorAccountAccessChangedSafely(owner.userId);
      signal.throwIfAborted();
    }
    return result ? { status: 200 as const, body: result } : missing;
  },
);
// The frozen iOS build still decodes this inventory. Current clients use member policies.
const defaultsHandler$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return { status: 200 as const, body: [] };
});
// Surface: old web/app -> API. Keep the response shape for frozen iOS 0.73.0 (252) builds.
// Remove once a replacement iOS build is live and the iOS client floor excludes 0.73.0 (#50170, #56017).
const threadHandler$ = command(({ get, set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: {
      target: get(queryOf(chatConnectorAccessContract.getThread)),
      accounts: [],
      currentConnectionId: null,
      available: false,
    },
  };
});

// Keep the response shape for older iOS clients that can still call this route.
// Remove after a replacement iOS build is live and the client floor excludes those callers (#50170).
const currentHandler$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(
    bodyResultOf(chatConnectorAccessContract.setThreadCurrent),
  );
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return {
    status: 200 as const,
    body: {
      target: body.data.target,
      accounts: [],
      currentConnectionId: null,
      available: false,
    },
  };
});

// Installed clients may still send these requests. A Chat-scoped write must
// never change a member policy. Remove these responses with the old clients (#50170).
const retiredAccessWrite$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return notFound(
    "Connector account access is now managed across your chats. Refresh Okou to review the new settings.",
  );
});

export const chatConnectorAccessRoutes: readonly RouteEntry[] = [
  {
    route: chatConnectorAccessContract.approveAccount,
    handler: authRoute(
      { ...ownerAuth, reverify: "accountAccess" },
      approveAccountHandler$,
    ),
  },
  {
    route: chatConnectorAccessContract.accountPolicies,
    handler: authRoute(ownerAuth, readPoliciesHandler$),
  },
  {
    route: chatConnectorAccessContract.updateAccountPolicy,
    handler: authRoute(ownerAuth, updatePolicyHandler$),
  },
  {
    route: chatConnectorAccessContract.accountDefaults,
    handler: authRoute(ownerAuth, defaultsHandler$),
  },
  {
    route: chatConnectorAccessContract.updateAccountDefault,
    handler: authRoute(ownerAuth, retiredAccessWrite$),
  },
  {
    route: chatConnectorAccessContract.getThread,
    handler: authRoute(ownerAuth, threadHandler$),
  },
  {
    route: chatConnectorAccessContract.setThreadOverride,
    handler: authRoute(ownerAuth, retiredAccessWrite$),
  },
  {
    route: chatConnectorAccessContract.setThreadCurrent,
    handler: authRoute(ownerAuth, currentHandler$),
  },
];
