import { pgTable } from "drizzle-orm/pg-core";
import { activeAgentRunColumns } from "../columns/active-agent-run";

/** Application mapping. Retired columns are owned by the physical schema until the follow-up DDL. */
export const activeAgentRuns = pgTable(
  "active_agent_runs",
  activeAgentRunColumns(),
);
