import { enum as enumeration, number, object, type infer as Infer } from "zod";

const size = number().int().nonnegative();
export const contextSnapshotSchema = object({
  // Initial Codex publishers have no runtime discriminator.
  runtime: enumeration([
    "codex",
    "pi",
    "claude-code",
    "antigravity",
  ]).optional(),
  input: size.nullable(),
  window: size.positive().nullable(),
  bytes: object({
    instructions: size,
    user: size,
    assistant: size,
    calls: size,
    results: size,
  }).strict(),
}).strict();
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;
