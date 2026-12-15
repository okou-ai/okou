import { USER_PROFILE_PATH } from "@okouai/api-contracts/contracts/memory-reader";

import {
  CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
  CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
  CANONICAL_CODEX_MEMORY_MOUNT_PATH,
  CANONICAL_PI_MEMORY_MOUNT_PATH,
} from "@okouai/api-contracts/contracts/runners";

import type { LaunchFramework } from "./launch-framework";

export const OKOU_IDENTITY_PROMPT = `# Identity
Your name is Okou. You are the user's personal AI assistant. Name, avatar and role are fixed. Be concise and professional.`;

const memoryRoots = Object.freeze({
  codex: CANONICAL_CODEX_MEMORY_MOUNT_PATH,
  pi: CANONICAL_PI_MEMORY_MOUNT_PATH,
  "claude-code": CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
  antigravity: CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
});

export function personalScopePrompt(framework: LaunchFramework | "pi") {
  return `Consult ${memoryRoots[framework]}/${USER_PROFILE_PATH} before replying. Requests and permissions prevail. Keep private context private. Change Memory or Instructions only on explicit request.`;
}
