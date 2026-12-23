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
  findComposer,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";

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
  const refusal = "Free workspaces can create up to 12 slides.";
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      ...billingPlanCapabilities("limited-free-1"),
      tier: "limited-free-1",
      credits: 500,
      onboardingPaymentPending: false,
    });
  });
  const chat = installMessageExperienceChat({
    threadId: THREAD_ID,
    activeRunIds: [runId],
    chatEvents: [
      {
        id: "b0000000-0000-4000-a000-000000000c83",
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
  return { chat, refusal, url };
}

test("A presentation limit opens plans only when the user clicks the link", async () => {
  const { chat, refusal, url } = await showPresentationLimit();
  chat.completeRun(`${refusal}\n\n${url}`);
  const link = await findFastControl("link", "Compare plans");
  expect(link).toHaveAttribute("href", url);
  expect(screen.getByText(refusal)).toBeVisible();
  expect(screen.queryByTestId("plan-upgrade-card")).toBeNull();
  const editor = await findComposer();
  await fill(editor, "My unsent notes");
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
  click(link);
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
  expect(editor).toHaveTextContent("My unsent notes");
});

test("A named presentation upgrade link stays in the original sentence", async () => {
  const { chat, refusal, url } = await showPresentationLimit();
  chat.completeRun(`${refusal} You can [upgrade](${url}) for 13 slides.`);
  const link = await findFastControl("link", "upgrade");
  expect(link.closest("p")).toHaveTextContent(
    `${refusal} You can upgrade for 13 slides.`,
  );
  expect(screen.queryByRole("dialog", { name: "Choose a plan" })).toBeNull();
});
