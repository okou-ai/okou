import { Command, Option } from "commander";
import {
  usageRecordRangeSchema,
  type UsageRecordRange,
} from "@okouai/api-contracts/contracts/usage-record";
import type { UsageSubscriptionTokensResponse } from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { getSubscriptionTokenUsage } from "../../lib/api/domains/subscriptions";
import { withErrorHandler } from "../../lib/command/with-error-handler";

interface UsageOptions {
  range: UsageRecordRange;
  timezone: string;
  json?: boolean;
}

function printUsage(usage: UsageSubscriptionTokensResponse) {
  const { period, timezone, totals, models, buckets, granularity } = usage;
  if (!period) {
    console.log(
      "No current billing period. Use `okou usage --range 7d` to check the last seven days.",
    );
    return;
  }

  const dates = new Intl.DateTimeFormat("sv-SE", {
    timeZone: timezone,
    dateStyle: "short",
    timeStyle: "short",
  });
  const count = new Intl.NumberFormat("en-US").format;
  console.log(
    `Personal subscription usage (${timezone}): ${dates.format(new Date(period.start))} to ${dates.format(new Date(period.end))}`,
  );
  console.log(
    `Total: ${count(totals.totalTokens)} tokens across ${count(totals.requests)} requests`,
  );
  console.log(
    `Input: ${count(totals.inputTokens)}  Output: ${count(totals.outputTokens)}  Cache read: ${count(totals.cacheReadTokens)}  Cache write: ${count(totals.cacheWriteTokens)}`,
  );
  if (models.length === 0) {
    console.log(
      "No subscription usage recorded. Try a different --range or check `okou subscription list`.",
    );
    return;
  }

  console.log("Tokens by model:");
  for (const model of models) {
    console.log(`  ${model.label}: ${count(model.totalTokens)}`);
  }
  console.log(`Tokens by ${granularity} (${timezone}):`);
  for (const bucket of buckets) {
    if (bucket.requests || bucket.totalTokens) {
      console.log(
        `  ${bucket.bucketKey.replace("T", " ")}  ${count(bucket.totalTokens)}`,
      );
    }
  }
}

export function createUsageCommand(): Command {
  return new Command("usage")
    .description(
      "Show your subscription token usage by model and time in this workspace",
    )
    .addOption(
      new Option(
        "--range <range>",
        "Time range (24h and 7d are rolling windows)",
      )
        .choices(usageRecordRangeSchema.options)
        .default("today"),
    )
    .option(
      "--timezone <zone>",
      "IANA time zone for calendar ranges and buckets",
      Intl.DateTimeFormat().resolvedOptions().timeZone,
    )
    .option(
      "--json",
      "Include all time buckets and per-model breakdowns as JSON",
    )
    .addHelpText(
      "after",
      "\nIncludes input, output, cache reads and cache writes for personal subscriptions.\nFor the current Run only, use `okou run usage`.\n\nExample: okou usage --range 7d --timezone Asia/Shanghai --json",
    )
    .action(
      withErrorHandler(async ({ range, timezone, json }: UsageOptions) => {
        const usage = await getSubscriptionTokenUsage(range, timezone);
        if (json) {
          console.log(JSON.stringify(usage));
          return;
        }
        printUsage(usage);
      }),
    );
}
