import {
  chatThreadUsageContract,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/chat-threads";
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
    effort?: ReasoningEffort;
    fast?: boolean;
    step?: string;
    duration?: number;
  }[],
) {
  const threadId = crypto.randomUUID();
  const efforts = new Map<string, ReasoningEffort>();
  accountModels(context, [claude, gpt], gpt);
  mockChatLifecycle(context, {
    threadId,
    selectedModel: gpt,
    chatEvents: replies.flatMap(
      ({ model, effort, fast, step, duration = 2 }, index) => {
        const runId = crypto.randomUUID();
        if (effort) {
          efforts.set(runId, effort);
        }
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
  context.mocks.api(chatThreadUsageContract.read, ({ body, respond }) => {
    const id = body.chatEventIds?.[0];
    const effort =
      id && body.includeReasoningEffort ? efforts.get(id) : undefined;
    return respond(200, {
      runs: [],
      ...(id && effort ? { reasoningEfforts: { [id]: effort } } : {}),
    });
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

test("Each reply shows its own model logo and still opens My Okou", async () => {
  await openReplies(true, [
    { model: claude, effort: "medium" },
    { model: gpt, effort: "high", duration: 57 },
  ]);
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
    screen.findByText("Sonnet 5 · Medium worked for 2 sec"),
  ).resolves.toBeVisible();
  await expect(
    screen.findByText("5.6 Luna · High worked for 57 sec"),
  ).resolves.toBeVisible();
  click(first);
  await expect(
    screen.findByRole("dialog", { name: "Settings" }),
  ).resolves.toBeInTheDocument();
});

test("Replies retain the Okou portrait when model logos are disabled", async () => {
  await openReplies(false, [{ model: claude, effort: "high" }]);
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

test("Auto uses the built-in mark even when the composer now selects GPT", async () => {
  await openReplies(true, [{ model: "auto" }]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-logo-mark-");
});

test("The completed work label uses the run's Fast setting alongside its effort", async () => {
  await openReplies(true, [
    {
      model: gpt,
      effort: "xhigh",
      fast: true,
      step: "Checked the totals",
      duration: 57,
    },
  ]);
  await expect(
    screen.findByText("5.6 Luna · xHigh · Fast worked for 57 sec"),
  ).resolves.toBeVisible();
  const toggle = await findFastControl("button", "Expand work history");
  expect(toggle).toHaveTextContent("1 step");
  click(toggle);
  await expect(screen.findByText("Checked the totals")).resolves.toBeVisible();
});
