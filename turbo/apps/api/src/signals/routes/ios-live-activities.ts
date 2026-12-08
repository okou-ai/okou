import { command } from "ccstate";
import { iosLiveActivitiesContract } from "@okouai/api-contracts/contracts/ios-live-activities";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";

function forbidden(message: string) {
  return {
    status: 403 as const,
    body: { error: { code: "FORBIDDEN", message } },
  };
}

// Compatibility stubs for installed iOS builds while /api/ios-live-activities
// stays in the iOS contract inventory. Register returns 403 so clients end any
// local activity immediately; end acknowledges without touching the database.
const register$ = command(async ({ get }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "session" || !auth.sessionId || !auth.orgId) {
    return forbidden("An active app session is required");
  }
  const body = await get(bodyResultOf(iosLiveActivitiesContract.register));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return forbidden("Live Activities are not available");
});

const end$ = command(async ({ get }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "session" || !auth.sessionId) {
    return forbidden("An active app session is required");
  }
  const body = await get(bodyResultOf(iosLiveActivitiesContract.end));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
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
