import { command } from "ccstate";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";

import { requiredAuthContext$, setAuthContext$ } from "../auth/auth-context";
import { agentNodeChannels$ } from "../services/remote-device-sync";
import { setResHeader$ } from "../context/hono";
import {
  createOAuthChatRealtimeToken$,
  createPlatformRealtimeJwt,
  createPlatformRealtimeToken$,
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

const getInner$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = await set(requiredAuthContext$, {}, signal);
  signal.throwIfAborted();
  if ("status" in auth) {
    return unauthenticated;
  }

  set(setAuthContext$, auth);

  const channels = auth.orgId
    ? await set(
        agentNodeChannels$,
        { userId: auth.userId, orgId: auth.orgId },
        signal,
      )
    : [];
  signal.throwIfAborted();
  const token = await createPlatformRealtimeJwt(
    auth.userId,
    auth.orgId,
    signal,
    channels,
  );
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: { token },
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
      ? await set(
          createOAuthChatRealtimeToken$,
          auth.userId,
          auth.orgId,
          auth.expiresAt * 1000,
          signal,
        )
      : await set(
          createPlatformRealtimeToken$,
          auth.userId,
          auth.orgId,
          signal,
        );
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
