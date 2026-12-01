import {
  array,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const chatResponseFeedbackRatingSchema = zEnum(["up", "down"]);
export const chatResponseFeedbackReasonSchema = zEnum([
  "inaccurate",
  "instructions",
  "incomplete",
  "formatting",
  "slow",
  "other",
]);

export const chatResponseFeedbackRequestSchema = object({
  rating: chatResponseFeedbackRatingSchema,
  reasons: array(chatResponseFeedbackReasonSchema).max(6),
  comment: string().max(2000),
}).strict();

export const chatResponseFeedbackSchema =
  chatResponseFeedbackRequestSchema.extend({
    eventId: uuid(),
  });

export const chatResponseFeedbackListSchema = object({
  feedback: array(chatResponseFeedbackSchema),
});

export const chatResponseFeedbackContract = c.router({
  list: {
    method: "GET",
    path: "/api/chat-threads/:threadId/response-feedback",
    pathParams: object({ threadId: uuid() }),
    headers: authHeadersSchema,
    responses: {
      200: chatResponseFeedbackListSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "List the current user's feedback on responses in an owned chat",
  },
  upsert: {
    method: "PUT",
    path: "/api/chat-threads/:threadId/response-feedback/:eventId",
    pathParams: object({ threadId: uuid(), eventId: uuid() }),
    headers: authHeadersSchema,
    body: chatResponseFeedbackRequestSchema,
    responses: {
      200: chatResponseFeedbackSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Save the current user's feedback on a persisted assistant response",
  },
  remove: {
    method: "DELETE",
    path: "/api/chat-threads/:threadId/response-feedback/:eventId",
    pathParams: object({ threadId: uuid(), eventId: uuid() }),
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Remove the current user's feedback on a persisted assistant response",
  },
});

export type ChatResponseFeedbackRating = zInfer<
  typeof chatResponseFeedbackRatingSchema
>;
export type ChatResponseFeedbackReason = zInfer<
  typeof chatResponseFeedbackReasonSchema
>;
export type ChatResponseFeedbackRequest = zInfer<
  typeof chatResponseFeedbackRequestSchema
>;
export type ChatResponseFeedback = zInfer<typeof chatResponseFeedbackSchema>;
export type ChatResponseFeedbackList = zInfer<
  typeof chatResponseFeedbackListSchema
>;
export type ChatResponseFeedbackContract = typeof chatResponseFeedbackContract;
