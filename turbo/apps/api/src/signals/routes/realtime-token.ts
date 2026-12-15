import { nodeTrickleIceEnabled$ } from "../services/remote-service-feature";
import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";

import { requiredAuthContext$, setAuthContext$ } from "../auth/auth-context";
import { setResHeader$ } from "../context/hono";
import {
  createOAuthChatRealtimeToken,
  createPlatformRealtimeJwt,
  createPlatformRealtimeToken,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";

const unauthenticated = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Authentication required",
      code: "UNAUTHORIZED",
    }),
  }),
});

const getInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = await set(requiredAuthContext$, {}, signal);
  signal.throwIfAborted();
  if ("status" in auth) {
    return unauthenticated;
  }

  set(setAuthContext$, auth);

  const rtcSession =
    auth.orgId && (await get(nodeTrickleIceEnabled$))
      ? randomUUID()
      : undefined;
  const token = await createPlatformRealtimeJwt(
    auth.userId,
    auth.orgId,
    rtcSession,
    signal,
  );
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: { token, ...(rtcSession ? { rtcSession } : {}) },
  };
});

const createInner$ = command(async ({ set }, signal: AbortSignal) => {
  const auth = await set(
    requiredAuthContext$,
    { oauthScope: "okou:chat:read" },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in auth) {
    return unauthenticated;
  }

  set(setAuthContext$, auth);

  const token =
    auth.tokenType === "oauth"
      ? await createOAuthChatRealtimeToken(
          auth.userId,
          auth.orgId,
          auth.expiresAt * 1000,
          signal,
        )
      : await createPlatformRealtimeToken(auth.userId, auth.orgId, signal);
  signal.throwIfAborted();
  if (token === null) {
    return unauthenticated;
  }

  return { status: 200 as const, body: token };
});

export const realtimeTokenRoutes: readonly RouteEntry[] = [
  {
    route: platformRealtimeTokenContract.get,
    handler: getInner$,
  },
  {
    route: platformRealtimeTokenContract.create,
    handler: createInner$,
  },
];
