import { object, string } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const desktopChatContract = c.router({
  ticket: {
    method: "POST",
    path: "/api/desktop/chat-sign-in-ticket",
    headers: authHeadersSchema,
    body: c.noBody(),
    summary: "Issue a single-use sign-in ticket for Desktop chat",
    responses: {
      200: object({ ticket: string().min(1) }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      429: apiErrorSchema,
      503: apiErrorSchema,
    },
  },
});
