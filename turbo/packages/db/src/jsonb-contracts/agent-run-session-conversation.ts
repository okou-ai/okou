import type { PersistedStorageMount } from "../types";
import type { JsonValue } from "./shared";

export interface AgentRunLaunchSnapshotV1 {
  schemaVersion: 1;
  framework: "claude-code" | "codex" | "pi";
  runnerProfile: string;
}
export interface AgentRunLaunchSnapshotV2 {
  schemaVersion: 2;
  framework: "claude-code" | "codex" | "pi";
  runnerProfile: string;
  piMemoryGenerationEnabled: boolean;
}
export interface AgentRunLaunchSnapshotV3 {
  schemaVersion: 3;
  framework: "claude-code" | "codex" | "pi";
  runnerProfile: string;
}
export type AgentRunFullLaunchSnapshot =
  | AgentRunLaunchSnapshotV1
  | AgentRunLaunchSnapshotV2
  | AgentRunLaunchSnapshotV3
  | AgentRunLaunchSnapshotV5;
/** Claimed once from the active run. Never publish message text to diagnostics. */
export interface ChatLaunchTail {
  readonly title: boolean;
  readonly estimate?: {
    readonly prompt: string;
    readonly incompleteRequests: readonly string[];
  };
}

/** Native history stays only in the retained sandbox/home for this producer. */
export interface AgentRunLaunchSnapshotV5 {
  schemaVersion: 5;
  /** Pinned at admission so terminal diagnostics use the same decision as dispatch. */
  debugRun?: true;
  /** Only the first short prompt's successful completion can replace its provisional title. */
  titleOnCompletion?: true;
  chatLaunch?: ChatLaunchTail;
  creditSteerThreshold?: number;
  /** HKDF-keyed HMAC-SHA256 digest of the Codex binding's normalized member identity at launch. */
  codexMemberDigest?: string;
  framework: "claude-code" | "codex" | "pi" | "antigravity" | "grok";
  runnerProfile: string;
}
export type AgentRunLaunchSnapshot = AgentRunFullLaunchSnapshot;
export type AgentRunResult = JsonValue;
export type AgentRunStorageMounts = PersistedStorageMount[];
