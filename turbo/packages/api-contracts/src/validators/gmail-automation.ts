import { array, object, string, literal, discriminatedUnion } from "zod";
const gmailTextMatchSchema = object({
  contains: string().min(1).optional(),
  containsAny: array(string().min(1)).min(1).optional(),
  doesNotContain: string().min(1).optional(),
  doesNotContainAny: array(string().min(1)).min(1).optional(),
})
  .strict()
  .refine(
    (value) => {
      return (
        value.contains !== undefined ||
        value.containsAny !== undefined ||
        value.doesNotContain !== undefined ||
        value.doesNotContainAny !== undefined
      );
    },
    { message: "At least one text matcher is required" },
  );

export const gmailNewMessageEventConfigSchema = object({
  provider: literal("gmail"),
  event: literal("new_message"),
  threadId: string().min(1).optional(),
  match: object({
    from: gmailTextMatchSchema.optional(),
    subject: gmailTextMatchSchema.optional(),
    body: gmailTextMatchSchema.optional(),
    to: gmailTextMatchSchema.optional(),
    cc: gmailTextMatchSchema.optional(),
  })
    .strict()
    .optional(),
}).strict();

export const gmailLabelAppliedEventConfigSchema = object({
  provider: literal("gmail"),
  event: literal("label_applied"),
  labelName: string().trim().min(1).max(225),
  resolvedLabelId: string().min(1).max(128).optional(),
}).strict();

export const gmailAutomationEventConfigSchema = discriminatedUnion("event", [
  gmailNewMessageEventConfigSchema,
  gmailLabelAppliedEventConfigSchema,
]);
