import { Cron } from "croner";

/**
 * Computes the next fire time for a cron expression in the given timezone,
 * starting the search from `fromDate`. Returns null when the expression has no
 * further occurrences.
 */
export function calculateNextRun(
  cronExpression: string,
  timezone: string,
  fromDate: Date,
): Date | null {
  return new Cron(cronExpression, { timezone }).nextRun(fromDate);
}

/**
 * Next run after a completion callback (the run finished, success or failure).
 * Cron and loop use the automation's current persisted schedule. A loop requires
 * an interval to be present. Disabling collapses the next run to null.
 */
export function advanceTimeAutomationAfterCompletion(args: {
  readonly scheduleType: "cron" | "loop";
  readonly cronExpression: string | null;
  readonly intervalSeconds: number | null;
  readonly timezone: string;
  readonly completedAt: Date;
}): Date | null {
  if (args.scheduleType === "cron") {
    return args.cronExpression
      ? calculateNextRun(args.cronExpression, args.timezone, args.completedAt)
      : null;
  }
  if (args.intervalSeconds === null) {
    throw new Error("Loop automation is missing intervalSeconds");
  }
  return new Date(args.completedAt.getTime() + args.intervalSeconds * 1000);
}
