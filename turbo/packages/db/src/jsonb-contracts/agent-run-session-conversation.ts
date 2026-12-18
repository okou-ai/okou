import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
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
/** Native history stays only in the retained sandbox/home for this producer. */
export interface AgentRunLaunchSnapshotV5 {
  schemaVersion: 5;
  creditSteerThreshold?: number;
  /** Immutable skill references for the targets admitted to this Run. */
  connectorSkills?: readonly {
    readonly slug: string;
    readonly customConnectorId?: string;
    readonly bundle: ContentBundle;
  }[];
  framework: "claude-code" | "codex" | "pi" | "antigravity";
  runnerProfile: string;
}
export type AgentRunLaunchSnapshot = AgentRunFullLaunchSnapshot;
export type AgentRunResult = JsonValue;
export type AgentRunStorageMounts = PersistedStorageMount[];
