/**
 * Usage Record API Handlers
 *
 * Mock handler for /api/usage/record endpoint.
 */

import {
  usageRecordContract,
  type UsageRecordResponse,
} from "@okouai/api-contracts/contracts/usage-record";
import {
  usageSubscriptionTokensContract,
  type UsageSubscriptionTokensResponse,
} from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { mockApi } from "../msw-contract.ts";

const defaultResponse: UsageRecordResponse = {
  period: {
    start: "2026-03-01T00:00:00.000Z",
    end: "2026-03-02T00:00:00.000Z",
  },
  rows: [],
  totalCredits: 0,
  pagination: { page: 1, pageSize: 20, total: 0 },
};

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

let mockUsageRecordResponse: UsageRecordResponse = { ...defaultResponse };

export function resetMockUsageRecord(): void {
  mockUsageRecordResponse = {
    period: defaultResponse.period,
    rows: [],
    totalCredits: 0,
    pagination: { ...defaultResponse.pagination },
  };
}

export const apiUsageRecordHandlers = [
  mockApi(usageRecordContract.get, ({ query, respond }) => {
    const page = query.page;
    const pageSize = query.pageSize;
    const rows = mockUsageRecordResponse.rows;
    const offset = (page - 1) * pageSize;

    return respond(200, {
      period: mockUsageRecordResponse.period,
      rows: rows.slice(offset, offset + pageSize),
      totalCredits: rows.reduce((sum, row) => {
        return sum + row.credits;
      }, 0),
      pagination: { page, pageSize, total: rows.length },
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
