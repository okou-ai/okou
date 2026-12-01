import { command, computed } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";

import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";

import {
  chatConnectorAccess,
  connectorAccountAccessDefaults,
  connectorAccountPolicies,
  setChatConnectorCurrent$,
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

const defaultsScope$ = computed((get) => {
  return {
    ...get(owner$),
    target: get(queryOf(chatConnectorAccessContract.accountDefaults)),
  };
});
const defaults$ = connectorAccountAccessDefaults(defaultsScope$);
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
    const { connectionId } = get(
      pathParamsOf(chatConnectorAccessContract.updateAccountPolicy),
    );
    const result = await set(
      updateConnectorAccountPolicy$,
      { ...get(owner$), target: body.data.target },
      connectionId,
      body.data.policy,
      signal,
    );
    signal.throwIfAborted();
    return result ? { status: 200 as const, body: result } : missing;
  },
);
const defaultsHandler$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(defaults$);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});
const threadScope$ = computed((get) => {
  return {
    ...get(owner$),
    chatThreadId: get(pathParamsOf(chatConnectorAccessContract.getThread))
      .threadId,
    target: get(queryOf(chatConnectorAccessContract.getThread)),
  };
});
const threadAccess$ = chatConnectorAccess(threadScope$);
const threadHandler$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(threadAccess$);
  signal.throwIfAborted();
  return body ? { status: 200 as const, body } : missing;
});

const currentScope$ = computed(async (get) => {
  const body = await get(
    bodyResultOf(chatConnectorAccessContract.setThreadCurrent),
  );
  return body.ok
    ? {
        ...get(owner$),
        chatThreadId: get(
          pathParamsOf(chatConnectorAccessContract.setThreadCurrent),
        ).threadId,
        target: body.data.target,
      }
    : null;
});
const currentAccess$ = chatConnectorAccess(currentScope$);
const currentHandler$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(
    bodyResultOf(chatConnectorAccessContract.setThreadCurrent),
  );
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = {
    ...get(owner$),
    chatThreadId: get(
      pathParamsOf(chatConnectorAccessContract.setThreadCurrent),
    ).threadId,
    target: body.data.target,
  };
  const saved = await set(
    setChatConnectorCurrent$,
    owner,
    body.data.connectionId,
    signal,
  );
  const response = await get(currentAccess$);
  signal.throwIfAborted();
  if (!response) {
    return missing;
  }
  return saved
    ? { status: 200 as const, body: response }
    : badRequestMessage("Account is not allowed or available in this chat");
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
