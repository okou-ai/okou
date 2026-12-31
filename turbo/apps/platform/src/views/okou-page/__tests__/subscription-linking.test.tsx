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
import {
  personalAccount,
  serveClaudeLogin,
  serveCodexLogin,
  approvalUrl,
  usageWindow,
} from "./personal-account-settings-fixtures.ts";
import { buildRunModel } from "./chat-model-builders.ts";
import { findComposer } from "./chat-message-experience-test-helpers.ts";
import { composerModelTrigger } from "./chat-composer-test-helpers.ts";
const context = testContext();
const subscriptionScopeNotice =
  "Your subscription is used only to run your tasks on your Okou cloud computer.";

async function home(enabled = true) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.SubscriptionLinkingEntry]: enabled },
  });
  return findComposer();
}
async function accountMenu() {
  click(await findAction("button", "Test User"));
  return screen.findByRole("menu");
}
function linked(needsReconnect = false) {
  const member = personalAccount("ChatGPT", 1, {
    needsReconnect,
    subscriptionUsage: {
      fiveHour: usageWindow(0, 18_000),
      weekly: usageWindow(70, 604_800),
    },
  });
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
test("subscription-linking-011 opting out hides Google AI without hiding other plans", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
      [FeatureSwitchKey.GeminiAntigravity]: false,
    },
  });
  const menu = within(await plans());
  expect(menu.queryByLabelText("Google AI")).toBeNull();
  expect(
    menu.getByLabelText("Claude", { selector: '[role="menuitem"]' }),
  ).toBeInTheDocument();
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
  await home(false);
  await expect(
    screen.findByLabelText("Explore Okou capabilities"),
  ).resolves.toBeInTheDocument();
  const menu = await accountMenu();
  expect(within(menu).queryByText("Use more models")).toBeNull();
  expect(
    screen.queryByLabelText("Use more models", { selector: "button" }),
  ).toBeNull();
});
