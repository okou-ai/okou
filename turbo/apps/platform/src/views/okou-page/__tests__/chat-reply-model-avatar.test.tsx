import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  assistantEvent,
  completedEvent,
  promptEvent,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const claude = "claude-sonnet-5";
const gpt = "gpt-5.6-luna";

async function openReplies(
  enabled: boolean,
  replies: {
    model?: string;
    fast?: boolean;
    step?: string;
    duration?: number;
  }[],
) {
  const threadId = crypto.randomUUID();
  accountModels(context, [claude, gpt], gpt);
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
    featureSwitches: { [FeatureSwitchKey.ChatReplyModelAvatar]: enabled },
  });
}

async function replyAvatar(text: string) {
  const answer = await screen.findByText(text);
  const group = answer.closest<HTMLElement>('[data-role="assistant"]')!;
  return findFastControl("button", "My Okou", group);
}

test("An optimistic reply shows the model logo without flashing the Okou portrait", async () => {
  const threadId = crypto.randomUUID();
  const gate = context.mocks.deferred<void>();
  accountModels(context, [gpt], gpt);
  mockChatLifecycle(context, {
    threadId,
    selectedModel: gpt,
    sendGate: gate.promise,
  });
  await setupPage({
    context,
    path: `/chats/${threadId}`,
    featureSwitches: { [FeatureSwitchKey.ChatReplyModelAvatar]: true },
  });

  // A settled logo alone cannot tell us which image was mounted first.
  const thread = document.querySelector(
    `[data-chat-thread-container-id="${threadId}"]`,
  )!;
  const portraits: Element[] = [];
  const observer = new MutationObserver((records) => {
    for (const record of records) {
      for (const node of record.removedNodes) {
        if (
          node instanceof Element &&
          (node.matches("[data-okou-avatar]") ||
            node.querySelector("[data-okou-avatar]"))
        ) {
          portraits.push(node);
        }
      }
    }
  });
  observer.observe(thread, { childList: true, subtree: true });
  try {
    await sendText("Check totals");
    const avatar = await replyAvatar("Thinking...");
    await within(avatar).findByRole("img", { name: "GPT 5.6 Luna" });
    expect(portraits).toHaveLength(0);
  } finally {
    observer.disconnect();
    gate.resolve();
  }
});

test("Each reply shows its own model logo and still opens My Okou", async () => {
  await openReplies(true, [{ model: claude }, { model: gpt, duration: 57 }]);
  const first = await replyAvatar("Answer 0");
  const second = await replyAvatar("Answer 1");
  const claudeLogo = await within(first).findByRole("img", {
    name: "Claude Sonnet 5",
  });
  const gptLogo = await within(second).findByRole("img", {
    name: "GPT 5.6 Luna",
  });
  expect(claudeLogo.querySelector("img")?.src).toContain("/anthropic-");
  expect(gptLogo.querySelector("img")?.src).toContain("/openai-");
  await expect(
    screen.findByText("Sonnet 5 worked for 2 sec"),
  ).resolves.toBeVisible();
  await expect(
    screen.findByText("5.6 Luna worked for 57 sec"),
  ).resolves.toBeVisible();
  click(first);
  await expect(
    screen.findByRole("dialog", { name: "Settings" }),
  ).resolves.toBeInTheDocument();
});

test("Replies retain the Okou portrait when model logos are disabled", async () => {
  await openReplies(false, [{ model: claude }]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(screen.getByText("Worked for 2 sec")).toBeVisible();
});

test("A reply without model attribution keeps its portrait beside an attributed reply", async () => {
  await openReplies(true, [{}, { model: gpt }]);
  const first = await replyAvatar("Answer 0");
  const second = await replyAvatar("Answer 1");
  await expect(
    within(second).findByRole("img", { name: "GPT 5.6 Luna" }),
  ).resolves.toBeInTheDocument();
  expect(first.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(screen.getByText("Worked for 2 sec")).toBeVisible();
  expect(screen.getByText("5.6 Luna worked for 2 sec")).toBeVisible();
});

test("Okou keeps its portrait when model logos are enabled", async () => {
  await openReplies(true, [{ model: "auto" }]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
  expect(screen.getByText("Okou worked for 2 sec")).toBeVisible();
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
    await expect(screen.findByText(active)).resolves.toBeVisible();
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
