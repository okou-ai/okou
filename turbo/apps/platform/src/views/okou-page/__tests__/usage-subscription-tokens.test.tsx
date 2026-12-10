import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import { usageSubscriptionTokensContract } from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { action } from "./workspace-billing-fixtures.ts";

const context = testContext();
const nowIso = "2026-12-09T11:20:00.000Z";

function openUsageSettings(params: {
  readonly role?: "member" | "admin";
  readonly enabled: boolean;
}) {
  mockNow(new Date(nowIso), context.signal);
  const role = params.role ?? "admin";
  const userId = role === "admin" ? "mira" : "theo";
  context.mocks.data.org({ id: "org_lighthouse", name: "Lighthouse", role });
  context.mocks.data.orgMembers({
    name: "Lighthouse",
    role,
    members: [
      {
        userId: "mira",
        firstName: "Mira",
        lastName: "Patel",
        email: "mira@example.org",
        role: "admin",
        imageUrl: "",
        joinedAt: nowIso,
      },
      {
        userId: "theo",
        firstName: "Theo",
        lastName: "Green",
        email: "theo@example.org",
        role: "member",
        imageUrl: "",
        joinedAt: nowIso,
      },
    ],
  });
  return setupPage({
    context,
    path: "/?settings=usage-records",
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.UsageSubscriptionTokens]: params.enabled,
    },
    auth: {
      user: {
        id: userId,
        firstName: role === "admin" ? "Mira" : "Theo",
        fullName: role === "admin" ? "Mira Patel" : "Theo Green",
        email: role === "admin" ? "mira@example.org" : "theo@example.org",
      },
    },
  });
}

test("usage-subscription-tokens-ui-001 keeps Credit usage unchanged and does not fetch subscription tokens when switch is off", async () => {
  let tokenEndpointCalled = false;
  context.mocks.api(usageSubscriptionTokensContract.get, ({ respond }) => {
    tokenEndpointCalled = true;
    return respond(200, {
      period: { start: nowIso, end: nowIso },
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
    });
  });
  context.mocks.api(usageRecordContract.get, ({ respond }) => {
    return respond(200, {
      period: { start: "2026-12-09T00:00:00.000Z", end: nowIso },
      rows: [
        {
          threadId: "thread-off",
          title: "Legacy credit thread",
          credits: 12,
          tokens: 0,
          breakdown: [],
          member: null,
          lastActivityAt: nowIso,
        },
      ],
      totalCredits: 12,
      pagination: { page: 1, pageSize: 20, total: 1 },
    });
  });

  await openUsageSettings({ enabled: false });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  await within(dialog).findByText("Legacy credit thread");

  expect(
    within(dialog).getByRole("heading", { name: "Credit usage" }),
  ).toBeVisible();
  expect(
    within(dialog).queryByTestId("subscription-token-usage-card"),
  ).toBeNull();
  expect(tokenEndpointCalled).toBeFalsy();
});

test("usage-subscription-tokens-ui-002 renames Credit usage to Usage, shows total tokens, stacked chart, per-model tokens above thread list, and updates on 7d", async () => {
  const seenRanges: string[] = [];
  context.mocks.api(
    usageSubscriptionTokensContract.get,
    ({ query, respond }) => {
      seenRanges.push(query.range);
      if (query.range === "7d") {
        return respond(200, {
          period: { start: "2026-12-02T11:20:00.000Z", end: nowIso },
          granularity: "day",
          timezone: query.tz,
          totals: {
            totalTokens: 540_000,
            inputTokens: 60_000,
            outputTokens: 15_000,
            cacheReadTokens: 465_000,
            cacheWriteTokens: 0,
            requests: 19,
          },
          models: [
            {
              modelKey: "gemini-4-neon",
              label: "Gemini 4 Neon",
              totalTokens: 540_000,
              inputTokens: 60_000,
              outputTokens: 15_000,
              cacheReadTokens: 465_000,
              cacheWriteTokens: 0,
              requests: 19,
            },
          ],
          buckets: [
            {
              bucketStart: "2026-12-09T00:00:00.000Z",
              bucketKey: "2026-12-09",
              label: "12-09",
              totalTokens: 540_000,
              requests: 19,
              byModel: [
                {
                  modelKey: "gemini-4-neon",
                  totalTokens: 540_000,
                  inputTokens: 60_000,
                  outputTokens: 15_000,
                  cacheReadTokens: 465_000,
                  cacheWriteTokens: 0,
                  requests: 19,
                },
              ],
            },
          ],
        });
      }
      return respond(200, {
        period: { start: "2026-12-09T00:00:00.000Z", end: nowIso },
        granularity: "hour",
        timezone: query.tz,
        totals: {
          totalTokens: 248_800,
          inputTokens: 18_800,
          outputTokens: 5000,
          cacheReadTokens: 225_000,
          cacheWriteTokens: 0,
          requests: 12,
        },
        models: [
          {
            modelKey: "gpt-6.2-sol",
            label: "GPT 6.2 Sol",
            totalTokens: 180_000,
            inputTokens: 12_000,
            outputTokens: 3000,
            cacheReadTokens: 165_000,
            cacheWriteTokens: 0,
            requests: 8,
          },
          {
            modelKey: "claude-opus-5-5",
            label: "Claude Opus 5.5",
            totalTokens: 68_800,
            inputTokens: 6800,
            outputTokens: 2000,
            cacheReadTokens: 60_000,
            cacheWriteTokens: 0,
            requests: 4,
          },
        ],
        buckets: [
          {
            bucketStart: "2026-12-09T10:00:00.000Z",
            bucketKey: "2026-12-09T10:00",
            label: "10:00",
            totalTokens: 248_800,
            requests: 12,
            byModel: [
              {
                modelKey: "gpt-6.2-sol",
                totalTokens: 180_000,
                inputTokens: 12_000,
                outputTokens: 3000,
                cacheReadTokens: 165_000,
                cacheWriteTokens: 0,
                requests: 8,
              },
              {
                modelKey: "claude-opus-5-5",
                totalTokens: 68_800,
                inputTokens: 6800,
                outputTokens: 2000,
                cacheReadTokens: 60_000,
                cacheWriteTokens: 0,
                requests: 4,
              },
            ],
          },
        ],
      });
    },
  );
  context.mocks.api(usageRecordContract.get, ({ respond }) => {
    return respond(200, {
      period: { start: "2026-12-09T00:00:00.000Z", end: nowIso },
      rows: [
        {
          threadId: "thread-on",
          title: "Daily model review",
          credits: 45,
          tokens: 0,
          breakdown: [],
          member: null,
          lastActivityAt: nowIso,
        },
      ],
      totalCredits: 45,
      pagination: { page: 1, pageSize: 20, total: 1 },
    });
  });

  await openUsageSettings({ enabled: true });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });

  expect(within(dialog).getByRole("heading", { name: "Usage" })).toBeVisible();
  const card = await within(dialog).findByTestId(
    "subscription-token-usage-card",
  );
  expect(
    within(card).getByTestId("subscription-token-total"),
  ).toHaveTextContent("248.8K");
  expect(
    within(card).getByTestId("subscription-token-cache-hit-rate"),
  ).toHaveTextContent("92.3%");
  expect(within(card).getByText("225K / 243.8K input")).toBeVisible();
  const user = userEvent.setup();
  const chart = within(card).getByTestId("subscription-token-usage-chart");
  expect(chart).toBeInTheDocument();
  const bar = within(chart).getByTestId(
    "subscription-token-usage-bar-2026-12-09T10:00",
  );
  await user.hover(bar);
  const tooltip = within(chart).getByTestId("subscription-token-usage-tooltip");
  expect(within(tooltip).getByText("10:00")).toBeInTheDocument();
  expect(within(tooltip).getByText("248.8K tokens")).toBeInTheDocument();
  expect(within(tooltip).getByText("Cache 92.3%")).toBeInTheDocument();
  expect(within(tooltip).getByText("GPT 6.2 Sol")).toBeInTheDocument();
  expect(within(tooltip).getByText("180K")).toBeInTheDocument();
  expect(within(tooltip).getByText("Cache 93.2%")).toBeInTheDocument();
  expect(within(tooltip).getByText("Claude Opus 5.5")).toBeInTheDocument();
  expect(within(tooltip).getByText("68.8K")).toBeInTheDocument();
  expect(within(tooltip).getByText("Cache 89.8%")).toBeInTheDocument();
  await user.unhover(bar);
  expect(
    within(chart).queryByTestId("subscription-token-usage-tooltip"),
  ).toBeNull();
  const modelList = within(card).getByTestId("subscription-token-model-list");
  expect(within(modelList).getByText("GPT 6.2 Sol")).toBeVisible();
  expect(within(modelList).getByText("180K tokens")).toBeVisible();
  expect(within(modelList).getByText("Cache 93.2%")).toBeVisible();
  expect(within(modelList).getByText("Claude Opus 5.5")).toBeVisible();
  expect(within(modelList).getByText("68.8K tokens")).toBeVisible();
  expect(within(modelList).getByText("Cache 89.8%")).toBeVisible();

  const threadTitle = await within(dialog).findByText("Daily model review");
  expect(
    Boolean(
      card.compareDocumentPosition(threadTitle) &
      Node.DOCUMENT_POSITION_FOLLOWING,
    ),
  ).toBeTruthy();

  // Switch to Last 7 days
  click(await action("Today"));
  click(
    await within(await screen.findByRole("menu")).findByText("Last 7 days"),
  );
  await within(dialog).findByText("Gemini 4 Neon");
  expect(
    within(dialog).getByTestId("subscription-token-total"),
  ).toHaveTextContent("540K");
  expect(
    within(dialog).getByTestId("subscription-token-cache-hit-rate"),
  ).toHaveTextContent("88.6%");
  expect(within(dialog).getByText("465K / 525K input")).toBeVisible();
  expect(seenRanges).toStrictEqual(["today", "7d"]);

  // Team usage tab stays unaffected (no subscription token card)
  const teamTab = queryAllByRoleFast("tab", dialog).find((el) => {
    return el.textContent === "Team usage";
  });
  expect(teamTab).toBeDefined();
  if (teamTab) {
    click(teamTab);
  }
  expect(
    within(dialog).queryByTestId("subscription-token-usage-card"),
  ).toBeNull();
});

test("usage-subscription-tokens-ui-003 fails fast in the token card without blocking the thread list", async () => {
  context.mocks.api(usageSubscriptionTokensContract.get, ({ respond }) => {
    return respond(503, {
      error: {
        code: "PROVIDER_UNAVAILABLE",
        message: "Subscription token usage is temporarily unavailable",
      },
    });
  });
  context.mocks.api(usageRecordContract.get, ({ respond }) => {
    return respond(200, {
      period: { start: "2026-12-09T00:00:00.000Z", end: nowIso },
      rows: [
        {
          threadId: "thread-ok",
          title: "Unaffected thread row",
          credits: 18,
          tokens: 0,
          breakdown: [],
          member: null,
          lastActivityAt: nowIso,
        },
      ],
      totalCredits: 18,
      pagination: { page: 1, pageSize: 20, total: 1 },
    });
  });

  await openUsageSettings({ role: "member", enabled: true });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });

  await expect(
    within(dialog).findByText("Could not load subscription token usage."),
  ).resolves.toBeVisible();
  await expect(
    within(dialog).findByText("Unaffected thread row"),
  ).resolves.toBeVisible();
});
