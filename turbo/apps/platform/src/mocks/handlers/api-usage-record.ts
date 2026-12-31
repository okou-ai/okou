/**
 * Usage Record API Handlers
 *
 * Mock handler for /api/usage/record endpoint.
 */

import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import {
  usageSubscriptionTokensContract,
  type UsageSubscriptionTokensResponse,
} from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { mockApi } from "../msw-contract.ts";

const defaultSubscriptionTokensResponse: UsageSubscriptionTokensResponse = {
  period: {
    start: "2026-03-01T00:00:00.000Z",
    end: "2026-03-02T00:00:00.000Z",
  },
  granularity: "hour",
  timezone: "UTC",
  totals: {
    totalTokens: 0,
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    requests: 0,
  },
  models: [],
  buckets: [],
};

export const apiUsageRecordHandlers = [
  mockApi(usageRecordContract.get, ({ query, respond }) => {
    return respond(200, {
      period: {
        start: "2026-03-01T00:00:00.000Z",
        end: "2026-03-02T00:00:00.000Z",
      },
      rows: [],
      totalCredits: 0,
      pagination: { page: query.page, pageSize: query.pageSize, total: 0 },
    });
  }),
  mockApi(usageSubscriptionTokensContract.get, ({ query, respond }) => {
    return respond(200, {
      ...defaultSubscriptionTokensResponse,
      granularity:
        query.range === "7d" || query.range === "billingPeriod"
          ? "day"
          : "hour",
      timezone: query.tz,
    });
  }),
];
