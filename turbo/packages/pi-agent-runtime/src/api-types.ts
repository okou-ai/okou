import type { PiResourceSnapshot } from "@okouai/api-contracts/contracts/runners";
import type { PiAgentModelConfig } from "./types";

export type PiPreheatedAgentsFile = PiResourceSnapshot["agentsFiles"][number];
export type PiPreheatedSkill = PiResourceSnapshot["skills"][number];
export type PiPreheatedResourceSnapshot = PiResourceSnapshot;

export interface PiSessionInspection {
  readonly sessionId: string;
  readonly messageCount: number;
  readonly hasPendingToolCalls: boolean;
  readonly pendingToolIds: readonly string[];
  readonly isSettledHistory: boolean;
}

export interface PiSubagentToolExecutionEndEvent {
  readonly type: "tool_execution_end";
  readonly toolName: string;
  readonly isError: boolean;
}

export type PiSubagentApiEvent =
  | PiSubagentToolExecutionEndEvent
  | { readonly type: "other"; readonly rawType: string };

export interface RunPiSubagentApiArgs {
  readonly cwd: string;
  readonly agentDir: string;
  readonly sessionId: string;
  readonly model: PiAgentModelConfig;
  readonly appendSystemPrompt: string | null;
  readonly resourceSnapshot?: PiPreheatedResourceSnapshot;
  readonly prompt: string;
  readonly subscribeInput: (steer: (text: string) => void) => () => void;
  readonly onEvent: (event: PiSubagentApiEvent) => void;
}
