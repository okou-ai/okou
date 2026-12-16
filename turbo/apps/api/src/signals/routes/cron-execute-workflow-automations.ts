import { cronExecuteWorkflowAutomationsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { executeDueNotionAutomationEvents$ } from "../services/notion-automation-event.service";
import { executeDueWorkflowAutomations$ } from "../services/workflow-automation-poller.service";
import { cronSuccessRoute } from "./cron-auth";

const executeWorkflowAutomationsRoute$: RouteEntry["handler"] =
  cronSuccessRoute(
    command(async ({ set }, signal: AbortSignal) => {
      const result = await set(executeDueWorkflowAutomations$, signal);
      const notionResult = await set(executeDueNotionAutomationEvents$, signal);
      return {
        executed: result.executed + notionResult.executed,
        skipped: result.skipped + notionResult.skipped,
      };
    }),
  );

export const cronExecuteWorkflowAutomationsRoutes: readonly RouteEntry[] = [
  {
    route: cronExecuteWorkflowAutomationsContract.execute,
    handler: executeWorkflowAutomationsRoute$,
  },
];
