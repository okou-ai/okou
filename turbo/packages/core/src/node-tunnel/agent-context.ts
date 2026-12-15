import type { infer as Infer } from "zod";
import { contextSnapshotSchema } from "@okouai/api-contracts/validators/run-diagnostics";

export { contextSnapshotSchema };
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;

// An opt-in byte keeps the original strict diagnostics frames for older viewers.
export const SUBAGENT_SNAPSHOT_REQUEST = 0x53;
