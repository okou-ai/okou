import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { iosLiveActivitiesContract } from "@okouai/api-contracts/contracts/ios-live-activities";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import {
  endIosLiveActivity$,
  registerIosLiveActivity$,
  scheduleIosLiveActivityUpdate$,
} from "../services/ios-live-activities.service";
import { isActiveNativePushSession$ } from "../services/native-push-session.service";
import type { RouteEntry } from "../route-entry";

function forbidden(message: string) {
  return {
    status: 403 as const,
    body: { error: { code: "FORBIDDEN", message } },
  };
}

const register$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "session" || !auth.sessionId || !auth.orgId) {
    return forbidden("An active app session is required");
  }
  const body = await get(bodyResultOf(iosLiveActivitiesContract.register));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const features = await set(
    loadUserFeatureSwitchContext$,
    auth.orgId,
    auth.userId,
    signal,
  );
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.IosLiveActivities, features)) {
    return forbidden("Live Activities are not available");
  }
  if (
    !(await set(
      isActiveNativePushSession$,
      { userId: auth.userId, sessionId: auth.sessionId, orgId: auth.orgId },
      signal,
    ))
  ) {
    return {
      status: 401 as const,
      body: {
        error: { code: "UNAUTHORIZED", message: "Session is no longer active" },
      },
    };
  }
  await set(
    registerIosLiveActivity$,
    {
      ...body.data,
      userId: auth.userId,
      orgId: auth.orgId,
      sessionId: auth.sessionId,
    },
    signal,
  );
  signal.throwIfAborted();
  // The chat may have moved on while the App started its activity.
  set(scheduleIosLiveActivityUpdate$, {
    userId: auth.userId,
    orgId: auth.orgId,
  });
  return { status: 200 as const, body: { success: true as const } };
});

const end$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "session" || !auth.sessionId) {
    return forbidden("An active app session is required");
  }
  const body = await get(bodyResultOf(iosLiveActivitiesContract.end));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  await set(endIosLiveActivity$, { ...body.data, userId: auth.userId }, signal);
  signal.throwIfAborted();
  return { status: 200 as const, body: { success: true as const } };
});

export const iosLiveActivitiesRoutes: readonly RouteEntry[] = [
  {
    route: iosLiveActivitiesContract.register,
    handler: authRoute({}, register$),
  },
  {
    route: iosLiveActivitiesContract.end,
    handler: authRoute({}, end$),
  },
];
