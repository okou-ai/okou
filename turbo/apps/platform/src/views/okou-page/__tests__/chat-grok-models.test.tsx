import { chatThreadModelSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { mockSubscriptionRunModel } from "../../../mocks/handlers/api-run-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  composerModelTrigger,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
} from "./chat-model-panel-test-helpers.ts";
import {
  promptEvent,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { grokAccount } from "./personal-account-settings-fixtures.ts";

const context = testContext();
const model = "grok-4.7";
const name = "Grok 4.7";

test("a new chat keeps Grok 4.7 selected when enabling Fast and changing effort", async () => {
  const created = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    onThreadCreate: (body) => {
      created.resolve(body);
    },
  });
  context.mocks.data.personalModelProviders([grokAccount]);
  context.mocks.api(modelControlsContract.models, ({ request, respond }) => {
    expect(request.headers.get("X-Client-Type")).toBe("App");
    return respond(200, {
      preference: {
        selectedModel: model,
        serviceTier: null,
        modelSettings: { [model]: { effort: "low" } },
        selectedImageModel: null,
      },
      providerClis: { grok: { name: "Grok", version: "1.2.3" } },
      models: [
        { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
        {
          id: model,
          name,
          shortName: "4.7",
          provider: "grok",
          efforts: ["low", "high"],
          defaultEffort: "high",
          tiers: ["priority"],
        },
        {
          id: "grok-4.6",
          name: "Grok 4.6",
          shortName: "4.6",
          provider: "grok",
          efforts: ["low", "medium", "high", "xhigh"],
          defaultEffort: "high",
        },
      ],
    });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.SubscriptionLinkingEntry]: true },
  });
  await fill(await findComposerEditor(), "Prepare the release notes");
  const panel = await openModelPanel("Grok 4.7, Low");
  const row = await findModelOption(name, panel);
  expect(row).toBeChecked();
  expect(row.querySelector("img")?.src).toContain("/grok-");
  const ui = within(panel);
  expect(ui.getByText("Grok 1.2.3")).toBeInTheDocument();
  click(await findModelOption("Grok 4.6", panel));
  await composerModelTrigger("Grok 4.6, High");
  expect(ui.queryByRole("switch", { name: "Fast mode" })).toBeNull();
  click(await findModelOption(name, panel));
  await composerModelTrigger("Grok 4.7, Low");
  expect(ui.queryByText("Ultrafast")).toBeNull();
  click(ui.getByRole("switch", { name: "Fast mode" }));
  const effort = ui.getByRole("slider");
  effort.focus();
  await userEvent.keyboard("{ArrowRight}");
  expect(effort).toHaveAttribute("aria-valuetext", "High");
  await composerModelTrigger("Grok 4.7, High, Fast");
  await closeModelPanel();
  click(await findFastControl("button", "Send"));
  await expect(created.promise).resolves.toMatchObject({
    model,
    reasoningEffort: "high",
    serviceTier: "priority",
  });
});

function connectedGrok() {
  context.mocks.data.personalModelProviders([grokAccount]);
  context.mocks.data.availableRunModels([
    mockSubscriptionRunModel(model, { modelLabel: name, providerType: "grok" }),
  ]);
}

test("a rejected switch to Grok shows the route error and keeps the draft", async () => {
  connectedGrok();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: "auto",
  });
  context.mocks.api(chatThreadModelSelectionContract.update, ({ respond }) => {
    return respond(400, {
      error: {
        code: "BAD_REQUEST",
        message: "This route is no longer available",
      },
    });
  });
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  const panel = await openModelPanel("Okou");
  click(await findModelOption(name, panel));
  await screen.findByText("This route is no longer available");
  expect(editor).toHaveTextContent("Keep this draft");
});

async function failedGrokRun(
  failureReason:
    | "usage_limit"
    | "invalid_credentials"
    | "provider_model_restricted"
    | "provider_server_error",
) {
  const runId = crypto.randomUUID();
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: model,
    onSendRequest: (body) => {
      sent.resolve(body);
    },
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Review the draft",
        model,
      }),
      {
        id: crypto.randomUUID(),
        role: "assistant",
        runId,
        eventType: "run.failed",
        runLifecycleEvent: "failed",
        failureReason,
        content: "The run failed",
        seqId: 2,
        createdAt: "2026-08-01T10:00:02.000Z",
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  return { card: await screen.findByTestId("assistant-error-recovery"), sent };
}

test("Grok quota recovery tracks the active retry account and its monthly reset after a switch", async () => {
  connectedGrok();
  const original = {
    ...grokAccount,
    subscriptionUsageCachedAt: "2026-08-01T10:00:02Z",
    subscriptionUsage: {
      fiveHour: null,
      weekly: null,
      monthly: {
        usedPercent: 100,
        remainingPercent: 0,
        resetAt: "2026-09-01T12:00:00Z",
        windowSeconds: null,
      },
    },
  };
  context.mocks.data.personalModelProviders([original]);
  const { card, sent } = await failedGrokRun("usage_limit");
  expect(card).toHaveTextContent("Retry uses tester@example.com");
  expect(card).toHaveTextContent(/Sep(?:tember)? 1,? 2026/i);
  expect(queryFastControl("button", /Reset/, card)).toBeNull();
  context.mocks.data.personalModelProviders([
    { ...original, isActive: false },
    {
      ...grokAccount,
      id: crypto.randomUUID(),
      accountEmail: null,
      accountLabel: "second-account",
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await waitFor(() => {
    expect(card).toHaveTextContent("Retry uses second-account");
  });
  expect(card).not.toHaveTextContent(/tester@example.com|Sep/i);
  click(await findFastControl("button", "Try again", card));
  await expect(sent.promise).resolves.toMatchObject({
    prompt: "continue",
    threadId: RUN_THREAD_ID,
    userMessage: {
      parts: expect.arrayContaining([
        expect.objectContaining({ type: "model", selectedModel: model }),
      ]),
    },
  });
});

test("expired Grok credentials lead to model settings", async () => {
  connectedGrok();
  const { card } = await failedGrokRun("invalid_credentials");
  click(await findFastControl("button", "Open model settings", card));
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  await expect(within(dialog).findByText("Grok")).resolves.toBeInTheDocument();
});

test.each([
  ["provider_model_restricted", "Selected model isn't available"],
  ["provider_server_error", "The model provider had a temporary error"],
] as const)(
  "Grok %s offers model selection and retry",
  async (reason, title) => {
    connectedGrok();
    const { card } = await failedGrokRun(reason);
    expect(card).toHaveTextContent(title);
    await expect(
      findFastControl("button", "Try again", card),
    ).resolves.toBeEnabled();
    expect(within(card).getByRole("combobox")).toHaveTextContent(name);
  },
);
