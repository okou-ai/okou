import type { infer as Infer } from "zod";
import { contextSnapshotSchema } from "@okouai/api-contracts/validators/run-diagnostics";

export { contextSnapshotSchema };
export type ContextSnapshot = Infer<typeof contextSnapshotSchema>;

// An opt-in byte keeps the original strict diagnostics frames for older viewers.
export const LIVE_PROGRESS_REQUEST = 0x53;

// A separate opt-in keeps strict diagnostics and popover-only viewers unchanged.
export const RUN_ACTIVITY_REQUEST = 0x54;

// Sent alone or after RUN_ACTIVITY_REQUEST so older nodes still forward activity.
export const HARNESS_VERSION_REQUEST = 0x56;
