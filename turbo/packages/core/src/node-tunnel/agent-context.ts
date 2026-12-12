import type { infer as Infer } from "zod";
import { contextSnapshotSchema } from "@okouai/api-contracts/validators/run-diagnostics";

export { contextSnapshotSchema };
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;
