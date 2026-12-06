import { number, object, string, uuid, enum as zEnum } from "zod";
import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

// FCM registration tokens are opaque printable non-whitespace ASCII strings.
const fcmToken = string()
  .min(1)
  .max(4096)
  .regex(/^[!-~]+$/u);

const binding = object({
  installationId: uuid(),
  revision: number().int().min(1).max(Number.MAX_SAFE_INTEGER),
  fcmToken,
  applicationId: zEnum(["ai.okou.android", "ai.okou.android.debug"]),
});

const responses = {
  204: c.noBody(),
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  409: apiErrorSchema,
};

export const androidPushRegistrationsContract = c.router({
  register: {
    method: "POST",
    path: "/api/android-push-registrations",
    headers: authHeadersSchema,
    body: binding,
    responses,
    summary:
      "Bind an Android installation to its current authenticated session",
  },
  unregister: {
    method: "DELETE",
    path: "/api/android-push-registrations",
    headers: authHeadersSchema,
    body: binding.pick({ installationId: true, revision: true }),
    responses,
    summary: "Disable this session's Android installation binding",
  },
});
