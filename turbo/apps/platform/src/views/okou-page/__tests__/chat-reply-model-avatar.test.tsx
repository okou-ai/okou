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

async function openReplies(enabled: boolean, models: (string | undefined)[]) {
  const threadId = crypto.randomUUID();
  accountModels(context, [claude, gpt], gpt);
  mockChatLifecycle(context, {
    threadId,
    selectedModel: gpt,
    chatEvents: models.flatMap((model, index) => {
      const runId = crypto.randomUUID();
      const seqId = 3 * index + 1;
      return [
        promptEvent({
          id: crypto.randomUUID(),
          runId,
          seqId,
          text: `Question ${index}`,
          model,
        }),
        assistantEvent({
          id: crypto.randomUUID(),
          runId,
          seqId: seqId + 1,
          text: `Answer ${index}`,
        }),
        completedEvent({ id: crypto.randomUUID(), runId, seqId: seqId + 2 }),
      ];
    }),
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
  await openReplies(true, [claude, gpt]);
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
  click(first);
  await expect(
    screen.findByRole("dialog", { name: "Settings" }),
  ).resolves.toBeInTheDocument();
});

test("Replies retain the Okou portrait when model logos are disabled", async () => {
  await openReplies(false, [claude]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
});

test("A reply without model attribution keeps its portrait beside an attributed reply", async () => {
  await openReplies(true, [undefined, gpt]);
  const first = await replyAvatar("Answer 0");
  const second = await replyAvatar("Answer 1");
  await expect(
    within(second).findByRole("img", { name: "GPT 5.6 Luna" }),
  ).resolves.toBeInTheDocument();
  expect(first.querySelector("img")?.src).toContain("/okou-avatar/");
});

test("Auto uses the built-in mark even when the composer now selects GPT", async () => {
  await openReplies(true, ["auto"]);
  const avatar = await replyAvatar("Answer 0");
  expect(avatar.querySelector("img")?.src).toContain("/okou-logo-mark-");
});
