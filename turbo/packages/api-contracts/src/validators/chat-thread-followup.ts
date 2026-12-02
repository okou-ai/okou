import { object, string, uuid, enum as zEnum } from "zod";

export const chatThreadFollowupSchema = object({
  prompt: string().min(1),
  kind: zEnum(["talk", "generate", "workflow", "email"]),
  generationType: zEnum(["image", "presentation", "website"]).optional(),
}).strict();

/**
 * `ineligible`: the key is not the thread's latest completed user input, so no
 * follow-up belongs to it. `unavailable`: the key is eligible but no usable
 * follow-up could be generated for it right now.
 */
export const chatThreadFollowupResponseSchema = object({
  userEventId: uuid(),
  followup: chatThreadFollowupSchema.nullable(),
  status: zEnum(["available", "ineligible", "unavailable"]),
});
