import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { recoveryPage, sol, luna } from "./model-recovery-account-fixtures.ts";
import { openModelPanel } from "./chat-model-panel-test-helpers.ts";
import {
  sendText,
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import {
  chatThreadMetadataContract,
  chatThreadModelSelectionContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { personalSubscriptionsContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { accountModels } from "./chat-account-model-fixture.ts";
import { connectedPersonalCodexProvider } from "./sidebar-account-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";

const context = testContext();

const card = () => {
  return screen.findByTestId("assistant-error-recovery");
};
test("chat-run-models-032 Auto is the first and only automatic choice above the selected subscription model", async () => {
  await recoveryPage(context, { selected: luna, live: true });
  const panel = await openModelPanel("GPT 5.6 Luna");
  const rows = within(panel).getAllByRole("radio");
  const choices = rows.map((r) => {
    return r.textContent?.trim();
  });
  expect(choices[0]).toMatch(/^Okou\b/);
  expect(
    choices.filter((name) => {
      return name?.match(/^Okou\b/);
    }),
  ).toHaveLength(1);
  expect(choices).toContain("GPT 5.6 Luna");
});
test("chat-run-models-042 The same two-row failure card gains its account details after classification", async () => {
  const gate = context.mocks.deferred<void>();
  await recoveryPage(context, { accountGate: gate.promise });
  const pending = await screen.findByTestId("assistant-error-card-loading"),
    shell = pending.closest('[data-testid="assistant-error-card-shell"]');
  expect(shell).toBeInTheDocument();
  const description = within(pending).getByTestId(
    "assistant-error-description",
  );
  expect(description).toHaveAttribute("aria-hidden", "true");
  expect(description.parentElement?.children).toHaveLength(2);
  gate.resolve();
  const settled = await card();
  expect(settled.closest('[data-testid="assistant-error-card-shell"]')).toBe(
    shell,
  );
  const subtitle = within(settled).getByTestId("assistant-error-description");
  expect(subtitle.parentElement?.children).toHaveLength(2);
  expect(subtitle).toBeVisible();
  expect(subtitle.previousElementSibling).toHaveTextContent(
    "Model provider limit reached",
  );
  expect(settled).toHaveTextContent("current@example.com");
  await expect(
    findFastControl("button", "Try again", settled),
  ).resolves.toBeEnabled();
});
test("chat-run-models-044 The recovery card for a newly failed run identifies its account and five-hour reset", async () => {
  const { lifecycle } = await recoveryPage(context, { live: true });
  await sendText("Check the new account quota");
  await screen.findByText("Check the new account quota");
  lifecycle.failRun("Current subscription limit reached", "usage_limit");
  const recovery = await card();
  expect(recovery).toHaveTextContent("current@example.com");
  expect(recovery).toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
  expect(
    within(recovery).getByTestId("assistant-error-description"),
  ).toBeVisible();
});
test("chat-run-models-047 The last reset credit applies to the current account before continuing", async () => {
  const { sent, reset, provider } = await recoveryPage(context);
  const recovery = await card();
  expect(recovery).toHaveTextContent("current@example.com");
  const details = await findFastControl("button", /details/i, recovery);
  click(details);
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("current@example.com");
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(sent).toStrictEqual([]);
  click(await findFastControl("button", /Reset.*1 left/, recovery));
  await waitFor(() => {
    return expect(sent).toContainEqual(
      expect.objectContaining({ prompt: "continue" }),
    );
  });
  expect(reset).toStrictEqual([provider.id]);
  await expect(screen.findByText("continue")).resolves.toBeVisible();
});
test("chat-run-models-048 A disconnected personal account offers retry without a reset action", async () => {
  await recoveryPage(context, { disconnected: true });
  const recovery = await card();
  expect(recovery).toHaveTextContent("Personal subscription disconnected");
  expect(queryFastControl("button", /Reset/, recovery)).toBeNull();
  await expect(
    findFastControl("button", "Try again", recovery),
  ).resolves.toBeEnabled();
});
test("chat-run-models-049 A limit with no selected model has no personal account or reset action", async () => {
  await recoveryPage(context, { selected: null });
  const recovery = await card();
  expect(recovery).toHaveTextContent("Model provider limit reached");
  expect(recovery).not.toHaveTextContent(
    /personal subscription|current@example.com/i,
  );
  expect(queryFastControl("button", /Reset/, recovery)).toBeNull();
  await expect(
    findFastControl("button", "Try again", recovery),
  ).resolves.toBeEnabled();
});
test("chat-run-models-050 An unavailable subscription leaves the composer usable and sends no continuation", async () => {
  const { sent } = await recoveryPage(context, { noReset: true });
  const recovery = await card();
  click(await findFastControl("button", /Reset.*1 left/, recovery));
  await expect(
    screen.findByText(/subscription unavailable/i),
  ).resolves.toBeVisible();
  expect(sent).toStrictEqual([]);
  const editor = document.querySelector<HTMLElement>(
    '[data-slot="chat-composer-card"] [contenteditable="true"]',
  );
  expect(editor).toBeVisible();
  expect(editor).not.toHaveAttribute("aria-disabled", "true");
});
const limits = [
  {
    id: "chat-run-models-051",
    reason: "execution_timeout",
    error: "Run execution time limit reached",
  },
  {
    id: "chat-run-models-052",
    reason: "unknown",
    error: "AUTONOMY_BUDGET_EXHAUSTED",
  },
] as const;
test.each(limits)(
  "$id Continue on $error uses the chat model without offering a picker or a subscription reset",
  async ({ reason, error }) => {
    const { sent } = await recoveryPage(context, { reason, error });
    const recovery = await card();
    expect(
      queryFastControl("button", /Reset|GPT 5.6 Sol|Select model/, recovery),
    ).toBeNull();
    click(await findFastControl("button", "Continue", recovery));
    await screen.findByText("continue");
    expect(sent).toStrictEqual([
      expect.objectContaining({
        prompt: "continue",
        parts: expect.arrayContaining([
          expect.objectContaining({ type: "model", selectedModel: sol }),
        ]),
      }),
    ]);
  },
);

async function selectLuna(card: HTMLElement) {
  const picker = await within(card).findByRole("combobox");
  click(picker);
  click(await screen.findByRole("option", { name: /GPT 5.6 Luna/ }));
}
const errors = [
  {
    id: "chat-run-models-054",
    reason: "unsupported_model",
    error: "Model is no longer available",
    heading: "Selected model isn't available",
  },
  {
    id: "chat-run-models-055",
    reason: "provider_bad_request",
    error:
      'Bad Request: {"error":{"message":"invalid request","type":"invalid_request_error"}}',
    heading: "The model provider returned an error",
  },
] as const;
test.each(errors)(
  "$id Retry waits for the replacement model after $heading",
  async ({ reason, error, heading }) => {
    const { sent } = await recoveryPage(context, { reason, error });
    const card = await screen.findByTestId("assistant-error-recovery");
    await expect(within(card).findByText(heading)).resolves.toBeVisible();
    const pending = context.mocks.deferred<void>(),
      release = context.mocks.deferred<void>();
    let selected = sol;
    context.mocks.api(
      chatThreadModelSelectionContract.update,
      async ({ body, respond }) => {
        pending.resolve();
        await release.promise;
        selected = body.model ?? sol;
        return respond(204);
      },
    );
    context.mocks.api(chatThreadMetadataContract.get, ({ params, respond }) => {
      return respond(200, {
        id: params.id,
        title: "Recovery",
        selectedModel: selected,
        serviceTier: null,
        modelSettings: {},
        pinnedAt: null,
        archived: false,
        muted: false,
        workspace: null,
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      });
    });
    await selectLuna(card);
    await pending.promise;
    const retry = await findFastControl("button", "Try again", card);
    expect(retry).toBeDisabled();
    expect(sent).toStrictEqual([]);
    release.resolve();
    await waitFor(() => {
      return expect(retry).toBeEnabled();
    });
    click(retry);
    await expect(screen.findByText("continue")).resolves.toBeVisible();
    expect(sent).toStrictEqual([
      expect.objectContaining({
        prompt: "continue",
        parts: expect.arrayContaining([
          expect.objectContaining({ type: "model", selectedModel: luna }),
        ]),
      }),
    ]);
  },
);
test("chat-run-models-043 Both exhausted windows stay visible while the account details, model switch and reset remain usable", async () => {
  const { sent } = await recoveryPage(context, { weekly: true, remaining: 2 });
  const card = await screen.findByTestId("assistant-error-recovery");
  const trigger = await findFastControl("button", "View details", card);
  const checkWindows = (container: HTMLElement) => {
    expect(container).toHaveTextContent(/5h resets.*Aug 2, 2026/i);
    expect(container).toHaveTextContent(/Week resets.*Aug 8, 2026/i);
  };
  checkWindows(card);
  const user = userEvent.setup({ delay: null });
  trigger.focus();
  await user.keyboard("{Enter}");
  let dialog = await screen.findByRole("dialog");
  checkWindows(dialog);
  expect(dialog).toHaveTextContent("current@example.com");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  dialog = await screen.findByRole("dialog");
  checkWindows(dialog);
  await user.keyboard("{Escape}");
  await expect(
    findFastControl("button", "Try again", card),
  ).resolves.toBeEnabled();
  await selectLuna(card);
  await waitFor(() => {
    return expect(within(card).getByRole("combobox")).toHaveAttribute(
      "aria-label",
      "GPT 5.6 Luna",
    );
  });
  await expect(
    findFastControl("button", "Try again", card),
  ).resolves.toBeEnabled();
  click(await findFastControl("button", /Reset.*2 left/, card));
  await screen.findByText("continue");
  expect(sent).toContainEqual(expect.objectContaining({ prompt: "continue" }));
});

test("chat-capability-model-recovery-001 opens model subscription settings from a failed chat", async () => {
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      {
        role: "user",
        content: "Review the launch outline",
        runId: "870a4aa7-6d56-4caf-b571-322f54b59e65",
        createdAt: "2026-09-20T08:00:00Z",
      },
      {
        role: "assistant",
        content: null,
        error: "No model provider is available for this run",
        runId: "870a4aa7-6d56-4caf-b571-322f54b59e65",
        createdAt: "2026-09-20T08:00:03Z",
      },
      {
        role: "assistant",
        content: null,
        runLifecycleEvent: "failed",
        runId: "870a4aa7-6d56-4caf-b571-322f54b59e65",
        createdAt: "2026-09-20T08:00:04Z",
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText(/connect a personal subscription/i);
  click(await findEnabledButton("Manage subscriptions"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await expect(
    within(settings).findByRole("heading", { name: "Use more models" }),
  ).resolves.toBeInTheDocument();
});

async function antigravityRecoveryPage(failureEvent: MockChatEventInput) {
  const thread = crypto.randomUUID();
  const run = failureEvent.runId ?? crypto.randomUUID();
  const model = "gemini-4-neon";
  const account: ModelProviderResponse = {
    id: "da000062-0000-4000-8000-000000000071",
    type: "antigravity",
    framework: "claude-code",
    accountEmail: "pilot@gmail.com",
    isActive: true,
    needsReconnect: false,
    lastRefreshErrorCode: null,
    createdAt: "2026-08-01T00:00:00.000Z",
    updatedAt: "2026-08-01T00:00:00.000Z",
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 100,
        remainingPercent: 0,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  };
  context.mocks.data.personalModelProviders([account]);
  context.mocks.api(modelsV2Contract.list, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: model,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
      },
      models: [
        { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
        {
          id: model,
          name: "Gemini 4 Neon",
          shortName: "Gemini 4 Neon",
          provider: "antigravity",
        },
      ],
    });
  });
  mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: model,
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId: run,
        seqId: 1,
        text: "Summarize the draft",
        model,
      }),
      { ...failureEvent, runId: run },
    ],
  });
  await setupPage({ context, path: "/chats/" + thread });
}

test("usage_limit on an Antigravity model surfaces the active Google AI account and exhausted reset window", async () => {
  await antigravityRecoveryPage({
    id: crypto.randomUUID(),
    role: "assistant",
    eventType: "run.failed",
    content: "Google reported an Antigravity usage limit",
    runLifecycleEvent: "failed",
    failureReason: "usage_limit",
    seqId: 2,
    createdAt: "2026-08-01T10:00:02.000Z",
  });
  const recovery = await card();
  expect(recovery).toHaveTextContent("Model provider limit reached");
  expect(recovery).toHaveTextContent("pilot@gmail.com");
  expect(recovery).toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
  expect(queryFastControl("button", /Reset/, recovery)).toBeNull();
  await expect(
    findFastControl("button", "Try again", recovery),
  ).resolves.toBeEnabled();
});

test("Claude Code text usage-limit does not attribute the active Google AI account when an Antigravity model is selected", async () => {
  await antigravityRecoveryPage({
    id: crypto.randomUUID(),
    role: "assistant",
    eventType: "output.error",
    content: null,
    error: "You've hit your session limit. Resets 4pm",
    seqId: 2,
    createdAt: "2026-08-01T10:00:02.000Z",
  });
  const recovery = await card();
  expect(recovery).toHaveTextContent("Claude Code limit reached");
  expect(recovery).toHaveTextContent("Resets 4pm");
  expect(recovery).not.toHaveTextContent("pilot@gmail.com");
  expect(recovery).not.toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
});

test("healthy cached list snapshot triggers one targeted GET /api/me/subscriptions/:id without looping across account revision bumps", async () => {
  const thread = crypto.randomUUID();
  const { codex } = accountModels(context, [sol, luna], sol);
  const healthyCached = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "healthy-cached@example.com",
    subscriptionResetCredits: 0,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 30,
        remainingPercent: 70,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  });
  const refreshedExhausted = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "healthy-cached@example.com",
    subscriptionResetCredits: 2,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 100,
        remainingPercent: 0,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T15:00:00.000Z",
      },
      weekly: null,
    },
  });

  let listCalls = 0;
  let detailCalls = 0;
  context.mocks.data.personalModelProviders([healthyCached]);
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    listCalls += 1;
    return respond(200, { subscriptions: [healthyCached] });
  });
  context.mocks.api(
    personalSubscriptionsContract.get,
    ({ params, respond }) => {
      detailCalls += 1;
      expect(params.id).toBe(codex.id);
      return respond(200, refreshedExhausted);
    },
  );

  const lifecycle = mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: sol,
    chatEvents: [],
  });
  await setupPage({ context, path: "/chats/" + thread });

  await sendText("Trigger first limit");
  await screen.findByText("Trigger first limit");
  lifecycle.failRun("Current subscription limit reached", "usage_limit");

  const recovery = await card();
  expect(recovery).toHaveTextContent("healthy-cached@example.com");
  expect(recovery).toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
  await expect(
    findFastControl("button", /Reset.*2 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(1);

  // Account revision bumps from a real UI reload must not loop
  // GET /api/me/subscriptions/:id or lose the refreshed snapshot even if
  // list() still returns a healthy cached view.
  const listCallsBeforeReload = listCalls;
  const subscriptionUsageButton = await findFastControl(
    "button",
    /^Subscription usage/,
  );
  click(subscriptionUsageButton);
  const usagePanel = await screen.findByRole("dialog", {
    name: /^Subscription usage/,
  });
  await waitFor(() => {
    return expect(listCalls).toBeGreaterThan(listCallsBeforeReload);
  });
  click(subscriptionUsageButton);
  await waitFor(() => {
    return expect(usagePanel).not.toBeInTheDocument();
  });
  await expect(
    findFastControl("button", /Reset.*2 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(1);

  // A distinct second usage_limit failure event triggers its own targeted GET.
  await sendText("Trigger second limit");
  await screen.findByText("Trigger second limit");
  lifecycle.failRun("Second subscription limit reached", "usage_limit");
  await waitFor(() => {
    return expect(detailCalls).toBe(2);
  });
});

test("retries targeted GET /api/me/subscriptions/:id after a transient 500 without losing recovery or poisoning the cache", async () => {
  const thread = crypto.randomUUID();
  const { codex } = accountModels(context, [sol, luna], sol);
  const healthyCached = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "transient-500@example.com",
    subscriptionResetCredits: 0,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 15,
        remainingPercent: 85,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  });
  const refreshedExhausted = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "transient-500@example.com",
    subscriptionResetCredits: 2,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 100,
        remainingPercent: 0,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T15:00:00.000Z",
      },
      weekly: null,
    },
  });

  let listCalls = 0;
  let detailCalls = 0;
  context.mocks.data.personalModelProviders([healthyCached]);
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    listCalls += 1;
    return respond(200, { subscriptions: [healthyCached] });
  });
  context.mocks.api(
    personalSubscriptionsContract.get,
    ({ params, respond }) => {
      detailCalls += 1;
      expect(params.id).toBe(codex.id);
      if (detailCalls === 1) {
        return respond(500, {
          error: { code: "INTERNAL_ERROR", message: "Transient failure" },
        });
      }
      return respond(200, refreshedExhausted);
    },
  );

  const lifecycle = mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: sol,
    chatEvents: [],
  });
  await setupPage({ context, path: "/chats/" + thread });

  await sendText("Trigger transient limit");
  await screen.findByText("Trigger transient limit");
  lifecycle.failRun("Current subscription limit reached", "usage_limit");

  // First targeted detail GET returns 500: recovery falls back to the known
  // account instead of dropping the recovery card or poisoning the cache.
  const recovery = await card();
  expect(recovery).toHaveTextContent("transient-500@example.com");
  await expect(
    findFastControl("button", /Try again/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(1);

  // Triggering a subscription reload retries GET /api/me/subscriptions/:id and
  // surfaces the refreshed reset window and reset-credit action.
  const listCallsBeforeReload = listCalls;
  const subscriptionUsageButton = await findFastControl(
    "button",
    /^Subscription usage/,
  );
  click(subscriptionUsageButton);
  const usagePanel = await screen.findByRole("dialog", {
    name: /^Subscription usage/,
  });
  await waitFor(() => {
    return expect(listCalls).toBeGreaterThan(listCallsBeforeReload);
  });
  click(subscriptionUsageButton);
  await waitFor(() => {
    return expect(usagePanel).not.toBeInTheDocument();
  });
  await waitFor(() => {
    return expect(recovery).toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
  });
  await expect(
    findFastControl("button", /Reset.*2 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(2);

  // Once settled with 200, subsequent reloads stay cached and do not loop GET.
  const listCallsAfterRecovery = listCalls;
  click(subscriptionUsageButton);
  const usagePanelAgain = await screen.findByRole("dialog", {
    name: /^Subscription usage/,
  });
  await waitFor(() => {
    return expect(listCalls).toBeGreaterThan(listCallsAfterRecovery);
  });
  click(subscriptionUsageButton);
  await waitFor(() => {
    return expect(usagePanelAgain).not.toBeInTheDocument();
  });
  expect(detailCalls).toBe(2);
});

test("deduplicates concurrent in-flight targeted GET /api/me/subscriptions/:id calls for the same failure event", async () => {
  const thread = crypto.randomUUID();
  const { codex } = accountModels(context, [sol, luna], sol);
  const healthyCached = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "inflight-dedupe@example.com",
    subscriptionResetCredits: 0,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 10,
        remainingPercent: 90,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  });
  const refreshedExhausted = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "inflight-dedupe@example.com",
    subscriptionResetCredits: 3,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 100,
        remainingPercent: 0,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T14:00:00.000Z",
      },
      weekly: null,
    },
  });

  const detailStarted = context.mocks.deferred<void>();
  const releaseDetail = context.mocks.deferred<void>();
  let listCalls = 0;
  let detailCalls = 0;
  context.mocks.data.personalModelProviders([healthyCached]);
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    listCalls += 1;
    return respond(200, { subscriptions: [healthyCached] });
  });
  context.mocks.api(
    personalSubscriptionsContract.get,
    async ({ params, respond }) => {
      detailCalls += 1;
      expect(params.id).toBe(codex.id);
      detailStarted.resolve();
      await releaseDetail.promise;
      return respond(200, refreshedExhausted);
    },
  );

  const lifecycle = mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: sol,
    chatEvents: [],
  });
  await setupPage({ context, path: "/chats/" + thread });

  await sendText("Trigger concurrent limit");
  await screen.findByText("Trigger concurrent limit");
  lifecycle.failRun("Current subscription limit reached", "usage_limit");
  await detailStarted.promise;
  expect(detailCalls).toBe(1);

  // Trigger a subscription reload while the targeted GET is still in-flight:
  // list() re-runs, personalSubscriptionRecovery$ recomputes, and it must join
  // the active promise instead of issuing a second GET /api/me/subscriptions/:id.
  const listCallsBeforeReload = listCalls;
  const subscriptionUsageButton = await findFastControl(
    "button",
    /^Subscription usage/,
  );
  click(subscriptionUsageButton);
  const usagePanel = await screen.findByRole("dialog", {
    name: /^Subscription usage/,
  });
  await waitFor(() => {
    return expect(listCalls).toBeGreaterThan(listCallsBeforeReload);
  });
  click(subscriptionUsageButton);
  await waitFor(() => {
    return expect(usagePanel).not.toBeInTheDocument();
  });
  expect(detailCalls).toBe(1);

  releaseDetail.resolve();
  const recovery = await card();
  expect(recovery).toHaveTextContent("inflight-dedupe@example.com");
  expect(recovery).toHaveTextContent(/Aug(?:ust)? 1,? 2026/i);
  await expect(
    findFastControl("button", /Reset.*3 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(1);
});

test("already-exhausted cached snapshot issues zero targeted GET /api/me/subscriptions/:id calls", async () => {
  let detailCalls = 0;
  context.mocks.api(personalSubscriptionsContract.get, ({ respond }) => {
    detailCalls += 1;
    return respond(500, {
      error: { code: "INTERNAL_ERROR", message: "Should not be called" },
    });
  });

  await recoveryPage(context);
  const exhaustedCard = await card();
  expect(exhaustedCard).toHaveTextContent("current@example.com");
  expect(detailCalls).toBe(0);
});

test("model-window limit on healthy cached snapshot issues zero targeted GET /api/me/subscriptions/:id calls", async () => {
  let detailCalls = 0;
  context.mocks.api(personalSubscriptionsContract.get, ({ respond }) => {
    detailCalls += 1;
    return respond(500, {
      error: { code: "INTERNAL_ERROR", message: "Should not be called" },
    });
  });

  const thread = crypto.randomUUID();
  const run = crypto.randomUUID();
  const { codex } = accountModels(context, [sol, luna], sol);
  const healthyCached = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "model-window@example.com",
    subscriptionResetCredits: 1,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 20,
        remainingPercent: 80,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  });
  context.mocks.data.personalModelProviders([healthyCached]);
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    return respond(200, { subscriptions: [healthyCached] });
  });
  mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: sol,
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId: run,
        seqId: 1,
        text: "Run model limit",
        model: sol,
      }),
      {
        id: crypto.randomUUID(),
        role: "assistant",
        eventType: "output.error",
        runId: run,
        seqId: 2,
        createdAt: "2026-08-01T10:00:02.000Z",
        content: null,
        error: "You've hit your usage limit for GPT-5.6-Sol. Try again at 4pm",
      },
    ],
  });
  await setupPage({ context, path: "/chats/" + thread });
  const modelCard = await card();
  expect(modelCard).toHaveTextContent(/4pm/i);
  expect(detailCalls).toBe(0);
});

test("reconnecting or resetting an account refreshes the recovery card instead of sticking on a stale targeted GET cache", async () => {
  const thread = crypto.randomUUID();
  const { codex } = accountModels(context, [sol, luna], sol);
  const initialStale = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:00:00.000Z",
    subscriptionResetCredits: 2,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 25,
        remainingPercent: 75,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T12:00:00.000Z",
      },
      weekly: null,
    },
  });
  const detailNeedsReconnect = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    needsReconnect: true,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:01:00.000Z",
    subscriptionResetCredits: 2,
    subscriptionUsage: null,
  });
  const reconnectedList = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    needsReconnect: false,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:02:00.000Z",
    subscriptionResetCredits: 2,
    subscriptionUsage: null,
  });
  const detailReconnectedExhausted = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    needsReconnect: false,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:02:00.000Z",
    subscriptionResetCredits: 2,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 100,
        remainingPercent: 0,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T15:00:00.000Z",
      },
      weekly: null,
    },
  });
  const postExternalResetList = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    needsReconnect: false,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:02:00.000Z",
    subscriptionResetCredits: 1,
    subscriptionUsage: null,
  });
  const detailAfterReset = connectedPersonalCodexProvider({
    id: codex.id,
    isActive: true,
    needsReconnect: false,
    accountEmail: "reconnect-reset@example.com",
    updatedAt: "2026-08-01T10:02:00.000Z",
    subscriptionResetCredits: 1,
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 0,
        remainingPercent: 100,
        windowSeconds: 18_000,
        resetAt: "2026-08-01T15:00:00.000Z",
      },
      weekly: null,
    },
  });

  let currentListProvider = initialStale;
  let currentDetailProvider = detailNeedsReconnect;
  let listCalls = 0;
  let detailCalls = 0;
  context.mocks.data.personalModelProviders([initialStale]);
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    listCalls += 1;
    return respond(200, { subscriptions: [currentListProvider] });
  });
  context.mocks.api(personalSubscriptionsContract.get, ({ respond }) => {
    detailCalls += 1;
    return respond(200, currentDetailProvider);
  });

  const lifecycle = mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: sol,
    chatEvents: [],
  });
  await setupPage({ context, path: "/chats/" + thread });

  await sendText("Trigger reconnect flow");
  await screen.findByText("Trigger reconnect flow");
  lifecycle.failRun("Current subscription limit reached", "usage_limit");

  const recovery = await card();
  expect(recovery).toHaveTextContent("Personal subscription disconnected");
  expect(detailCalls).toBe(1);

  const reloadViaUsagePanel = async () => {
    const before = listCalls;
    const subscriptionUsageButton = await findFastControl(
      "button",
      /^Subscription usage/,
    );
    click(subscriptionUsageButton);
    const usagePanel = await screen.findByRole("dialog", {
      name: /^Subscription usage/,
    });
    await waitFor(() => {
      return expect(listCalls).toBeGreaterThan(before);
    });
    click(subscriptionUsageButton);
    await waitFor(() => {
      return expect(usagePanel).not.toBeInTheDocument();
    });
  };

  // Account is reconnected with newer updatedAt: must invalidate disconnected cache and re-fetch.
  currentListProvider = reconnectedList;
  currentDetailProvider = detailReconnectedExhausted;
  await reloadViaUsagePanel();

  await expect(
    findFastControl("button", /Reset.*2 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(2);

  // External reset clears usage and decrements reset credits: must refresh instead of returning stale 2-left snapshot.
  currentListProvider = postExternalResetList;
  currentDetailProvider = detailAfterReset;
  await reloadViaUsagePanel();

  await expect(
    findFastControl("button", /Reset.*1 left/, recovery),
  ).resolves.toBeEnabled();
  expect(detailCalls).toBe(3);

  // Subsequent reload returning the post-reset healthy snapshot stays cached without looping.
  currentListProvider = detailAfterReset;
  await reloadViaUsagePanel();
  expect(detailCalls).toBe(3);
});
