import {
  chatActionsContract,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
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
} from "./approval-story.ts";
import { reviewId } from "./chat-action-fixture.ts";

const context = testContext();
const title = "Allow gmail · send?";
const scope = "Applies across all chats and accounts for each connector.";
function permission() {
  return approval(
    {
      actionType: "connector.permission",
      arguments: { items: [{ connectorSlug: "gmail", permission: "send" }] },
    },
    {
      title,
      description: scope,
      details: ["gmail · send"],
      actions: [{ id: "approve", durations: ["1h", "24h"] }, { id: "deny" }],
      reviewRequired: false,
    },
  );
}

test("the member reviews the verified operation, even when the link suggests another tool", async () => {
  const user = userEvent.setup();
  const { writes } = installApproval(context, permission());
  await chatWithActions(context, "[只读取 Slack](" + actionLink + ")");
  const card = await approvalCard(title);
  expect(card.getByText(scope)).toBeInTheDocument();
  expect(card.queryByText(/Slack/u)).toBeNull();
  await user.click(card.getByText("Details"));
  const modal = within(await screen.findByRole("dialog"));
  expect(modal.getByText("gmail · send")).toBeInTheDocument();
  await user.keyboard("{Escape}");
  expect(writes).toStrictEqual([]);
  await user.click(card.getByText(/1 hour/i));
  await card.findByText(/Task queued/u);
  expect(writes).toStrictEqual([
    { id: reviewId, decision: { choice: "approve", duration: "1h" } },
  ]);
});

test.each(["denied", "expired", "cancelled", "completed"] as const)(
  "a %s request stays read only even on repeated appearances",
  async (status) => {
    const view = permission();
    const { writes } = installApproval(context, {
      ...view,
      status,
      dialog: { ...view.dialog, actions: [] },
    });
    await chatWithActions(
      context,
      actionLink + "\n\nSame request\n\n" + actionLink,
    );
    const copies = await screen.findAllByText((text) => {
      return text.toLowerCase() === status;
    });
    expect(copies).toHaveLength(2);
    expect(screen.queryByText(/1 hour/i)).toBeNull();
    expect(screen.queryByLabelText(/more options/i)).toBeNull();
    expect(writes).toStrictEqual([]);
  },
);

test.each(["id", "thread"] as const)(
  "a mismatching %s from a read cannot expose a tool or issue a grant",
  async (scenario) => {
    const view = permission();
    const { writes } = installApproval(context, view);
    context.mocks.api(chatActionsContract.get, ({ respond }) => {
      return respond(200, {
        ...view,
        [scenario === "id" ? "actionId" : "threadId"]: crypto.randomUUID(),
      });
    });
    await chatWithActions(context, actionLink);
    const card = await approvalCard("Unable to load this request.");
    expect(card.queryByText(title)).toBeNull();
    expect(card.queryByText("Details")).toBeNull();
    expect(writes).toStrictEqual([]);
  },
);

test("only an explicit retry can resubmit an uncertain grant, with the same action and selected duration", async () => {
  const user = userEvent.setup();
  const view = permission();
  installApproval(context, view);
  const writes: { actionId: string; decision: ChatActionDecision }[] = [];
  context.mocks.api(chatActionsContract.decide, ({ params, body, respond }) => {
    writes.push({ actionId: params.actionId, decision: body });
    if (writes.length === 1) {
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Private refusal" },
      });
    }
    return respond(200, {
      ...view,
      status: "approved",
      continued: false,
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(title);
  await user.click(card.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  await user.click(card.getByText(/24 hours/i));
  await card.findByText("Decision unconfirmed. Check the request status.");
  expect(writes).toHaveLength(1);
  expect(card.queryByText(/Private refusal/u)).toBeNull();
  expect(card.queryByText(/Task queued/u)).toBeNull();
  expect(card.queryByText(/24 hours/i)).toBeNull();
  await user.click(card.getByText("Review"));
  const review = within(await screen.findByRole("dialog"));
  await user.click(review.getByText(/24 hours/i));
  await card.findByText("Approved");
  const expected = {
    actionId: reviewId,
    decision: { choice: "approve", duration: "24h" },
  };
  expect(writes).toStrictEqual([expected, expected]);
});
