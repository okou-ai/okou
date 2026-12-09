import { command } from "ccstate";
import { androidNotificationsContract } from "@okouai/api-contracts/contracts/android-notifications";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { reconcileDeliveredNotifications$ } from "../services/native-notification-reconciliation";
import type { RouteEntry } from "../route-entry";

const reconciliationBody$ = bodyResultOf(
  androidNotificationsContract.reconcile,
);

const reconcile$ = command(async ({ get, set }, signal: AbortSignal) => {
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
  const body = await get(reconciliationBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const removeIdentifiers = await set(
    reconcileDeliveredNotifications$,
    { userId: auth.userId, notifications: body.data.notifications },
    signal,
  );
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { removeIdentifiers },
  };
});

export const androidNotificationsRoutes: readonly RouteEntry[] = [
  {
    route: androidNotificationsContract.reconcile,
    handler: authRoute({ accept: ["session"] }, reconcile$),
    requestBodyPolicy: {
      maxBytes: 512 * 1024,
      tooLargeMessage: "Too many delivered notifications",
    },
  },
];
