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
} from "./approval-story.ts";
import { reviewId } from "./chat-action-fixture.ts";

const context = testContext();
const title = "Allow connector permissions?";
function permissions() {
  const items = ["slack", "gmail", "github", "google-drive", "notion"].map(
    (connectorSlug) => {
      return { connectorSlug, permission: "search" };
    },
  );
  return approval(
    { actionType: "connector.permission", arguments: { items } },
    {
      title,
      description: "Applies across all chats and accounts for each connector.",
      details: items.map((item) => {
        return item.connectorSlug + " · " + item.permission;
      }),
      actions: [{ id: "approve", durations: ["1h"] }, { id: "deny" }],
    },
  );
}

test("a short Markdown label cannot conceal the full list of requested services", async () => {
  const user = userEvent.setup();
  const view = permissions();
  const { writes } = installApproval(context, view);
  await chatWithActions(context, "**Check [only Slack](" + actionLink + ")**");
  const card = await approvalCard(title);
  expect(
    screen.getByText("Check only Slack", { selector: "strong" }),
  ).toBeInTheDocument();
  await user.click(card.getByText(/1 hour/i));
  const review = within(await screen.findByRole("dialog"));
  for (const name of view.dialog.details) {
    expect(review.getByText(name)).toBeInTheDocument();
  }
  expect(writes).toStrictEqual([]);
  await user.click(review.getByText(/1 hour/i));
  await card.findByText("Approved · Task queued");
  expect(writes).toStrictEqual([
    { id: reviewId, decision: { choice: "approve", duration: "1h" } },
  ]);
});

test("no control grants access before the verified batch arrives", async () => {
  const view = permissions();
  const release = context.mocks.deferred<void>();
  context.mocks.api(chatActionsContract.get, async ({ respond }) => {
    await release.promise;
    return respond(200, view);
  });
  await chatWithActions(context, "[Allow Gmail forever](" + actionLink + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  try {
    expect(card.getByText("Loading request…")).toBeInTheDocument();
    expect(card.queryByText(/Allow/i)).toBeNull();
    expect(card.queryByText("Details")).toBeNull();
  } finally {
    release.resolve();
  }
  await card.findByText(title);
  expect(card.queryByLabelText(/more/i)).toBeNull();
});

test("duplicate scopes in a malformed batch cannot offer a partial grant", async () => {
  const view = permissions();
  if (view.request.actionType !== "connector.permission") {
    throw new Error("Expected permissions");
  }
  const items = view.request.arguments.items;
  items.push(items[0]!);
  const { writes } = installApproval(context, view);
  await chatWithActions(context, actionLink);
  const card = await approvalCard("Unable to load this request.");
  expect(card.queryByText(/1 hour/i)).toBeNull();
  expect(writes).toStrictEqual([]);
});
