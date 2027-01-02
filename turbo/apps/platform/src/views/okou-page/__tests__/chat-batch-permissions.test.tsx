import {
  chatActionsContract,
  type ChatAction,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within, waitFor } from "@testing-library/react";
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
type Items = Extract<
  ChatAction,
  { actionType: "connector.permission" }
>["arguments"]["items"];
function batchItems(): Items {
  return [
    { connectorSlug: "gmail", permission: "search" },
    { connectorSlug: "slack", permission: "search" },
  ];
}
function batch(scopes = batchItems(), id = reviewId) {
  return approval(
    { actionType: "connector.permission", arguments: { items: scopes } },
    {
      title,
      description: "Applies across all chats and accounts for each connector.",
      details: scopes.map((item) => {
        return item.connectorSlug + " · " + item.permission;
      }),
      actions: [
        { id: "approve", durations: ["1h", "24h", "always"] },
        { id: "deny" },
      ],
    },
    id,
  );
}

test.each([2, 20])(
  "review all %i scopes, including the same operation across connectors, before one decision",
  async (size) => {
    const user = userEvent.setup();
    const view = batch(
      Array.from({ length: size }, (_, index) => {
        const item = batchItems()[index % 2]!;
        return {
          ...item,
          permission: item.permission + "-" + Math.floor(index / 2),
        };
      }),
    );
    const { writes } = installApproval(context, view);
    await chatWithActions(context, "[Grant only Slack](" + actionLink + ")");
    const card = await approvalCard(title);
    await user.click(card.getByText("Review"));
    const modal = within(await screen.findByRole("dialog"));
    expect(modal.getAllByRole("listitem")).toHaveLength(size);
    for (const value of view.dialog.details) {
      expect(modal.getByText(value)).toBeInTheDocument();
    }
    await user.click(modal.getByLabelText(/more/i));
    await user.click(await screen.findByText(/24 hours/i));
    expect(writes).toStrictEqual([]);
    await user.click(modal.getByText(/24 hours/i));
    await card.findByText("Approved · Task queued");
    expect(writes).toStrictEqual([
      { id: reviewId, decision: { choice: "approve", duration: "24h" } },
    ]);
  },
);

test("two copies of the issued batch share a pending decision until the receipt arrives", async () => {
  const user = userEvent.setup();
  const view = batch();
  const start = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const writes: ChatActionDecision[] = [];
  installApproval(context, view);
  context.mocks.api(chatActionsContract.decide, async ({ body, respond }) => {
    writes.push(body);
    start.resolve();
    await release.promise;
    return respond(200, {
      ...view,
      status: "approved",
      continued: true,
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chatWithActions(context, actionLink + "\n\nAgain\n\n" + actionLink);
  const [first, second] = await screen.findAllByText(title);
  const card = within(
    first!.closest<HTMLElement>('[data-testid="chat-action-card"]')!,
  );
  const copy = within(
    second!.closest<HTMLElement>('[data-testid="chat-action-card"]')!,
  );
  await user.click(card.getByText("Review"));
  await user.click(
    within(await screen.findByRole("dialog")).getByText(/1 hour/i),
  );
  try {
    await start.promise;
    expect(copy.getByText("Review").closest("button")).toBeDisabled();
    expect(card.queryByText(/Task queued/u)).toBeNull();
  } finally {
    release.resolve();
  }
  await card.findByText("Approved · Task queued");
  await copy.findByText("Approved · Task queued");
  expect(writes).toStrictEqual([{ choice: "approve", duration: "1h" }]);
});

test("equal scopes in distinct requests cannot share a duration or decision", async () => {
  const user = userEvent.setup();
  const nextId = crypto.randomUUID();
  const first = batch();
  const second = batch(batchItems(), nextId);
  installApproval(context, first);
  const { writes } = installApproval(context, second);
  await chatWithActions(
    context,
    actionLink + "\n\nSeparately\n\nhttps://app.okou.ai/actions/" + nextId,
  );
  await waitFor(() => {
    expect(screen.getAllByText(title)).toHaveLength(2);
  });
  const [a, b] = screen.getAllByTestId("chat-action-card");
  await user.click(within(b!).getByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  await user.click(modal.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  expect(modal.getByText(/24 hours/i)).toBeInTheDocument();
  await user.click(modal.getByText("Deny"));
  await within(b!).findByText("Denied");
  await user.click(within(a!).getByText("Review"));
  expect(
    within(await screen.findByRole("dialog")).getByText(/1 hour/i),
  ).toBeInTheDocument();
  expect(writes).toStrictEqual([{ id: nextId, decision: { choice: "deny" } }]);
});

test("the batch stays unavailable if the server withdraws a scope during review", async () => {
  const user = userEvent.setup();
  const view = batch();
  let available = true;
  let submissions = 0;
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return available
      ? respond(200, view)
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Private catalog information" },
        });
  });
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    submissions++;
    available = false;
    return respond(409, { error: { code: "CONFLICT", message: "Changed" } });
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(title);
  await user.click(card.getByText("Review"));
  const dialog = within(await screen.findByRole("dialog"));
  await user.click(dialog.getByText(/1 hour/i));
  await card.findByText("Expired");
  expect(card.queryByText("Check status")).toBeNull();
  expect(dialog.queryByText(/1 hour/i)).toBeNull();
  expect(dialog.queryByText(/gmail · search/u)).toBeNull();
  expect(screen.queryByText(/Private catalog/u)).toBeNull();
  expect(submissions).toBe(1);
});
