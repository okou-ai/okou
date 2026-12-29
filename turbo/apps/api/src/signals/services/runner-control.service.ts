import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import {
  sendRunnerControl,
  type RunnerControlRun,
} from "../external/runner-control";
import { joinAll } from "../utils";

export function runnerControlRunFields() {
  return {
    runId: activeAgentRuns.runId,
    hostname: activeAgentRuns.runnerHostname,
    runnerId: activeAgentRuns.runnerId,
    heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
  };
}

/** Both actions target the owners captured at commit and can start together. */
export const stopRevokedRuns$ = command(
  async (
    _ctx,
    runs: readonly RunnerControlRun[],
    signal: AbortSignal,
  ): Promise<void> => {
    await joinAll([
      sendRunnerControl(
        runs,
        { path: "runs/browser/invalidate", instanceId: null },
        signal,
      ),
      sendRunnerControl(runs, { path: "runs/cancel", mode: "hard" }, signal),
    ]);
  },
);
