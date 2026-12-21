// Older clients and saved prompts refer to these guides by name. Keep user
// workflows from shadowing them on writes and when loading existing rows.
export const RESERVED_WORKFLOW_NAMES: readonly string[] = [
  "computer-use",
  "gen",
  "workflow-setup",
] as const;
