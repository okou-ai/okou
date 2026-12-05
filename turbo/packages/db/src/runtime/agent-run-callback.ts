import { pgTable } from "drizzle-orm/pg-core";
import { agentRunCallbackColumns } from "../columns/agent-run-callback";

/** Application mapping. Omits migration-only HTTP callback storage. */
export const agentRunCallbacks = pgTable(
  "agent_run_callbacks",
  agentRunCallbackColumns(),
);
