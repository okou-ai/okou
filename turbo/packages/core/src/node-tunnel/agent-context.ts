import { number, object, type infer as Infer } from "zod";

const size = number().int().nonnegative();
export const contextSnapshotSchema = object({
  input: size,
  window: size.positive(),
  bytes: object({
    instructions: size,
    user: size,
    assistant: size,
    calls: size,
    results: size,
  }).strict(),
}).strict();
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;
