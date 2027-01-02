import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  approval,
  approvalCard,
  installApproval,
  standalone,
} from "../../okou-page/__tests__/approval-story.ts";
import { reviewId } from "../../okou-page/__tests__/chat-action-fixture.ts";
const context = testContext();
const title = "Allow access to Work?";
const connectionId = "a0111111-2222-4111-8111-111111111111";
const account = approval(
  {
    actionType: "connector.account",
    arguments: {
      connectionId,
      target: { kind: "builtin", connectorSlug: "slack" },
    },
  },
  {
    title,
    description: "Applies to all chats.",
    details: ["Slack · Work"],
    actions: [{ id: "approve", durations: ["1h", "24h"] }, { id: "deny" }],
  },
);
test.each(["approve", "deny"] as const)(
  "a member can %s an exact account after review without client supplied grantee or account claims",
  async (choice) => {
    const user = userEvent.setup();
    const { path, writes } = installApproval(context, account);
    await standalone(context, path);
    const card = await approvalCard(title);
    await user.click(card.getByText("Review"));
    const modal = within(await screen.findByRole("dialog"));
    await user.click(modal.getByLabelText(/more/i));
    await user.click(await screen.findByText(/24 hours/i));
    expect(modal.getByText("Slack · Work")).toBeInTheDocument();
    expect(writes).toStrictEqual([]);
    await user.click(
      modal.getByText(choice === "approve" ? /24 hours/i : "Deny"),
    );
    await card.findByText(
      choice === "approve" ? "Approved · Task queued" : "Denied",
    );
    expect(writes).toStrictEqual([
      {
        id: reviewId,
        decision:
          choice === "approve" ? { choice, duration: "24h" } : { choice },
      },
    ]);
  },
);

test("query parameters and fragments on an action URL load normally and cannot change the approval scope", async () => {
  const user = userEvent.setup();
  const { path, writes } = installApproval(context, account);
  await standalone(
    context,
    path +
      "?utm_source=chatgpt.com&orgId=other&userId=other&duration=always&threadId=other&connectorSlug=gmail#allow",
  );
  const card = await approvalCard(title);
  await user.click(card.getByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  expect(modal.getByText("Slack · Work")).toBeInTheDocument();
  await user.click(modal.getByText(/1 hour/i));
  await card.findByText("Approved · Task queued");
  expect(writes).toStrictEqual([
    {
      id: reviewId,
      decision: { choice: "approve", duration: "1h" },
    },
  ]);
});

test("a member losing chat access after review cannot change an account grant", async () => {
  const user = userEvent.setup();
  const { path } = installApproval(context, account);
  let writes = 0;
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    writes++;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Private account name" },
    });
  });
  await standalone(context, path);
  const card = await approvalCard(title);
  await user.click(card.getByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  await user.click(modal.getByText(/1 hour/i));
  await card.findByText("Expired");
  expect(card.queryByText("Check status")).toBeNull();
  expect(screen.queryByText(title)).toBeNull();
  expect(card.queryByText("Review")).toBeNull();
  expect(writes).toBe(1);
  expect(card.queryByText(/Approved/u)).toBeNull();
  expect(screen.queryByText("Private account name")).toBeNull();
});
