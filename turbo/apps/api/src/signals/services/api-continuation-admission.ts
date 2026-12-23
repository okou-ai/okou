import { apiTasks } from "@okouai/db/schema/api-task";
import { command } from "ccstate";
import type { ApiContinuation } from "../../lib/api-continuation";
import { writeDb$ } from "../external/db";
import { sealContinuation } from "./api-continuation-input";

export const persistContinuations$ = command(
  async ({ set }, jobs: readonly ApiContinuation[], signal: AbortSignal) => {
    signal.throwIfAborted();
    const values = jobs.map(sealContinuation);
    return await set(writeDb$)
      .insert(apiTasks)
      .values(values)
      .onConflictDoNothing({ target: [apiTasks.kind, apiTasks.taskKey] })
      .returning({ id: apiTasks.taskKey });
  },
);
