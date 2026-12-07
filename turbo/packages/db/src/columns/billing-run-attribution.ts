import { boolean, text, timestamp, uuid } from "drizzle-orm/pg-core";
import type {
  BillingRunLifecycleContext,
  BillingRunTerminalStatus,
} from "../types";

/** Shared physical and runtime column builders. */
export function billingRunAttributionColumns() {
  return {
    runId: uuid("run_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    runStartedAt: timestamp("run_started_at").notNull(),
    source: text("source").notNull(),
    // Captured at admission, independent of mutable Workflow and content rows.
    creditChargePolicy: text("credit_charge_policy")
      .$type<"standard" | "official_workflow_free" | "platform_proactive">()
      .notNull()
      .default("standard"),
    // Grouping identity only. Deliberately not an FK and never a title, prompt
    // or other thread content: billing readers resolve the live chat_threads row
    // for anything displayable, so erasing a thread removes it from the bill
    // without touching this ledger. `unknown` means "not captured yet" and is
    // distinct from a run that genuinely had no thread.
    threadId: uuid("thread_id"),
    threadContext: text("thread_context").notNull().default("unknown"),
    // Receipt metadata, independent of Run retention. A captured nonterminal Run
    // has neither terminal field. Older writers leave the context unknown.
    runTerminalStatus: text(
      "run_terminal_status",
    ).$type<BillingRunTerminalStatus>(),
    runCompletedAt: timestamp("run_completed_at"),
    runLifecycleContext: text("run_lifecycle_context")
      .$type<BillingRunLifecycleContext>()
      .notNull()
      .default("unknown"),
    // Monotone evidence marker; identity fields remain immutable. A raw event's
    // normal compaction or existing teardown cannot make billed work provisional.
    usageObserved: boolean("usage_observed").notNull().default(false),
  };
}
