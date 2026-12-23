import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  findComposer,
} from "./chat-message-experience-test-helpers.ts";
import { mockThreadFollowups } from "./chat-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const THREAD_ID = "b0000000-0000-4000-a000-000000000c81";
const ANSWER = "Your workspace can compare the available plans here.";

test("Keep the general plans action for an existing paid workspace", async () => {
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      tier: "pro",
      ...billingPlanCapabilities("pro"),
    });
  });
  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "plans-answer",
        role: "assistant",
        content: `${ANSWER}\n\nhttps://app.okou.ai/?settings=billing&billingView=plans`,
        runId: "d0000000-0000-4000-a000-000000000c81",
        seqId: 1,
        createdAt: "2026-11-20T09:00:00.000Z",
      },
    ],
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
  });
  const card = await screen.findByTestId("plan-upgrade-card");
  const compare = await waitFor(() => {
    const button = queryAllByRoleFast("button", card).find((candidate) => {
      return candidate.textContent?.trim() === "Compare plans";
    });
    expect(button).toBeEnabled();
    return button as HTMLElement;
  });

  click(compare);

  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
});

async function showPresentationLimit() {
  const orgId = "org_presentation";
  const runId = "d0000000-0000-4000-a000-000000000c82";
  const prompt = "Create a 13-slide presentation.";
  const userEventId = "b0000000-0000-4000-a000-000000000c83";
  const refusal =
    "The free plan allows 12 slides per presentation. Make a 12-slide version with the key points?";
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      ...billingPlanCapabilities("limited-free-1"),
      tier: "limited-free-1",
      credits: 500,
      onboardingPaymentPending: false,
    });
  });
  const suggestions = mockThreadFollowups(context, {
    [userEventId]: { kind: "talk", prompt: "Keep all 13 slides" },
  });
  const sent: string[] = [];
  const chat = installMessageExperienceChat({
    onSendRequest: ({ prompt: message }) => {
      sent.push(message);
    },
    threadId: THREAD_ID,
    activeRunIds: [runId],
    chatEvents: [
      {
        id: userEventId,
        role: "user",
        content: prompt,
        seqId: 1,
        runId,
        createdAt: "2026-11-20T09:00:00.000Z",
      },
    ],
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
    auth: {
      user: { id: "test-user-123", fullName: "Test User" },
      organization: {
        activeOrg: { id: orgId, name: "Presentation workspace" },
        memberships: [{ id: orgId }],
      },
    },
  });
  await screen.findByText(prompt);
  chat.completeRun(
    `${refusal}\n\nhttps://app.okou.ai/?settings=billing&billingView=plans&${PRESENTATION_PAYWALL_RUN_PARAM}=${runId}`,
  );
  const generate = await findFastControl("button", "Make 12 slides");
  expect(screen.getByText(refusal)).toBeInTheDocument();
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
  expect(suggestions).toHaveLength(0);
  expect(screen.queryByLabelText("Use this suggestion")).toBeNull();
  return { generate, sent };
}

test("Accept the 12-slide version directly in the current chat", async () => {
  const { generate, sent } = await showPresentationLimit();
  const editor = await findComposer();
  await fill(editor, "My unsent notes");
  click(generate);
  const message = "Please make a 12-slide version that keeps the key points.";
  await screen.findByText(message);
  await waitFor(() => {
    expect(sent).toStrictEqual([message]);
  });
  expect(generate).not.toBeInTheDocument();
  expect(editor).toHaveTextContent("My unsent notes");
});

test("A free presentation opens plans only on request", async () => {
  const { sent } = await showPresentationLimit();
  click(await findFastControl("button", "View upgrade plans"));
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
  expect(sent).toStrictEqual([]);
});
