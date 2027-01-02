import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  actionLink,
  approval,
  approvalCard,
  chatWithActions,
  installApproval,
  standalone,
} from "./approval-story.ts";
import { mockReview, reviewId } from "./chat-action-fixture.ts";

const context = testContext();
const accountId = "ac000062-0000-4000-8000-000000000054";
const title = "Reset Codex usage?";
const reset = approval(
  { actionType: "subscription.reset", arguments: { accountId } },
  {
    title,
    description: "This uses one reset credit.",
    details: [
      "member1@example.test",
      "Remaining resets: 3",
      "5h remaining: 0%",
      "Weekly remaining: 60%",
      "Next reset credit expires: 2030-10-02T03:00:00Z",
    ],
  },
);

test("review the exact account, quota windows and expiry before consuming a credit", async () => {
  const user = userEvent.setup();
  const { writes } = installApproval(context, reset);
  await chatWithActions(context, actionLink);
  const card = await approvalCard(title);
  expect(card.queryByText("Use 1 reset credit")).toBeNull();
  await user.click(card.getByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  for (const line of reset.dialog.details) {
    expect(modal.getByText(line)).toBeInTheDocument();
  }
  expect(modal.queryByText(accountId)).toBeNull();
  expect(writes).toStrictEqual([]);
  await user.click(modal.getByText("Deny"));
  await card.findByText("Denied");
  expect(writes).toStrictEqual([
    { id: reviewId, decision: { choice: "deny" } },
  ]);
});

test.each([
  "Codex usage reset",
  "No reset credit available",
  "No usage needed resetting",
  "Reset credit already redeemed",
])(
  "the standalone reset waits for a provider receipt and shows the reported outcome %s",
  async (receipt) => {
    const user = userEvent.setup();
    const writes: unknown[] = [];
    const path = mockReview(context, reset.request, reviewId, reset);
    context.mocks.api(
      chatActionsContract.decide,
      ({ params, body, respond }) => {
        writes.push({ params: { actionId: params.actionId }, body });
        return respond(200, {
          ...reset,
          status: "completed",
          dialog: {
            ...reset.dialog,
            title: receipt,
            description: receipt,
            actions: [],
          },
        });
      },
    );
    await standalone(context, path);
    const card = await approvalCard(title);
    await user.click(card.getByText("Review"));
    const modal = within(await screen.findByRole("dialog"));
    expect(writes).toStrictEqual([]);
    await user.click(modal.getByText("Use 1 reset credit"));
    await card.findByText(receipt);
    expect(card.queryByText("Use 1 reset credit")).toBeNull();
    expect(card.queryByText(/Task queued/u)).toBeNull();
    expect(writes).toStrictEqual([
      { params: { actionId: reviewId }, body: { choice: "approve" } },
    ]);
  },
);

test("a missing identity never falls back to the internal account ID", async () => {
  const user = userEvent.setup();
  const { path } = installApproval(context, {
    ...reset,
    dialog: { ...reset.dialog, details: ["Remaining resets: 1"] },
  });
  await standalone(context, path);
  const card = await approvalCard(title);
  await user.click(card.getByText("Review"));
  const modal = await screen.findByRole("dialog");
  expect(modal).not.toHaveTextContent(accountId);
  expect(modal).toHaveTextContent("Remaining resets: 1");
});

test("an unavailable account cannot be reset or identified from a chat link", async () => {
  mockReview(context, null);
  await chatWithActions(context, actionLink);
  const card = await approvalCard("Expired");
  expect(card.queryByText("Check status")).toBeNull();
  expect(card.queryByText("Use 1 reset credit")).toBeNull();
  expect(screen.queryByText(accountId)).toBeNull();
});

test("a reset awaiting provider confirmation never reports success or offers another reset", async () => {
  const pending = "Reset approved, provider confirmation pending";
  installApproval(context, {
    ...reset,
    status: "approved",
    dialog: {
      ...reset.dialog,
      title: pending,
      description: pending,
      actions: [],
    },
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(pending);
  expect(card.queryByText("Use 1 reset credit")).toBeNull();
  expect(card.queryByText("Completed")).toBeNull();
  expect(card.queryByText("Codex usage reset")).toBeNull();
});
