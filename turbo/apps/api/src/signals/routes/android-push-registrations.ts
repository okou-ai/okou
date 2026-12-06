import { command } from "ccstate";
import { androidPushRegistrationsContract } from "@okouai/api-contracts/contracts/android-push-registrations";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { updateAndroidPushRegistration$ } from "../services/android-push-registrations.service";
import { isActiveNativePushSession$ } from "../services/native-push-session.service";
import type { RouteEntry } from "../route-entry";

function updateRegistration(enabled: boolean) {
  const body$ = bodyResultOf(
    enabled
      ? androidPushRegistrationsContract.register
      : androidPushRegistrationsContract.unregister,
  );
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    if (auth.tokenType !== "session" || !auth.sessionId) {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "FORBIDDEN",
            message: "An active app session is required",
          },
        },
      };
    }
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (
      enabled &&
      !(await set(
        isActiveNativePushSession$,
        { userId: auth.userId, sessionId: auth.sessionId },
        signal,
      ))
    ) {
      return {
        status: 401 as const,
        body: {
          error: {
            code: "UNAUTHORIZED",
            message: "Session is no longer active",
          },
        },
      };
    }
    const updated = await set(
      updateAndroidPushRegistration$,
      {
        ...body.data,
        fcmToken: "fcmToken" in body.data ? body.data.fcmToken : "",
        applicationId:
          "applicationId" in body.data
            ? body.data.applicationId
            : "ai.okou.android",
        userId: auth.userId,
        sessionId: auth.sessionId,
        enabled,
      },
      signal,
    );
    signal.throwIfAborted();
    return updated
      ? { status: 204 as const, body: undefined }
      : {
          status: 409 as const,
          body: {
            error: {
              code: "CONFLICT",
              message: "A newer installation binding already exists",
            },
          },
        };
  });
}

export const androidPushRegistrationsRoutes: readonly RouteEntry[] = [
  {
    route: androidPushRegistrationsContract.register,
    handler: authRoute({ accept: ["session"] }, updateRegistration(true)),
  },
  {
    route: androidPushRegistrationsContract.unregister,
    handler: authRoute({ accept: ["session"] }, updateRegistration(false)),
  },
];
