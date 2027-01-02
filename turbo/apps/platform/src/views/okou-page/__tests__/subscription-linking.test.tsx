import { screen, within, waitFor } from "@testing-library/react";
import { test, expect } from "vitest";
import {
  setupPage,
  click,
  fill,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import userEvent from "@testing-library/user-event";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  antigravityAccount,
  grokAccount,
  personalAccount,
  serveClaudeLogin,
  serveCodexLogin,
  approvalUrl,
  usageWindow,
} from "./personal-account-settings-fixtures.ts";
import { buildRunModel } from "./chat-model-builders.ts";
import { findComposer } from "./chat-message-experience-test-helpers.ts";
import { composerModelTrigger } from "./chat-composer-test-helpers.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
} from "./chat-model-panel-test-helpers.ts";
const context = testContext();
const subscriptionScopeNotice =
  "Your subscription is used only to run your tasks on your Okou cloud computer.";

async function home(switches?: Partial<Record<FeatureSwitchKey, boolean>>) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
      [FeatureSwitchKey.GrokSubscription]: false,
      ...switches,
    },
  });
  return findComposer();
}
async function accountMenu() {
  click(await findAction("button", "Test User"));
  return screen.findByRole("menu");
}
function codexAccount(needsReconnect = false) {
  return personalAccount("ChatGPT", 1, {
    needsReconnect,
    subscriptionUsage: {
      fiveHour: usageWindow(0, 18_000),
      weekly: usageWindow(70, 604_800),
    },
  });
}
function linked(needsReconnect = false) {
  const member = codexAccount(needsReconnect);
  context.mocks.data.personalModelProviders([member]);
  context.mocks.data.availableRunModels([
    buildRunModel({ model: null }),
    buildRunModel({
      model: "gpt-6-luna",
      modelLabel: "GPT 6 Luna",
      providerType: "codex-oauth-token",
      modelProviderId: member.id,
    }),
  ]);
  return member;
}
async function plans() {
  click(await findAction("button", "Use more models"));
  return screen.findByRole("menu", { name: "Use more models" });
}
test("subscription-linking-001 the composer offers Auto credits and all eligible personal plans", async () => {
  await home();
  await expect(
    screen.findByLabelText("Explore Okou capabilities"),
  ).resolves.toBeInTheDocument();
  const menu = within(await plans());
  expect(
    menu.getByLabelText("Okou", { selector: '[role="menuitemradio"]' }),
  ).toHaveAccessibleDescription("Uses Okou credits");
  expect(
    menu.getByLabelText("Claude", { selector: '[role="menuitem"]' }),
  ).toHaveAccessibleDescription("Pro or Max");
  expect(
    menu.getByLabelText("ChatGPT (Codex)", { selector: '[role="menuitem"]' }),
  ).toHaveAccessibleDescription("Plus, Pro or Business");
  expect(
    menu.getByLabelText("Google AI", { selector: '[role="menuitem"]' }),
  ).toHaveAccessibleDescription("Pro or Ultra");
  expect(menu.getByText("Run on your own plan")).toBeVisible();
  expect(menu.queryByLabelText("Grok")).toBeNull();
});
test("subscription-linking-010 Google AI opens the Antigravity sign-in for a new member", async () => {
  const browserUrl = "https://accounts.google.com/o/oauth2/v2/auth?state=test";
  context.mocks.api(antigravityDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "google-sign-in",
      type: "antigravity",
      status: "pending",
      browserUrl,
      expiresIn: 900,
    });
  });
  await home();
  click(
    within(await plans()).getByLabelText("Google AI", {
      selector: '[role="menuitem"]',
    }),
  );
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await expect(
    findAction("link", "Continue with Google", dialog),
  ).resolves.toHaveAttribute("href", browserUrl);
  expect(within(dialog).getByText(subscriptionScopeNotice)).toBeInTheDocument();
});
test("subscription-linking-002 completing Codex returns to Auto without replacing the draft", async () => {
  serveCodexLogin(context);
  const approved = context.mocks.deferred<void>();
  context.mocks.api(codexDeviceAuthContract.complete, async ({ respond }) => {
    await approved.promise;
    return respond(200, {
      status: "complete",
      created: true,
      provider: linked(),
    });
  });
  const composer = await home();
  await fill(composer, "Keep this draft");
  click(
    within(await plans()).getByLabelText("ChatGPT (Codex)", {
      selector: '[role="menuitem"]',
    }),
  );
  const dialog = await screen.findByRole("dialog", { name: "Connect Codex" });
  await within(dialog).findByText("PLAN-8261");
  expect(within(dialog).getByText(subscriptionScopeNotice)).toBeInTheDocument();
  expect(
    within(dialog).getByText("codex login --device-auth"),
  ).toBeInTheDocument();
  expect(
    within(dialog).getByText(
      /Continue only if you started this login in Codex/,
    ),
  ).toBeInTheDocument();
  approved.resolve();
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  await expect(composerModelTrigger("Okou")).resolves.toBeEnabled();
  expect(composer).toHaveTextContent("Keep this draft");
  expect(
    screen.queryByLabelText("Use more models", { selector: "button" }),
  ).toBeNull();
  expect(within(await accountMenu()).queryByText("Use more models")).toBeNull();
});
test("a late Grok cancellation cannot re-enable Codex in Me while the approved account is loading", async () => {
  servePendingGrokLogin();
  const cancel = holdGrokCancellation();
  serveCodexLogin(context);
  const approval = context.mocks.deferred<void>();
  const refresh = context.mocks.deferred<void>();
  const member = codexAccount();
  let connected = false;
  let refreshes = 0;
  context.mocks.api(codexDeviceAuthContract.complete, async ({ respond }) => {
    await approval.promise;
    connected = true;
    return respond(200, {
      status: "complete",
      created: true,
      provider: member,
    });
  });
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (connected) {
        refreshes++;
        await refresh.promise;
      }
      return respond(200, { modelProviders: connected ? [member] : [] });
    },
  );
  await setupPage({
    context,
    path: "/me",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
      [FeatureSwitchKey.GrokSubscription]: true,
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
  const entry = await findAction("button", "Use more models");
  click(entry);
  click(await screen.findByText("Grok"));
  const grok = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(grok).findByText(grokSession.verificationCode);
  click(getAction("button", "Close", grok));
  await waitFor(() => {
    expect(grok).not.toBeInTheDocument();
  });
  click(entry);
  const otherPlan = await screen.findByText("ChatGPT (Codex)");
  expect(screen.queryByText("Grok")).toBeNull();
  click(otherPlan);
  const dialog = await screen.findByRole("dialog", { name: "Connect Codex" });
  await within(dialog).findByText("PLAN-8261");
  approval.resolve();
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(refreshes).toBe(1);
  });
  cancel.resolve();
  await waitFor(() => {
    expect(refreshes).toBe(2);
  });
  click(entry);
  const menu = await screen.findByRole("menu");
  const codex = await within(menu).findByText("ChatGPT (Codex)");
  expect(codex.closest('[role="menuitem"]')).toHaveAttribute(
    "aria-disabled",
    "true",
  );
  refresh.resolve();
  await waitFor(() => {
    expect(entry).not.toBeInTheDocument();
  });
});
test("subscription-linking-009 explains a Codex region restriction inside the sign-in dialog", async () => {
  const start = context.mocks.deferred<void>();
  context.mocks.api(codexDeviceAuthContract.start, async ({ respond }) => {
    await start.promise;
    return respond(400, {
      error: {
        code: "CODEX_UNSUPPORTED_REGION",
        message: "Region unsupported",
      },
    });
  });
  await home();
  click(
    within(await plans()).getByLabelText("ChatGPT (Codex)", {
      selector: '[role="menuitem"]',
    }),
  );
  const dialog = await screen.findByRole("dialog", { name: "Connect Codex" });
  await expect(
    within(dialog).findByText("starting cloud sandbox"),
  ).resolves.toBeInTheDocument();
  expect(
    within(dialog).getByText("codex login --device-auth"),
  ).toBeInTheDocument();
  expect(queryAllByRoleFast("link", dialog)).toHaveLength(0);
  start.resolve();
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "This subscription is unavailable in your current region.",
  );
  expect(within(dialog).queryByText("starting cloud sandbox")).toBeNull();
});
test("subscription-linking-003 linked and unlinked plan groups stay visible before authorizing the other plan", async () => {
  linked();
  serveClaudeLogin(context);
  await home();
  click(await composerModelTrigger("Okou"));
  const panel = within(
    await screen.findByRole("dialog", { name: "Chat models" }),
  );
  expect(panel.getByText("Your ChatGPT plan")).toBeVisible();
  expect(panel.getByText("Your Claude plan")).toBeVisible();
  click(panel.getByLabelText("Claude", { selector: "button" }));
  const auth = await screen.findByRole("dialog", { name: "Connect Claude" });
  await expect(
    findAction("link", "Open Claude approval page", auth),
  ).resolves.toHaveAttribute("href", approvalUrl);
  expect(within(auth).getByText(subscriptionScopeNotice)).toBeInTheDocument();
});
test("subscription-linking-005 cancelling Claude approval keeps the account menu entry", async () => {
  serveClaudeLogin(context);
  await home();
  const menu = within(await accountMenu());
  click(menu.getByText("Use more models"));
  click(await screen.findByText("Claude", { exact: true }));
  const auth = await screen.findByRole("dialog", { name: "Connect Claude" });
  await expect(
    findAction("link", "Open Claude approval page", auth),
  ).resolves.toHaveAttribute("href", approvalUrl);
  click(getAction("button", "Close", auth));
  await waitFor(() => {
    return expect(auth).not.toBeInTheDocument();
  });
  await expect(
    within(await accountMenu()).findByText("Use more models"),
  ).resolves.toBeVisible();
});
test("with the Builder onboarding switch on, the Claude code field sits under a visible label", async () => {
  serveClaudeLogin(context);
  await home({ [FeatureSwitchKey.DeveloperTaskOnboarding]: true });
  const menu = within(await accountMenu());
  click(menu.getByText("Use more models"));
  click(await screen.findByText("Claude", { exact: true }));
  const auth = await screen.findByRole("dialog", { name: "Connect Claude" });
  await expect(
    findAction("link", "Open Claude approval page", auth),
  ).resolves.toHaveAttribute("href", approvalUrl);
  expect(within(auth).getByText("Authorization code")).toBeInTheDocument();
  expect(auth).toHaveAccessibleDescription(
    expect.stringContaining(subscriptionScopeNotice),
  );
});
test("subscription-linking-007 expired Codex retains its picker and subscription usage entry", async () => {
  linked(true);
  await home();
  click(await composerModelTrigger("Okou"));
  const panel = await screen.findByRole("dialog", { name: "Chat models" });
  expect(within(panel).queryByText("Use more models")).toBeNull();
  await userEvent.setup().keyboard("{Escape}");
  const menu = await accountMenu();
  expect(within(menu).queryByText("Use more models")).toBeNull();
  await userEvent.setup().keyboard("{Escape}");
  click(
    await screen.findByLabelText(/^Subscription usage/u, {
      selector: "button",
    }),
  );
  await expect(
    screen.findByLabelText("ChatGPT usage", { selector: "section" }),
  ).resolves.toBeVisible();
});
test("subscription-linking-008 disabling linking preserves capability exploration", async () => {
  await home({
    [FeatureSwitchKey.SubscriptionLinkingEntry]: false,
    [FeatureSwitchKey.GrokSubscription]: true,
  });
  await expect(
    screen.findByLabelText("Explore Okou capabilities"),
  ).resolves.toBeInTheDocument();
  const menu = await accountMenu();
  expect(within(menu).queryByText("Use more models")).toBeNull();
  expect(
    screen.queryByLabelText("Use more models", { selector: "button" }),
  ).toBeNull();
});

const grokSession = Object.freeze({
  sessionToken: "grok-session",
  browserUrl: "https://accounts.x.ai/device",
  verificationCode: "GROK-8261",
  expiresIn: 300,
  interval: 5,
});

test("connecting Grok from the composer makes its models selectable without losing the draft", async () => {
  const approval = context.mocks.deferred<void>();
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    return respond(200, grokSession);
  });
  context.mocks.api(grokDeviceAuthContract.complete, async ({ respond }) => {
    await approval.promise;
    context.mocks.data.personalModelProviders([grokAccount]);
    context.mocks.data.availableRunModels([
      buildRunModel({
        model: "grok-4.7",
        modelLabel: "Grok 4.7",
        providerType: "grok",
        modelProviderId: grokAccount.id,
      }),
    ]);
    return respond(200, { status: "complete" });
  });
  const composer = await home({
    [FeatureSwitchKey.GrokSubscription]: true,
  });
  await fill(composer, "Keep this draft");
  const menu = within(await plans());
  const row = menu.getByLabelText("Grok", { selector: '[role="menuitem"]' });
  expect(row).toHaveAccessibleDescription("Device code");
  expect(within(row).getByAltText("")).toHaveAttribute(
    "src",
    expect.stringContaining("/settings/icons/grok-"),
  );
  click(row);
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(dialog).findByText(grokSession.verificationCode);
  expect(getAction("link", "Open approval page", dialog)).toHaveAttribute(
    "href",
    grokSession.browserUrl,
  );
  approval.resolve();
  await screen.findByText("Grok connected");
  const panel = await openModelPanel("Okou");
  click(await findModelOption("Grok 4.7", panel));
  await composerModelTrigger("Grok 4.7");
  await closeModelPanel();
  expect(composer).toHaveTextContent("Keep this draft");
  expect(
    screen.queryByLabelText("Use more models", { selector: "button" }),
  ).toBeNull();
  expect(within(await accountMenu()).queryByText("Use more models")).toBeNull();
});

test("Grok in the model panel retries its own sign-in and leaves the current model selected", async () => {
  const codex = linked();
  context.mocks.data.userModelPreference({
    selectedModel: "gpt-6-luna",
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
    updatedAt: null,
  });
  let connected = false;
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      // Google AI is linked, but its models haven't reached the picker yet.
      modelProviders: [
        codex,
        antigravityAccount({ id: "da000062-0000-4000-8000-000000000072" }),
        ...(connected ? [grokAccount] : []),
      ],
    });
  });
  let unavailable = true;
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    if (unavailable) {
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: "Unavailable" },
      });
    }
    return respond(200, grokSession);
  });
  context.mocks.api(grokDeviceAuthContract.complete, ({ respond }) => {
    connected = true;
    return respond(200, { status: "complete" });
  });
  await home({
    [FeatureSwitchKey.GrokSubscription]: true,
  });
  click(await composerModelTrigger("GPT 6 Luna"));
  const panel = await screen.findByRole("dialog", { name: "Chat models" });
  await within(panel).findByText("Your Grok plan");
  expect(within(panel).queryByLabelText("Google AI")).toBeNull();
  click(getAction("button", "Grok", panel));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(dialog).findByText("Unavailable");
  expect(panel).not.toBeInTheDocument();
  unavailable = false;
  click(getAction("button", "Sign in with Grok", dialog));
  await screen.findByText("Grok connected");
  click(await composerModelTrigger("GPT 6 Luna"));
  const reopened = within(
    await screen.findByRole("dialog", { name: "Chat models" }),
  );
  expect(reopened.getByText("Your ChatGPT plan")).toBeInTheDocument();
  expect(
    reopened.getByLabelText("Claude", { selector: "button" }),
  ).toBeEnabled();
  expect(reopened.queryByLabelText("Grok")).toBeNull();
});

function holdGrokCancellation() {
  const cancel = context.mocks.deferred<void>();
  context.mocks.api(grokDeviceAuthContract.cancel, async ({ respond }) => {
    await cancel.promise;
    return respond(200, { status: "cancelled" });
  });
  return cancel;
}

function servePendingGrokLogin() {
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    return respond(200, grokSession);
  });
  context.mocks.api(grokDeviceAuthContract.complete, ({ respond }) => {
    return respond(200, { status: "pending", interval: 5 });
  });
  context.mocks.api(grokDeviceAuthContract.cancel, ({ respond }) => {
    return respond(200, { status: "cancelled" });
  });
}

test("the model panel keeps linked accounts out of Connect when a Grok cancellation refresh fails", async () => {
  const codex = linked();
  const google = antigravityAccount();
  context.mocks.data.personalModelProviders([codex, google]);
  servePendingGrokLogin();
  await home({
    [FeatureSwitchKey.GrokSubscription]: true,
  });
  async function openPanel() {
    click(await composerModelTrigger("Okou"));
    const panel = within(
      await screen.findByRole("dialog", { name: "Chat models" }),
    );
    await panel.findByText("Your ChatGPT plan");
    return panel;
  }
  const panel = await openPanel();
  const grok = await panel.findByLabelText("Grok", { selector: "button" });
  expect(panel.queryByLabelText("Google AI")).toBeNull();
  click(grok);
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(dialog).findByText(grokSession.verificationCode);

  const cancel = holdGrokCancellation();
  const fail = context.mocks.deferred<void>();
  const refreshing = context.mocks.deferred<void>();
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      refreshing.resolve();
      await fail.promise;
      return respond(500, {
        error: {
          code: "INTERNAL_SERVER_ERROR",
          message: "Accounts unavailable",
        },
      });
    },
  );
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  const reopened = await openPanel();
  await expect(
    reopened.findByLabelText("Claude", { selector: "button" }),
  ).resolves.toBeEnabled();
  expect(reopened.queryByLabelText("Grok")).toBeNull();
  cancel.resolve();
  await refreshing.promise;
  await closeModelPanel();
  const refreshingPanel = await openPanel();
  expect(refreshingPanel.queryByLabelText("Grok")).toBeNull();
  expect(refreshingPanel.queryByLabelText("Google AI")).toBeNull();
  fail.resolve();
  await screen.findByText("Accounts unavailable");
  expect(refreshingPanel.queryByLabelText("Google AI")).toBeNull();

  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, { modelProviders: [codex, google] });
  });
  context.mocks.ably.trigger("runModelsChanged");
  await expect(
    refreshingPanel.findByLabelText("Grok", { selector: "button" }),
  ).resolves.toBeEnabled();
  expect(
    refreshingPanel.getByLabelText("Claude", { selector: "button" }),
  ).toBeEnabled();
  expect(refreshingPanel.queryByLabelText("Google AI")).toBeNull();
});

async function cancelGrokAndHoldRefresh() {
  servePendingGrokLogin();
  await home({ [FeatureSwitchKey.GrokSubscription]: true });
  click(await within(await plans()).findByText("Grok"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(dialog).findByText(grokSession.verificationCode);

  const cancel = holdGrokCancellation();
  const refreshing = context.mocks.deferred<void>();
  const refreshed = context.mocks.deferred<ModelProviderResponse[]>();
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (!refreshing.settled()) {
        refreshing.resolve();
      }
      return respond(200, { modelProviders: await refreshed.promise });
    },
  );
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  const menu = within(await plans());
  const claude = await menu.findByText("Claude");
  expect(menu.queryByText("Grok")).toBeNull();
  cancel.resolve();
  await refreshing.promise;
  expect(menu.queryByText("Grok")).toBeNull();
  return { menu, claude, refreshed };
}

test("after cancellation only Grok waits for the account refresh before offering sign-in again", async () => {
  const { menu, refreshed } = await cancelGrokAndHoldRefresh();
  refreshed.resolve([]);
  click(await menu.findByText("Grok"));
  const retry = await screen.findByRole("dialog", { name: "Connect Grok" });
  await expect(
    within(retry).findByText(grokSession.verificationCode),
  ).resolves.toBeInTheDocument();
});

test("choosing Claude while Grok cancellation refreshes accounts leaves only Claude open", async () => {
  serveClaudeLogin(context);
  const { claude, refreshed } = await cancelGrokAndHoldRefresh();
  click(claude);
  const dialog = await screen.findByRole("dialog", { name: "Connect Claude" });
  await expect(
    findAction("link", "Open Claude approval page", dialog),
  ).resolves.toHaveAttribute("href", approvalUrl);

  // The new usage indicator confirms the page applied the delayed response.
  refreshed.resolve([codexAccount()]);
  await screen.findByLabelText("Subscription usage", { selector: "button" });
  expect(screen.getByRole("dialog", { hidden: true })).toHaveAccessibleName(
    "Connect Claude",
  );
});

test.each(["account menu", "Me"])(
  "%s opens Grok alongside the other providers and allows cancellation",
  async (source) => {
    servePendingGrokLogin();
    await setupPage({
      context,
      path: source === "Me" ? "/me" : "/",
      featureSwitches: {
        [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
        [FeatureSwitchKey.GrokSubscription]: true,
        [FeatureSwitchKey.WorkspaceMode]: true,
      },
    });
    async function openMenu() {
      if (source === "Me") {
        click(await findAction("button", "Use more models"));
      } else {
        click(await within(await accountMenu()).findByText("Use more models"));
      }
      return screen.findByText("Grok");
    }
    const row = await openMenu();
    for (const title of ["Google AI", "ChatGPT (Codex)", "Claude"]) {
      expect(screen.getByText(title)).toBeInTheDocument();
    }
    click(row);
    const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
    await within(dialog).findByText(grokSession.verificationCode);
    click(getAction("button", "Close", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    await expect(openMenu()).resolves.toBeInTheDocument();
  },
);

test("a Grok-only member stays linked in Me when additions are off", async () => {
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, { modelProviders: [grokAccount] });
  });
  await setupPage({
    context,
    path: "/me?settings=model",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
      [FeatureSwitchKey.GrokSubscription]: false,
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
  const card = await screen.findByRole("region", { name: "Grok" });
  expect(within(card).getByText(grokAccount.accountEmail)).toBeInTheDocument();
  await userEvent.setup().keyboard("{Escape}");
  await waitFor(() => {
    expect(card).not.toBeInTheDocument();
  });
  expect(screen.getByRole("heading", { name: "Me" })).toBeInTheDocument();
  expect(screen.queryByText("Use more models")).toBeNull();
  const usage = await screen.findByRole("region", { name: "Grok usage" });
  expect(within(usage).getByText("Usage unavailable")).toBeInTheDocument();
  click(getAction("button", "Grok usage", usage));
  const models = await screen.findByRole("region", { name: "Grok" });
  expect(
    within(models).getByText(grokAccount.accountEmail),
  ).toBeInTheDocument();
});

test.each([
  {
    usageLabel: "Grok usage",
    groupLabel: "Grok",
    account: {
      ...grokAccount,
      planType: "Pro",
      subscriptionUsageCachedAt: "2026-12-01T09:00:00Z",
    },
    usage: {
      fiveHour: null,
      weekly: null,
      monthly: { ...usageWindow(71.5, 0), windowSeconds: null },
    },
    period: /Month remaining/u,
  },
  {
    usageLabel: "ChatGPT usage",
    groupLabel: "ChatGPT (Codex)",
    account: personalAccount("ChatGPT"),
    usage: {
      fiveHour: usageWindow(90, 18_000),
      weekly: usageWindow(71.5, 604_800),
    },
    period: /Week remaining/u,
  },
])(
  "$usageLabel keeps keyboard focus when a new observation identifies the period",
  async ({ usageLabel, groupLabel, account, usage, period }) => {
    context.mocks.data.personalModelProviders([account]);
    await setupPage({
      context,
      path: "/me",
      featureSwitches: {
        [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
        [FeatureSwitchKey.GrokSubscription]: false,
        [FeatureSwitchKey.WorkspaceMode]: true,
      },
    });
    const user = userEvent.setup();
    const entry = await findAction("button", usageLabel);
    entry.focus();
    await user.keyboard("{Enter}");
    const group = await screen.findByRole("region", { name: groupLabel });
    await user.click(within(group).getByText("Unknown"));
    await screen.findByRole("dialog", { name: "Unknown" });

    const observedAt = "2026-12-01T10:00:00Z";
    context.mocks.data.personalModelProviders([
      {
        ...account,
        subscriptionUsageCachedAt: observedAt,
        subscriptionUsage: usage,
      },
    ]);
    context.mocks.ably.trigger("runModelsChanged");
    const details = await screen.findByRole("dialog", { name: period });
    expect(within(details).getByText(/^Updated at /u)).toHaveAttribute(
      "datetime",
      observedAt,
    );
    expect(details).toHaveFocus();
    await user.keyboard("{Escape}");
    expect(
      within(group).getByLabelText(period, { selector: "button" }),
    ).toHaveFocus();
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(entry).toHaveFocus();
    });
    expect(within(entry).getByText("71.5% left")).toBeInTheDocument();
  },
);
