import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { buildRunModel } from "./chat-model-builders.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  assistantEvent,
  completedEvent,
  findEnabledButton,
  promptEvent,
  sendText,
} from "./chat-run-test-fixtures.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const claude = "claude-sonnet-5";
const gpt = "gpt-5.6-luna";
const gemini = "gemini-4-neon";

async function openReplies(
  enabled: boolean,
  replies: {
    model?: string;
    fast?: boolean;
    step?: string;
    duration?: number;
  }[],
  hideAvatar = false,
) {
  const threadId = crypto.randomUUID();
  const { rows } = accountModels(context, [claude, gpt], gpt);
  context.mocks.data.availableRunModels([
    ...rows,
    buildRunModel({
      model: gemini,
      modelLabel: "Gemini 4 Neon",
      providerType: "antigravity",
    }),
  ]);
  mockChatLifecycle(context, {
    threadId,
    selectedModel: gpt,
    chatEvents: replies.flatMap(
      ({ model, fast, step, duration = 2 }, index) => {
        const runId = crypto.randomUUID();
        const seqId = 4 * index + 1;
        return [
          promptEvent({
            id: crypto.randomUUID(),
            runId,
            seqId,
            text: `Question ${index}`,
            model,
            serviceTier: fast ? "priority" : null,
          }),
          ...(step
            ? [
                assistantEvent({
                  id: crypto.randomUUID(),
                  runId,
                  seqId: seqId + 1,
                  text: step,
                }),
              ]
            : []),
          assistantEvent({
            id: crypto.randomUUID(),
            runId,
            seqId: seqId + 2,
            text: `Answer ${index}`,
          }),
          completedEvent({
            id: crypto.randomUUID(),
            runId,
            seqId: seqId + 3,
            createdAt: new Date(
              Date.UTC(2026, 7, 1, 10, 0, seqId + duration),
            ).toISOString(),
          }),
        ];
      },
    ),
  });
  await setupPage({
    context,
    path: `/chats/${threadId}`,
    featureSwitches: {
      [FeatureSwitchKey.ChatReplyModelAvatar]: enabled,
      [FeatureSwitchKey.HideChatReplyAvatar]: hideAvatar,
    },
  });
}

async function replyAvatar(text: string) {
  const answer = await screen.findByText(text);
  const group = answer.closest<HTMLElement>('[data-role="assistant"]')!;
  return findFastControl("button", "My Okou", group);
}

async function openChatForSend(hideAvatar: boolean) {
  const threadId = crypto.randomUUID();
  const gate = context.mocks.deferred<void>();
  accountModels(context, [gpt], gpt);
  const run = mockChatLifecycle(context, {
    threadId,
    selectedModel: gpt,
    sendGate: gate.promise,
  });
  await setupPage({
    context,
    path: `/chats/${threadId}`,
    featureSwitches: {
      [FeatureSwitchKey.ChatReplyModelAvatar]: true,
      [FeatureSwitchKey.HideChatReplyAvatar]: hideAvatar,
    },
  });
  return { gate, run };
}

test("An optimistic reply keeps the Okou portrait before acknowledgement", async () => {
  await openChatForSend(false);
  await sendText("Check totals");
  const avatar = await replyAvatar("Thinking...");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
});

function expectNoReplyAvatar(content: HTMLElement) {
  const group = content.closest<HTMLElement>('[data-role="assistant"]')!;
  expect(group.querySelector("[data-okou-avatar]")).not.toBeInTheDocument();
  expect(queryFastControl("button", "My Okou", group)).toBeNull();
  expect(within(group).queryByText("Okou")).not.toBeInTheDocument();
}

test("Hiding the reply avatar omits the portrait and settings button through completion", async () => {
  const { gate, run } = await openChatForSend(true);
  try {
    await sendText("Check totals");
    expectNoReplyAvatar(await screen.findByText("Thinking..."));
  } finally {
    gate.resolve();
  }
  await findEnabledButton("Stop");
  run.completeRun("Totals checked");
  expectNoReplyAvatar(await screen.findByText("Totals checked"));
  const timer = await workRow("5.6 Luna worked for 2 sec");
  expect(
    within(timer).getByRole("img", { name: "GPT 5.6 Luna" }),
  ).toBeInTheDocument();
});

async function workRow(timer: string | RegExp) {
  const label = await screen.findByText(timer);
  return label.closest<HTMLElement>("[data-chat-run-work]")!;
}

test("Hidden portraits leave each run's logo beside its work history control", async () => {
  await openReplies(
    true,
    [{ model: "auto" }, { model: gpt, step: "Reading entries" }],
    true,
  );
  const okou = await workRow("Okou worked for 2 sec");
  const mark = within(okou).getByRole("img", { name: "Okou" });
  expect(mark.querySelector("img")?.src).toContain("/okou-logo-mark-dark-");
  const gptRow = await workRow("5.6 Luna worked for 2 sec");
  const logo = within(gptRow).getByRole("img", { name: "GPT 5.6 Luna" });
  expect(logo.querySelector("img")?.src).toContain("/openai-");
  const toggle = await findFastControl("button", "Expand work history", gptRow);
  expect(toggle).not.toContainElement(logo);
  click(toggle);
  await expect(
    screen.findByText("Reading entries"),
  ).resolves.toBeInTheDocument();
});

test("Each timer shows its own model logo and the portrait still opens My Okou", async () => {
  await openReplies(true, [
    { model: claude },
    { model: gemini },
    { model: gpt, duration: 57 },
  ]);
  const first = await replyAvatar("Answer 0");
  expect(first.querySelector("img")?.src).toContain("/okou-avatar/");
  const claudeRow = await workRow("Sonnet 5 worked for 2 sec");
  const geminiRow = await workRow("Neon worked for 2 sec");
  const gptRow = await workRow("5.6 Luna worked for 57 sec");
  const claudeLogo = within(claudeRow).getByRole("img", {
    name: "Claude Sonnet 5",
  });
  const gptLogo = within(gptRow).getByRole("img", { name: "GPT 5.6 Luna" });
  const geminiLogo = within(geminiRow).getByRole("img", {
    name: "Gemini 4 Neon",
  });
  expect(claudeLogo.querySelector("img")?.src).toContain("/anthropic-");
  expect(gptLogo.querySelector("img")?.src).toContain("/openai-");
  expect(geminiLogo.querySelector("img")?.src).toContain("/gemini-");
  click(first);
  await expect(
    screen.findByRole("dialog", { name: "Settings" }),
  ).resolves.toBeInTheDocument();
});

test("Replies retain the Okou portrait when model logos are disabled", async () => {
  await openReplies(false, [{ model: claude }]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(
    (await workRow("Worked for 2 sec")).querySelector("svg"),
  ).toBeInTheDocument();
});

test("A reply without model attribution keeps its portrait beside an attributed reply", async () => {
  await openReplies(true, [{}, { model: gpt }]);
  const first = await replyAvatar("Answer 0");
  const attributed = await workRow("5.6 Luna worked for 2 sec");
  expect(
    within(attributed).getByRole("img", { name: "GPT 5.6 Luna" }),
  ).toBeInTheDocument();
  expect(first.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(
    (await workRow("Worked for 2 sec")).querySelector("svg"),
  ).toBeInTheDocument();
});

test("Okou keeps its portrait when model logos are enabled", async () => {
  await openReplies(true, [{ model: "auto" }]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(
    (await workRow("Okou worked for 2 sec")).querySelector("svg"),
  ).toBeInTheDocument();
});

test.each([
  {
    enabled: true,
    active: /^Sonnet 5 working for \d/u,
    done: /^Sonnet 5 worked for \d/u,
  },
  { enabled: false, active: /^Working for \d/u, done: /^Worked for \d/u },
])(
  "The timer follows the run model through completion with model logos enabled=$enabled",
  async ({ enabled, active, done }) => {
    const threadId = crypto.randomUUID();
    const runId = crypto.randomUUID();
    accountModels(context, [claude, gpt], gpt);
    const service = mockChatLifecycle(context, {
      threadId,
      selectedModel: gpt,
      activeRunIds: [runId],
      chatEvents: [
        promptEvent({
          id: crypto.randomUUID(),
          runId,
          seqId: 1,
          text: "Check the totals",
          model: claude,
        }),
        assistantEvent({
          id: crypto.randomUUID(),
          runId,
          seqId: 2,
          text: "Reading entries",
        }),
      ],
    });
    await setupPage({
      context,
      path: `/chats/${threadId}`,
      featureSwitches: { [FeatureSwitchKey.ChatReplyModelAvatar]: enabled },
    });
    const row = await workRow(active);
    const icon = enabled
      ? within(row).getByRole("img", { name: "Claude Sonnet 5" })
      : row.querySelector("svg");
    expect(icon).toBeInTheDocument();
    service.completeRun("Totals checked");
    await expect(screen.findByText(done)).resolves.toBeVisible();
  },
);

test("The short model name and duration stay together when expanding work history", async () => {
  await openReplies(true, [
    {
      model: gpt,
      fast: true,
      step: "Checked the totals",
      duration: 57,
    },
  ]);
  await expect(
    screen.findByText("5.6 Luna worked for 57 sec"),
  ).resolves.toBeVisible();
  const toggle = await findFastControl("button", "Expand work history");
  expect(toggle).toHaveTextContent("1 step");
  click(toggle);
  await expect(screen.findByText("Checked the totals")).resolves.toBeVisible();
});
