import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { command } from "ccstate";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { orgSessionRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { clerk$ } from "../external/clerk";
import type { RouteEntry } from "../route-entry";
import {
  clearThreadRemoteAccessOverride$,
  listRemoteHostDefaults$,
  listThreadRemoteAccess$,
  setThreadRemoteAccessOverride$,
  updateRemoteHostDefault$,
} from "../services/chat-remote-access.service";
import { hasCurrentVncMembership } from "../services/vnc-owner-lifecycle.service";
import { remoteDeviceMode$ } from "../services/remote-device-access";

const unavailable = notFound("Remote access is not available");
const missingHost = notFound("Remote access host not found");
const missingThread = notFound("Chat thread not found");

const accessContext$ = command(({ get, set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const auth = get(organizationAuthContext$);
  return {
    auth,
    owner: { orgId: auth.orgId, userId: auth.userId },
  };
});

const listHostDefaults$ = command(async ({ get, set }, signal: AbortSignal) => {
  const context = set(accessContext$);
  const includeVnc = await hasCurrentVncMembership(
    get(clerk$),
    context.auth,
    signal,
  );
  const body = await set(listRemoteHostDefaults$, context.owner, includeVnc);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const updateHostDefault$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const context = set(accessContext$);
    if (await set(remoteDeviceMode$, context.owner, signal)) {
      return unavailable;
    }
    const params = get(
      pathParamsOf(chatRemoteAccessContract.updateHostDefault),
    );
    if (
      params.protocol === "vnc" &&
      !(await hasCurrentVncMembership(get(clerk$), context.auth, signal))
    ) {
      return unavailable;
    }
    const body = await get(
      bodyResultOf(chatRemoteAccessContract.updateHostDefault),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      updateRemoteHostDefault$,
      { ...context.owner, connectionId: params.connectionId },
      params.protocol,
      body.data.enabled,
    );
    signal.throwIfAborted();
    return result ? { status: 200 as const, body: result } : missingHost;
  },
);

const listThreadAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const context = set(accessContext$);
  const params = get(pathParamsOf(chatRemoteAccessContract.listThreadAccess));
  const includeVnc = await hasCurrentVncMembership(
    get(clerk$),
    context.auth,
    signal,
  );
  const result = await set(
    listThreadRemoteAccess$,
    { ...context.owner, chatThreadId: params.threadId },
    includeVnc,
  );
  signal.throwIfAborted();
  return result ? { status: 200 as const, body: result } : missingThread;
});

const setThreadOverride$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const context = set(accessContext$);
    if (await set(remoteDeviceMode$, context.owner, signal)) {
      return unavailable;
    }
    const params = get(
      pathParamsOf(chatRemoteAccessContract.setThreadOverride),
    );
    if (
      params.protocol === "vnc" &&
      !(await hasCurrentVncMembership(get(clerk$), context.auth, signal))
    ) {
      return unavailable;
    }
    const body = await get(
      bodyResultOf(chatRemoteAccessContract.setThreadOverride),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      setThreadRemoteAccessOverride$,
      {
        ...context.owner,
        chatThreadId: params.threadId,
        connectionId: params.connectionId,
      },
      params.protocol,
      body.data.enabled,
      signal,
    );
    signal.throwIfAborted();
    return result ? { status: 200 as const, body: result } : missingHost;
  },
);

const clearThreadOverride$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const context = set(accessContext$);
    if (await set(remoteDeviceMode$, context.owner, signal)) {
      return unavailable;
    }
    const params = get(
      pathParamsOf(chatRemoteAccessContract.clearThreadOverride),
    );
    if (
      params.protocol === "vnc" &&
      !(await hasCurrentVncMembership(get(clerk$), context.auth, signal))
    ) {
      return unavailable;
    }
    const result = await set(
      clearThreadRemoteAccessOverride$,
      {
        ...context.owner,
        chatThreadId: params.threadId,
        connectionId: params.connectionId,
      },
      params.protocol,
      signal,
    );
    signal.throwIfAborted();
    return result ? { status: 200 as const, body: result } : missingHost;
  },
);

export const chatRemoteAccessRoutes: readonly RouteEntry[] = [
  orgSessionRoute(chatRemoteAccessContract.listHostDefaults, listHostDefaults$),
  orgSessionRoute(
    chatRemoteAccessContract.updateHostDefault,
    updateHostDefault$,
  ),
  orgSessionRoute(chatRemoteAccessContract.listThreadAccess, listThreadAccess$),
  orgSessionRoute(
    chatRemoteAccessContract.setThreadOverride,
    setThreadOverride$,
  ),
  orgSessionRoute(
    chatRemoteAccessContract.clearThreadOverride,
    clearThreadOverride$,
  ),
];
