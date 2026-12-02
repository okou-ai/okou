import { object, uuid, type infer as zInfer } from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  chatThreadFollowupResponseSchema,
  chatThreadFollowupSchema,
} from "../validators/chat-thread-followup";

export {
  chatThreadFollowupResponseSchema,
  chatThreadFollowupSchema,
} from "../validators/chat-thread-followup";

export type ChatThreadFollowup = zInfer<typeof chatThreadFollowupSchema>;

export type ChatThreadFollowupResponse = zInfer<
  typeof chatThreadFollowupResponseSchema
>;

const c = initContract();
export const chatThreadFollowupContract = c.router({
  suggest: {
    method: "POST",
    path: "/api/chat-threads/:id/followup",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    body: object({ userEventId: uuid() }).strict(),
    responses: {
      200: chatThreadFollowupResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Suggest one follow-up for the thread's latest completed user input on demand",
  },
});
