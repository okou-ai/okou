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
import { reviewId } from "./chat-action-fixture.ts";
const context = testContext();
const title = "Allow cloud browser access?";
function browser() {
  return approval(
    { actionType: "browser.authorize", arguments: {} },
    {
      title,
      description: "Use the cloud browser in this chat.",
      reviewRequired: false,
    },
  );
}
test("Browser approval queues the task at the server only after the member allows it", async () => {
  const user = userEvent.setup();
  const { writes } = installApproval(context, browser());
  await chatWithActions(context, "[Check the dashboard](" + actionLink + ")");
  const card = await approvalCard(title);
  await user.click(card.getByText("Details"));
  expect(writes).toStrictEqual([]);
  const dialog = within(await screen.findByRole("dialog"));
  await user.click(dialog.getByText("Allow"));
  await card.findByText("Approved · Task queued");
  expect(writes).toStrictEqual([
    { id: reviewId, decision: { choice: "approve" } },
  ]);
  expect(card.queryByText("Allow")).toBeNull();
});
test("Failed browser authorization leaves the task paused", async () => {
  const user = userEvent.setup();
  let writes = 0;
  const { path } = installApproval(context, browser());
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    writes++;
    return respond(409, {
      error: { code: "CONFLICT", message: "Request changed" },
    });
  });
  await standalone(context, path);
  const card = await approvalCard(title);
  await user.click(card.getByText("Allow"));
  const modal = within(await screen.findByRole("dialog"));
  await modal.findByText("Options changed. Review before approving.");
  expect(card.queryByText(/Task queued/u)).toBeNull();
  expect(writes).toBe(1);
});
test("A request from another chat cannot enable a browser or continue this task", async () => {
  const { writes } = installApproval(context, {
    ...browser(),
    threadId: crypto.randomUUID(),
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard("Unable to load this request.");
  expect(card.queryByText(title)).toBeNull();
  expect(card.queryByText("Allow")).toBeNull();
  expect(writes).toStrictEqual([]);
});
test("Reopened browser receipts never enable a second authorization", async () => {
  const { writes } = installApproval(context, {
    ...browser(),
    status: "approved",
    continued: true,
    dialog: { ...browser().dialog, actions: [] },
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(title);
  await card.findByText("Approved · Task queued");
  expect(card.queryByText("Allow")).toBeNull();
  expect(writes).toStrictEqual([]);
});
