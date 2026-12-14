import { number, object, string } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

/**
 * PROTOTYPE, do not merge. Lets the native Desktop shell mint a one-time
 * Clerk sign-in ticket for its Electron chat child process.
 */
export const desktopChatSignInTicketContract = c.router({
  create: {
    method: "POST",
    path: "/api/desktop/chat-sign-in-ticket",
    headers: authHeadersSchema,
    body: object({}),
    responses: {
      200: object({
        ticket: string(),
        expiresAt: number(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Prototype: mint a one-time sign-in ticket for the Desktop chat",
  },
});
