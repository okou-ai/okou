import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$ } from "../external/db";

// A paused preference must remain accessible to its owner.
export const proactivePreferenceAccess$ = command(
  async ({ get }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "agent") {
      return null;
    }
    const [run] = await get(db$)
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, auth.runId),
          eq(activeAgentRuns.orgId, auth.orgId),
          eq(activeAgentRuns.userId, auth.userId),
          eq(activeAgentRuns.status, "running"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return run
      ? null
      : resourceUnavailable(
          "Proactive settings are available only to a running Okou session.",
        );
  },
);
