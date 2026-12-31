import { literal, object, string, uuid } from "zod";

// Only the explicitly mentioned name leaves the encrypted session catalog.
// Match the new-session form and exclude terminal addresses.
export const localAgentTarget = object({
  deviceId: uuid(),
  sessionName: string().regex(/^(?!t[0-9]+$)[a-z][a-z0-9_-]{0,31}$/),
}).strict();

export const localAgentMentionSchema = localAgentTarget.extend({
  type: literal("local_agent"),
});
