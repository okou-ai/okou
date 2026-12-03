import { array, literal, object, string, uuid, enum as zEnum } from "zod";
import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();
const activity = object({
  installationId: uuid(),
  activityId: string().min(1).max(128),
});
const responses = {
  200: object({ success: literal(true) }),
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
};

export const iosLiveActivitiesContract = c.router({
  register: {
    method: "POST",
    path: "/api/ios-live-activities",
    headers: authHeadersSchema,
    body: activity.extend({
      pushToken: string().regex(/^(?:[0-9a-f]{2}){32,256}$/u),
      environment: zEnum(["production", "sandbox"]),
      threadIds: array(uuid()).min(1).max(20),
    }),
    responses,
    summary:
      "Update this iOS installation's Live Activity with the chats sent from it",
  },
  end: {
    method: "DELETE",
    path: "/api/ios-live-activities",
    headers: authHeadersSchema,
    body: activity,
    responses,
    summary: "Stop updating this iOS installation's Live Activity",
  },
});
