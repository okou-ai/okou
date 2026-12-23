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
  queryFastControl,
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

async function showPresentationLimit(bare = false) {
  const orgId = "org_presentation";
  const runId = "d0000000-0000-4000-a000-000000000c82";
  const prompt = "Create a 13-slide presentation.";
  const userEventId = "b0000000-0000-4000-a000-000000000c83";
  const refusal =
    "免费版每份演示文稿最多生成 12 页。需要我保留核心内容，先做一个 12 页的版本吗？";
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
  const url = `https://app.okou.ai/?settings=billing&billingView=plans&${PRESENTATION_PAYWALL_RUN_PARAM}=${runId}`;
  const offer = bare
    ? url
    : `如果想生成完整的 13 页，也可以[升级套餐](${url})。`;
  chat.completeRun(`${refusal}\n\n${offer}`);
  const link = await findFastControl(
    "link",
    bare ? "Compare plans" : "升级套餐",
  );
  expect(link).toHaveAttribute("href", url);
  expect(screen.getByText(refusal)).toBeInTheDocument();
  expect(screen.queryByTestId("plan-upgrade-card")).toBeNull();
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
  expect(
    queryFastControl("button", /Make 12 slides|View upgrade plans/),
  ).toBeNull();
  expect(suggestions).toHaveLength(0);
  expect(screen.queryByLabelText("Use this suggestion")).toBeNull();
  return { link, sent };
}

test("The inline upgrade link opens plans on click without sending a message", async () => {
  const { link, sent } = await showPresentationLimit();
  expect(link.closest("p")).toHaveTextContent(
    "如果想生成完整的 13 页，也可以升级套餐。",
  );
  const editor = await findComposer();
  await fill(editor, "My unsent notes");
  click(link);
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
  expect(sent).toStrictEqual([]);
  expect(editor).toHaveTextContent("My unsent notes");
});

test("The user can accept a shorter deck with a normal chat reply", async () => {
  const { sent } = await showPresentationLimit();
  const editor = await findComposer();
  await fill(editor, "可以");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(sent).toStrictEqual(["可以"]);
  });
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
});

test("A bare presentation URL from an older run remains a text link", async () => {
  const { link } = await showPresentationLimit(true);
  click(link);
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
});
