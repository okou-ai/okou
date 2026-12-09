import { array, object, string, uuid } from "zod";
import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const androidNotificationsContract = c.router({
  reconcile: {
    method: "POST",
    path: "/api/android-notifications/reconcile",
    headers: authHeadersSchema,
    body: object({
      notifications: array(
        object({
          identifier: string().min(1).max(512),
          threadId: uuid(),
          runId: uuid(),
        }),
      ).max(500),
    }),
    responses: {
      200: object({
        removeIdentifiers: array(string()),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Reconcile delivered Android notifications with the current user's read cursors",
  },
});
