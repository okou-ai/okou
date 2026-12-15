import { androidPushRegistrationsContract } from "@okouai/api-contracts/contracts/android-push-registrations";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { updateAndroidPushRegistration$ } from "../services/android-push-registrations.service";
import { createNativePushRegistrationHandler } from "./ios-push-registrations";
import type { RouteEntry } from "../route-entry";

function updateRegistration(enabled: boolean) {
  return createNativePushRegistrationHandler({
    body$: bodyResultOf(
      enabled
        ? androidPushRegistrationsContract.register
        : androidPushRegistrationsContract.unregister,
    ),
    enabled,
    update$: updateAndroidPushRegistration$,
    toBinding: (data, session) => {
      return {
        ...data,
        fcmToken: "fcmToken" in data ? data.fcmToken : "",
        applicationId:
          "applicationId" in data ? data.applicationId : "ai.okou.android",
        userId: session.userId,
        sessionId: session.sessionId,
        enabled,
      };
    },
    onUpdated: { status: 204 as const, body: undefined },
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
