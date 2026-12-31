import { literal, object, string, uuid } from "zod";

// Only the explicitly mentioned name leaves the encrypted session catalog.
// Match the new-session form and exclude terminal addresses.
export const localAgentTarget = object({
  deviceId: uuid(),
  name: string().regex(
    /^(?!t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$)[a-z][a-z0-9_-]{0,31}$/,
  ),
}).strict();

// A distinct part lets previous readers skip this reference without parsing
// the named target as an immutable instance and rejecting the entire message.
export const localAgentMentionSchema = localAgentTarget.extend({
  type: literal("agent_session"),
});
