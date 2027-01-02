import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockNow } from "../../../lib/time.ts";
import {
  action,
  billing,
  findAction,
  setBilling,
} from "./workspace-billing-fixtures.ts";
import { grokAccount } from "./personal-account-settings-fixtures.ts";
const context = testContext();
const ordinary = "Subscription usage",
  low = "Subscription usage: less than 20% remaining",
  manage = "Manage subscriptions";
const timestamp = "2026-03-10T04:48:00Z";
function quota(
  remaining: number | null,
  hours: number,
  resetAt: string | null = null,
) {
  return {
    remainingPercent: remaining,
    usedPercent: remaining === null ? null : 100 - remaining,
    windowSeconds: 3600 * hours,
    resetAt,
  };
}
function account(
  provider: "ChatGPT" | "Claude" | "Google AI",
  usage: ModelProviderResponse["subscriptionUsage"],
  extra: Partial<ModelProviderResponse> = {},
): ModelProviderResponse {
  return {
    id: crypto.randomUUID(),
    needsReconnect: false,
    lastRefreshErrorCode: null,
    type: (
      {
        ChatGPT: "codex-oauth-token",
        Claude: "claude-code-oauth-token",
        "Google AI": "antigravity",
      } as const
    )[provider],
    framework: provider === "ChatGPT" ? "codex" : "claude-code",
    createdAt: timestamp,
    updatedAt: timestamp,
    accountEmail: "robin@example.org",
    subscriptionUsage: usage,
    subscriptionUsageCachedAt: usage ? timestamp : null,
    ...extra,
  };
}
function visit() {
  return setupPage({
    context,
    host: "app.okou.ai",
    path: "/workflows",
    auth: {
      user: { id: "robin", fullName: "Robin", email: "robin@example.org" },
    },
  });
}
async function preview(label: string) {
  const rail = await action(label);
  await userEvent.click(rail);
  return { rail, panel: await screen.findByRole("dialog", { name: ordinary }) };
}

test("Closing the account menu keeps the shared subscription available to the sidebar", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
      return respond(200, {
        modelProviders: [
          account("ChatGPT", { weekly: quota(82, 168), fiveHour: null }),
        ],
      });
    },
  );
  await setupPage({
    context,
    path: "/workflows",
    auth: {
      user: { id: "robin", fullName: "Robin", email: "robin@example.org" },
    },
  });
  click(await action("Robin"));
  const menu = await screen.findByRole("menu");
  await started.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(menu).not.toBeInTheDocument();
  });
  release.resolve();
  await expect(action(ordinary)).resolves.toHaveAccessibleDescription(
    "ChatGPT: 82% left",
  );
});

test("Opening the subscription usage popover refreshes usage on every click without a cooldown", async () => {
  mockNow(new Date(timestamp), context.signal);
  const remaining = [82, 64, 41];
  let calls = 0;
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    const value = remaining[Math.min(calls, remaining.length - 1)]!;
    calls += 1;
    return respond(200, {
      modelProviders: [
        account("ChatGPT", { weekly: quota(value, 168), fiveHour: null }),
      ],
    });
  });
  await visit();
  const rail = await action(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: 82% left");

  click(rail);
  const firstPanel = await screen.findByRole("dialog", { name: ordinary });
  await within(firstPanel).findByText("64% left");
  expect(within(firstPanel).getByText(/^Updated at /)).toHaveAttribute(
    "datetime",
    timestamp,
  );

  click(rail);
  await waitFor(() => {
    return expect(firstPanel).not.toBeInTheDocument();
  });

  click(rail);
  const secondPanel = await screen.findByRole("dialog", { name: ordinary });
  await within(secondPanel).findByText("41% left");
});

test.each([
  {
    id: "sidebar-subscription-usage-004",
    balance: 0,
    unlimited: false,
    label: "0",
  },
  {
    id: "sidebar-subscription-usage-006",
    balance: null,
    unlimited: true,
    label: "Unlimited",
  },
  {
    id: "sidebar-subscription-usage-007",
    balance: 0.0001,
    unlimited: false,
    label: "< 0.01",
  },
])(
  "$id Exhausted weekly ChatGPT usage reports provider credit $label",
  async ({ balance, unlimited, label }) => {
    context.mocks.data.personalModelProviders([
      account(
        "ChatGPT",
        { weekly: quota(0, 168), fiveHour: null },
        { subscriptionCredits: { balance, unlimited } },
      ),
    ]);
    await visit();
    const { panel } = await preview(low);
    const provider = within(panel).getByRole("region", {
      name: "ChatGPT usage",
    });
    expect(within(provider).getByRole("meter")).toHaveAttribute(
      "aria-valuenow",
      "0",
    );
    expect(
      within(provider).getByText("Credits").nextElementSibling?.textContent,
    ).toBe(label);
  },
);
test.each([
  { id: "sidebar-subscription-usage-016", provider: "ChatGPT" },
  { id: "sidebar-subscription-usage-017", provider: "Claude" },
] as const)(
  "$id $provider warns on its limiting quota and opens its settings",
  async ({ provider }) => {
    const windows =
      provider === "ChatGPT"
        ? { weekly: quota(12, 168), fiveHour: null }
        : { fiveHour: quota(12, 5), weekly: quota(85, 168) };
    context.mocks.data.personalModelProviders([account(provider, windows)]);
    await visit();
    const { rail, panel } = await preview(low);
    expect(rail).toHaveAccessibleDescription(provider + ": 12% left");
    expect(within(panel).getByText("12% left")).toBeInTheDocument();
    click(rail);
    await waitFor(() => {
      return expect(panel).not.toBeInTheDocument();
    });
    click(rail);
    click(
      await action(
        provider + " usage",
        await screen.findByRole("dialog", { name: ordinary }),
      ),
    );
    await screen.findByText("Use more models");
  },
);
test("sidebar-subscription-usage-020 An unknown Claude weekly percentage keeps its missing-value label", async () => {
  context.mocks.data.personalModelProviders([
    account("Claude", {
      weekly: quota(null, 168, "2026-03-13T19:00:00Z"),
      fiveHour: null,
    }),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("Claude: Unknown");
  expect(within(panel).getByText("—")).toBeInTheDocument();
  expect(within(panel).queryByRole("meter")).toBeNull();
});
test("sidebar-subscription-usage-021 An exhausted five-hour window names its time to reset", async () => {
  mockNow(new Date("2026-03-10T00:48:00Z"), context.signal);
  context.mocks.data.personalModelProviders([
    account("Claude", {
      weekly: null,
      fiveHour: quota(0, 5, "2026-03-10T05:00:00Z"),
    }),
  ]);
  await visit();
  const { rail, panel } = await preview(low);
  expect(rail).toHaveAccessibleDescription("Claude: Limit reached");
  expect(within(panel).getByRole("meter")).toHaveAttribute(
    "aria-valuenow",
    "0",
  );
  expect(within(panel).getByText("Limit reached")).toBeInTheDocument();
  expect(within(panel).getByText("Resets in 4h 12m")).toBeInTheDocument();
});
test("Me and the desktop sidebar share one Codex reset confirmation", async () => {
  context.mocks.data.personalModelProviders([
    account(
      "ChatGPT",
      { weekly: quota(0, 168), fiveHour: null },
      { subscriptionResetCredits: 2, subscriptionResetSupported: true },
    ),
  ]);
  await setupPage({
    context,
    path: "/me",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  await expect(action(low)).resolves.toBeInTheDocument();
  click(await action("Reset usage"));
  await expect(
    screen.findAllByText("Reset Codex usage?"),
  ).resolves.toHaveLength(1);
  const dialog = screen.getByRole("dialog", { name: "Reset Codex usage?" });
  click(await action("Cancel", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(screen.getByRole("heading", { name: "Me" })).toBeInTheDocument();
});
test("sidebar-subscription-usage-012 Reset keeps confirmation locked until the refreshed weekly percentage arrives", async () => {
  const refresh = context.mocks.deferred<void>(),
    pending = context.mocks.deferred<void>();
  let reset = false;
  context.mocks.api(
    personalModelProvidersByTypeContract.resetSubscriptionUsage,
    ({ respond, params }) => {
      expect(params.type).toBe("codex-oauth-token");
      reset = true;
      return respond(200, { outcome: "reset" });
    },
  );
  const exhausted = account(
    "ChatGPT",
    { weekly: quota(0, 168), fiveHour: null },
    { subscriptionResetCredits: 2, subscriptionResetSupported: true },
  );
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (reset) {
        if (!pending.settled()) {
          pending.resolve();
        }
        await refresh.promise;
      }
      return respond(200, {
        modelProviders: [
          reset
            ? {
                ...exhausted,
                subscriptionUsage: { weekly: quota(100, 168), fiveHour: null },
                subscriptionResetCredits: 1,
              }
            : exhausted,
        ],
      });
    },
  );
  await visit();
  const { rail, panel } = await preview(low);
  click(await action("Reset usage", panel));
  const confirm = await screen.findByRole("dialog", {
    name: "Reset Codex usage?",
  });
  click(await action("Reset usage", confirm));
  await pending.promise;
  expect(confirm).toBeInTheDocument();
  await expect(action("Cancel", confirm)).resolves.toBeDisabled();
  refresh.resolve();
  await waitFor(() => {
    return expect(confirm).not.toBeInTheDocument();
  });
  expect(rail).toHaveFocus();
  click(rail);
  await screen.findByText("100% left");
});
test("sidebar-subscription-usage-001 Both accounts retain their own windows and New York reset dates across keyboard navigation", async () => {
  mockNow(new Date(timestamp), context.signal);
  vi.stubEnv("TZ", "America/New_York");
  context.signal.addEventListener(
    "abort",
    () => {
      return vi.unstubAllEnvs();
    },
    { once: true },
  );
  context.mocks.data.userPreferences({
    timezone: "America/New_York",
    locale: "en-US",
  });
  const thursday = "2026-03-12T15:00:00Z",
    friday = "2026-03-13T19:00:00Z";
  context.mocks.data.personalModelProviders([
    account("Claude", {
      fiveHour: quota(88, 5, thursday),
      weekly: quota(76, 168, friday),
    }),
    account("ChatGPT", { fiveHour: null, weekly: quota(55, 168, friday) }),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription(/ChatGPT: 55% left/);
  expect(rail).toHaveAccessibleDescription(/Claude: 76% left/);
  const codex = within(panel).getByRole("region", { name: "ChatGPT usage" }),
    claude = within(panel).getByRole("region", { name: "Claude usage" });
  expect(within(codex).getByRole("meter")).toHaveAttribute(
    "aria-valuenow",
    "55",
  );
  expect(within(claude).getAllByRole("meter")).toHaveLength(2);
  expect(
    within(claude).getByRole("meter", {
      name: "Claude 5-hour limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "88");
  expect(
    within(claude).getByRole("meter", {
      name: "Claude Weekly limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "76");
  expect(within(codex).getByText("55% left")).toBeInTheDocument();
  expect(within(claude).getByText("88% left")).toBeInTheDocument();
  expect(within(claude).getByText("76% left")).toBeInTheDocument();
  const user = userEvent.setup({ delay: null });
  const codexTarget = await action("ChatGPT usage", codex);
  codexTarget.focus();
  await screen.findByText(/Mar 13, 2026.*3:00 PM EDT/u);
  const target = await action("Claude usage", claude);
  target.focus();
  await screen.findByText(/Mar 12, 2026.*11:00 AM EDT/u);
  await screen.findByText(/Mar 13, 2026.*3:00 PM EDT/u);
  click(target);
  await screen.findByText("Use more models");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(rail).toHaveFocus();
  });
  expect(screen.queryByRole("dialog")).toBeNull();
  await user.keyboard("{Enter}");
  await screen.findByRole("dialog", { name: ordinary });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(rail).toHaveFocus();
  });
  await user.keyboard(" ");
  const again = await screen.findByRole("dialog", { name: ordinary });
  const chatgpt = await action("ChatGPT usage", again);
  chatgpt.focus();
  await user.keyboard("{Enter}");
  await screen.findByText("Use more models");
});
function robinBalance() {
  context.mocks.data.org({ role: "admin" });
  setBilling(context, () => {
    return billing("pro", { credits: 12_500 });
  });
}
test("sidebar-subscription-usage-015 Robin stays signed in on Workflows while provider usage rejects the saved session", async () => {
  robinBalance();
  context.mocks.data.userPreferences({ locale: null });
  mockedClerk.signOut.mockImplementation(() => {
    context.mocks.clerk().sessionSignedOut(true);
    return Promise.resolve();
  });
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(401, {
      error: { code: "UNAUTHORIZED", message: "Session expired at provider" },
    });
  });
  await visit();
  click(await action("Robin"));
  const menu = await screen.findByRole("menu");
  await within(menu).findByText("12,500 credits");
  expect(location.pathname).toBe("/workflows");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await action("Models", settings));
  await within(settings).findByText("Couldn’t load your accounts.");
  expect(location.pathname).toBe("/workflows");
  click(await action("Close", settings));
  click(await action("Robin"));
  const signedIn = await screen.findByRole("menu");
  await within(signedIn).findByText("12,500 credits");
});
test("sidebar-subscription-usage-019 An account without linked providers still shows its 12,500-credit balance", async () => {
  robinBalance();
  context.mocks.data.personalModelProviders([]);
  await visit();
  click(await action("Robin"));
  const menu = await screen.findByRole("menu");
  const balance = await within(menu).findByText("12,500 credits");
  expect(balance).toBeInTheDocument();
});

test("Four subscriptions show the Google AI quota windows and the active Grok monthly limit", async () => {
  context.mocks.data.personalModelProviders([
    account("ChatGPT", { weekly: quota(55, 168), fiveHour: null }),
    account("Claude", { weekly: quota(65, 168), fiveHour: quota(91, 5) }),
    account(
      "Google AI",
      { weekly: quota(12, 168), fiveHour: quota(78, 5) },
      {
        planType: "ultra",
      },
    ),
    {
      ...grokAccount,
      subscriptionUsage: {
        fiveHour: null,
        weekly: null,
        monthly: { ...quota(48, 0), windowSeconds: null },
      },
    },
  ]);
  await visit();
  const { rail, panel } = await preview(low);
  expect(rail).toHaveAccessibleDescription(
    "ChatGPT: 55% left; Claude: 65% left; Google AI Ultra: 12% left; Grok: 48% left",
  );
  const grok = within(panel).getByRole("region", { name: "Grok usage" });
  expect(
    within(grok).getByRole("meter", { name: /monthly limit/i }),
  ).toHaveAttribute("aria-valuenow", "48");
  const group = within(panel).getByRole("region", {
    name: "Google AI Ultra usage",
  });
  expect(
    within(group).getByRole("meter", { name: /5-hour limit/i }),
  ).toHaveAttribute("aria-valuenow", "78");
  expect(
    within(group).getByRole("meter", { name: /weekly limit/i }),
  ).toHaveAttribute("aria-valuenow", "12");
});

test("Connected subscriptions stay visible without quota and ignore a previous account's low balance", async () => {
  context.mocks.data.personalModelProviders([
    account("ChatGPT", null),
    account("Claude", null),
    account("Google AI", null),
    {
      ...grokAccount,
      id: crypto.randomUUID(),
      isActive: false,
      createdAt: timestamp,
      subscriptionUsage: { fiveHour: null, weekly: quota(3, 168) },
    },
    grokAccount,
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription(
    "ChatGPT: Unknown; Claude: Unknown; Google AI: Unknown; Grok: Unknown",
  );
  expect(within(panel).getAllByText("Usage unavailable")).toHaveLength(4);
  expect(within(panel).queryByRole("meter")).toBeNull();
});

test("Grok usage moves from a partial report to exhaustion and then an elapsed month", async () => {
  mockNow(new Date(timestamp), context.signal);
  const resetAt = new Date(2026, 3, 1, 9).toISOString();
  const account = {
    ...grokAccount,
    planType: "Pro",
    subscriptionUsageCachedAt: timestamp,
  };
  context.mocks.data.personalModelProviders([
    { ...account, subscriptionNextResetAt: resetAt },
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("Grok: Unknown");
  const usage = within(panel);
  expect(usage.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    timestamp,
  );
  expect(usage.queryByRole("meter")).toBeNull();
  const target = await action("Grok usage", panel);
  target.focus();
  await screen.findByText(/Apr 1, 2026/u);

  context.mocks.data.personalModelProviders([
    {
      ...account,
      subscriptionUsage: {
        fiveHour: null,
        weekly: null,
        monthly: { ...quota(null, 0), windowSeconds: null },
      },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await usage.findByRole("img", {
    name: "Grok Monthly limit remaining: Unknown",
  });
  expect(usage.queryByRole("meter")).toBeNull();
  expect(rail).toHaveAccessibleName(ordinary);

  const period = {
    fiveHour: null,
    weekly: null,
    monthly: { ...quota(0, 0, resetAt), windowSeconds: null },
  };
  context.mocks.data.personalModelProviders([
    { ...account, subscriptionUsage: period },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await usage.findByText("Limit reached");
  expect(rail).toHaveAccessibleName(low);
  expect(usage.getByRole("meter", { name: /Monthly limit/u })).toHaveAttribute(
    "aria-valuenow",
    "0",
  );
  expect(findAction("Reset usage", panel)).toBeUndefined();

  mockNow(new Date(resetAt), context.signal);
  context.mocks.data.personalModelProviders([
    {
      ...account,
      subscriptionUsage: null,
      subscriptionUsageBeforeReset: { ...period, observedAt: timestamp },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await usage.findByText("Reset time passed");
  expect(rail).toHaveAccessibleName(ordinary);
  expect(rail).toHaveAccessibleDescription("Grok: Reset time passed");
  expect(usage.queryByRole("meter")).toBeNull();
});

test("The sidebar uses only active accounts even when an older or standby account comes first", async () => {
  context.mocks.data.personalModelProviders([
    {
      ...grokAccount,
      isActive: false,
      subscriptionUsage: { fiveHour: null, weekly: quota(1, 168) },
    },
    account(
      "Claude",
      { weekly: quota(65, 168), fiveHour: quota(91, 5) },
      { isActive: true, createdAt: "2026-03-02T00:00:00Z" },
    ),
    account(
      "ChatGPT",
      { weekly: quota(30, 168), fiveHour: null },
      { isActive: false, createdAt: "2026-03-01T00:00:00Z" },
    ),
    account(
      "ChatGPT",
      { weekly: quota(99, 168), fiveHour: null },
      { isActive: true, createdAt: "2026-03-03T00:00:00Z" },
    ),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription(
    "ChatGPT: 99% left; Claude: 65% left",
  );
  const codex = within(panel).getByRole("region", { name: "ChatGPT usage" });
  expect(within(codex).getByRole("meter")).toHaveAttribute(
    "aria-valuenow",
    "99",
  );
});

test("An elapsed ChatGPT week stays visible while the hidden five-hour window is live", async () => {
  const weeklyReset = "2026-03-10T05:00:00Z";
  const shortReset = "2026-03-10T07:00:00Z";
  mockNow(new Date(weeklyReset), context.signal);
  const fiveHour = quota(3, 5, shortReset);
  context.mocks.data.personalModelProviders([
    account(
      "ChatGPT",
      { weekly: null, fiveHour },
      {
        subscriptionUsageBeforeReset: {
          observedAt: timestamp,
          weekly: quota(0, 168, weeklyReset),
          fiveHour,
        },
        subscriptionResetPeriod: "5-hour window",
        subscriptionNextResetAt: shortReset,
        subscriptionResetCredits: 1,
      },
    ),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: Reset time passed");
  const usage = within(panel);
  expect(usage.getByText("Reset time passed")).toBeInTheDocument();
  expect(usage.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    timestamp,
  );
  expect(usage.queryByRole("meter")).toBeNull();
  expect(findAction("Reset usage", panel)).toBeUndefined();
});

test("A ChatGPT plan with only a short window reports missing weekly usage without a timestamp", async () => {
  const resetAt = "2026-03-10T09:00:00Z";
  mockNow(new Date(timestamp), context.signal);
  const short = { weekly: null, fiveHour: quota(100, 5, resetAt) };
  const chatgpt = account("ChatGPT", short);
  context.mocks.data.personalModelProviders([chatgpt]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: Unknown");
  const codex = within(panel).getByRole("region", { name: "ChatGPT usage" });
  expect(
    within(codex).getByText("Weekly usage unavailable"),
  ).toBeInTheDocument();
  expect(within(codex).queryByText(/^Updated at /)).toBeNull();

  mockNow(new Date(resetAt), context.signal);
  context.mocks.data.personalModelProviders([
    {
      ...chatgpt,
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
      subscriptionUsageBeforeReset: { ...short, observedAt: timestamp },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await within(codex).findByText("Usage unavailable");
  expect(within(codex).queryByText(/^Updated at /)).toBeNull();
});

test.each(["hourly", "daily", "5-hour window"] as const)(
  "A ChatGPT %s fallback reset without live usage reports usage unavailable",
  async (subscriptionResetPeriod) => {
    mockNow(new Date(timestamp), context.signal);
    context.mocks.data.personalModelProviders([
      account("ChatGPT", null, {
        subscriptionCredits: null,
        subscriptionResetPeriod,
        subscriptionNextResetAt: "2026-03-17T00:00:00Z",
      }),
    ]);
    await visit();
    const { rail, panel } = await preview(ordinary);
    expect(rail).toHaveAccessibleDescription("ChatGPT: Unknown");
    const codex = within(panel).getByRole("region", { name: "ChatGPT usage" });
    expect(within(codex).getByText("Usage unavailable")).toBeInTheDocument();
    expect(within(codex).queryByText("Weekly limit")).toBeNull();
    expect(within(codex).queryByRole("meter")).toBeNull();
  },
);

test("A weekly ChatGPT fallback reset preserves the weekly row and tooltip without live percentages", async () => {
  mockNow(new Date(timestamp), context.signal);
  context.mocks.data.userPreferences({
    timezone: "UTC",
    locale: "en-US",
  });
  context.mocks.data.personalModelProviders([
    account("ChatGPT", null, {
      subscriptionCredits: null,
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: "2026-03-17T00:00:00Z",
    }),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: Unknown");
  const codex = within(panel).getByRole("region", { name: "ChatGPT usage" });
  expect(within(codex).getByText("Weekly limit")).toBeInTheDocument();
  expect(within(codex).getByText("—")).toBeInTheDocument();
  expect(within(codex).queryByRole("meter")).toBeNull();
  expect(
    within(codex).getByRole("img", {
      name: "ChatGPT Weekly limit remaining: Unknown",
    }),
  ).toBeInTheDocument();
  const target = await action("ChatGPT usage", codex);
  target.focus();
  await screen.findByText(/Mar 17, 2026/u);
});

test("Live weekly ChatGPT percentages take precedence over a non-weekly reset period", async () => {
  mockNow(new Date(timestamp), context.signal);
  context.mocks.data.personalModelProviders([
    account(
      "ChatGPT",
      { weekly: quota(55, 168), fiveHour: null },
      {
        subscriptionCredits: null,
        subscriptionResetPeriod: "hourly",
        subscriptionNextResetAt: "2026-03-10T05:48:00Z",
      },
    ),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: 55% left");
  const codex = within(panel).getByRole("region", { name: "ChatGPT usage" });
  expect(within(codex).getByText("Weekly limit")).toBeInTheDocument();
  expect(within(codex).getByText("55% left")).toBeInTheDocument();
  expect(within(codex).getByRole("meter")).toHaveAttribute(
    "aria-valuenow",
    "55",
  );
});

test("Expired Google AI accounts without live usage are omitted from sidebar subscription usage", async () => {
  context.mocks.data.personalModelProviders([
    account("ChatGPT", { weekly: quota(55, 168), fiveHour: null }),
    account("Google AI", null, {
      needsReconnect: true,
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: "2026-03-17T00:00:00Z",
    }),
  ]);
  await visit();
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("ChatGPT: 55% left");
  expect(
    within(panel).queryByRole("region", { name: /Google AI/i }),
  ).toBeNull();
});

test.each([
  { grokEnabled: false, expectedCards: 3 },
  { grokEnabled: true, expectedCards: 4 },
])(
  "Account menu subscription skeleton renders $expectedCards rows when GrokSubscription is $grokEnabled",
  async ({ grokEnabled, expectedCards }) => {
    const staffOrg = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
    context.mocks.data.onboardingStatus({
      needsOnboarding: true,
      onboardingComplete: false,
    });
    const pendingList = context.mocks.deferred<void>();
    context.mocks.api(
      personalModelProvidersMainContract.list,
      async ({ respond }) => {
        await pendingList.promise;
        return respond(200, { modelProviders: [] });
      },
    );
    await setupPage({
      context,
      path: "/onboarding",
      featureSwitches: {
        [FeatureSwitchKey.GrokSubscription]: grokEnabled,
      },
      auth: {
        user: { id: "user_antigravity_pilot", fullName: "Test User" },
        organization: {
          activeOrg: { id: staffOrg, name: "Staff" },
          memberships: [{ id: staffOrg }],
        },
      },
    });
    click(await action("Test User"));
    const menu = await screen.findByRole("menu");
    const container = await within(menu).findByTestId(
      "account-menu-subscriptions",
    );
    const skeletonList = container.firstElementChild;
    expect(skeletonList).toHaveAttribute("aria-hidden", "true");
    expect(skeletonList?.children).toHaveLength(expectedCards);
    pendingList.resolve();
    await waitFor(() => {
      return expect(
        within(menu).queryByTestId("account-menu-subscriptions"),
      ).toBeNull();
    });
  },
);

test("Claude model-scoped weekly limit renders a dedicated meter and tooltip without lowering overall sidebar summary", async () => {
  mockNow(new Date(timestamp), context.signal);
  vi.stubEnv("TZ", "UTC");
  context.signal.addEventListener(
    "abort",
    () => {
      return vi.unstubAllEnvs();
    },
    { once: true },
  );
  context.mocks.data.userPreferences({ timezone: "UTC", locale: "en-US" });
  const thursday = "2026-03-12T15:00:00Z";
  const friday = "2026-03-13T19:00:00Z";
  const saturday = "2026-03-14T18:00:00Z";
  context.mocks.data.personalModelProviders([
    account("Claude", {
      fiveHour: quota(88, 5, thursday),
      weekly: quota(76, 168, friday),
      modelWindows: [
        {
          key: "fable",
          label: "Fable",
          ...quota(0, 168, saturday),
        },
      ],
    }),
  ]);
  await visit();

  // Exhausted Fable must not switch the collapsed rail into low-usage warning
  // or misreport overall Claude remaining percentage.
  const { rail, panel } = await preview(ordinary);
  expect(rail).toHaveAccessibleDescription("Claude: 76% left");

  const claude = within(panel).getByRole("region", { name: "Claude usage" });
  expect(within(claude).getAllByRole("meter")).toHaveLength(3);
  expect(
    within(claude).getByRole("meter", {
      name: "Claude 5-hour limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "88");
  expect(
    within(claude).getByRole("meter", {
      name: "Claude Weekly limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "76");
  expect(
    within(claude).getByRole("meter", {
      name: "Claude Fable weekly limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "0");
  expect(within(claude).getByText("Fable weekly limit")).toBeInTheDocument();
  expect(within(claude).getByText("Limit reached")).toBeInTheDocument();

  const target = await action("Claude usage", claude);
  target.focus();
  await screen.findByText(/Mar 14, 2026.*6:00 PM UTC/u);
  await expect(
    screen.findAllByText("Fable weekly limit"),
  ).resolves.toHaveLength(2);
});

test("Exhausted overall Claude weekly quota clamps both 5-hour and model-scoped weekly meters to zero", async () => {
  mockNow(new Date(timestamp), context.signal);
  const thursday = "2026-03-12T15:00:00Z";
  const friday = "2026-03-13T19:00:00Z";
  context.mocks.data.personalModelProviders([
    account("Claude", {
      fiveHour: quota(80, 5, thursday),
      weekly: quota(0, 168, friday),
      modelWindows: [
        {
          key: "fable",
          label: "Fable",
          ...quota(45, 168, null),
        },
      ],
    }),
  ]);
  await visit();

  const { panel } = await preview(low);
  const claude = within(panel).getByRole("region", { name: "Claude usage" });
  expect(
    within(claude).getByRole("meter", {
      name: "Claude 5-hour limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "0");
  expect(
    within(claude).getByRole("meter", {
      name: "Claude Weekly limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "0");
  expect(
    within(claude).getByRole("meter", {
      name: "Claude Fable weekly limit remaining",
    }),
  ).toHaveAttribute("aria-valuenow", "0");
});

test("The single sidebar keeps the subscription ring beside the user and billing inside the account menu", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
      return respond(200, {
        modelProviders: [
          account("ChatGPT", { weekly: quota(82, 168), fiveHour: null }),
        ],
      });
    },
  );
  await setupPage({
    context,
    path: "/workflows?sb_type=devices",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
    auth: {
      user: { id: "robin", fullName: "Robin", email: "robin@example.org" },
    },
  });
  const user = await action("Robin");
  const mcp = await action("Connect MCP");
  const footer = user.closest("footer");
  if (!footer) {
    throw new Error("Expected sidebar footer");
  }
  await started.promise;
  const placeholder = await action(manage, footer);
  expect(placeholder).toHaveAttribute("aria-haspopup", "dialog");
  expect(placeholder).not.toHaveAttribute("aria-describedby");
  expect(queryAllByRoleFast("button", footer)).toStrictEqual([
    user,
    mcp,
    placeholder,
  ]);

  release.resolve();
  const ring = await action(ordinary);
  expect(queryAllByRoleFast("button", footer)).toStrictEqual([user, mcp, ring]);
  expect(footer).toHaveTextContent("Robin");
  expect(footer).not.toHaveTextContent(/pro|credit/iu);
  const { panel } = await preview(ordinary);
  await expect(
    within(panel).findByText("ChatGPT"),
  ).resolves.toBeInTheDocument();
});

test("An unconnected sidebar subscription ring keeps its slot and opens model settings directly", async () => {
  context.mocks.data.personalModelProviders([]);
  await setupPage({
    context,
    path: "/workflows?sb_type=devices",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
    auth: {
      user: { id: "robin", fullName: "Robin", email: "robin@example.org" },
    },
  });
  const userButton = await action("Robin");
  const mcp = await action("Connect MCP");
  const footer = userButton.closest("footer");
  if (!footer) {
    throw new Error("Expected sidebar footer");
  }
  const manageButton = await action(manage, footer);
  expect(queryAllByRoleFast("button", footer)).toStrictEqual([
    userButton,
    mcp,
    manageButton,
  ]);
  expect(manageButton).toHaveAttribute("aria-haspopup", "dialog");
  expect(manageButton).not.toHaveAttribute("aria-describedby");
  expect(
    document.getElementById("sidebar-subscription-ring-summary"),
  ).toBeNull();

  const user = userEvent.setup({ delay: null });
  await user.hover(manageButton);
  await expect(screen.findByText(manage)).resolves.toBeInTheDocument();
  await user.unhover(manageButton);

  manageButton.focus();
  await user.keyboard("{Enter}");
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText("Use more models");
  expect(screen.queryByRole("dialog", { name: ordinary })).toBeNull();

  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(manageButton).toHaveFocus();
  });

  click(manageButton);
  const reopened = await screen.findByRole("dialog", { name: "Settings" });
  await within(reopened).findByText("Use more models");
});

test("The collapsed rail renders the placeholder subscription ring and opens model settings while usage loads", async () => {
  const started = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (!started.settled()) {
        started.resolve();
      }
      await pending.promise;
      return respond(200, { modelProviders: [] });
    },
  );
  await visit();
  await started.promise;

  const rail = await screen.findByTestId("labeled-nav-rail");
  const manageButton = await action(manage, rail);
  const accountButton = await action("Robin", rail);
  expect(manageButton).toAppearBefore(accountButton);
  expect(manageButton).not.toHaveAttribute("aria-describedby");

  click(manageButton);
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText("Use more models");
  pending.resolve();
});
