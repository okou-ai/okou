import type { infer as Infer } from "zod";
import { contextSnapshotSchema } from "@okouai/api-contracts/validators/run-diagnostics";

export { contextSnapshotSchema };
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;

// Older viewers validate a strict frame and must explicitly opt in to new fields.
export const LIVE_RATE_PROTOCOL = "agent-rate-v1";
