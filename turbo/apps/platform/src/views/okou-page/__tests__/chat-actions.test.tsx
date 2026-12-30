import {
  chatActionsContract,
  type ChatActionView,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-capability-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const id = "f0000000-0000-4000-a000-000000000801";
const path = "/actions/" + id;
const url = "https://app.okou.ai" + path;
function request(): ChatActionView {
  return {
    actionId: id,
    schemaVersion: 1,
    threadId: RUN_THREAD_ID,
    request: {
      actionType: "connector.permission",
      arguments: { items: [{ connectorSlug: "gmail", permission: "search" }] },
    },
    status: "pending",
    continued: false,
    expiresAt: "2031-02-01T12:00:00.000Z",
    dialog: {
      title: "Review access",
      description: "Read messages",
      reviewRequired: false,
      details: ["gmail · search"],
      actions: [{ id: "approve", durations: ["1h", "24h"] }, { id: "deny" }],
    },
  };
}
async function chat(text: string) {
  installCapabilityChat({
    events: completedConversation("Check these links.\n\n" + text),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  await screen.findByText("Check these links.");
}
test("a duration selection changes only the label and the primary button submits it once", async () => {
  const user = userEvent.setup();
  const view = request();
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    return respond(200, {
      ...view,
      status: "approved",
      continued: true,
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chat("[Review](" + url + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  await card.findByText("Review access");
  await user.click(card.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  expect(writes).toHaveLength(0);
  await user.click(card.getByText(/24 hours/i));
  await waitFor(() => {
    return expect(writes).toStrictEqual([
      { choice: "approve", duration: "24h" },
    ]);
  });
  await card.findByText(/Task queued/);
});
test("a single-duration batch requires opening details on the standalone page", async () => {
  const user = userEvent.setup();
  const view = request();
  view.dialog.reviewRequired = true;
  view.dialog.actions = [{ id: "approve", durations: ["1h"] }, { id: "deny" }];
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    return respond(200, {
      ...view,
      status: "denied",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await setupPage({ context, path, host: "app.okou.ai" });
  const card = within(await screen.findByTestId("chat-action-card"));
  expect(card.queryByLabelText(/more/i)).toBeNull();
  await user.click(await card.findByText(/1 hour/i));
  const modal = within(await screen.findByRole("dialog"));
  expect(modal.getByText("gmail · search")).toBeInTheDocument();
  expect(writes).toHaveLength(0);
  await user.click(modal.getByText("Deny"));
  await card.findByText("Denied");
  expect(writes).toStrictEqual([{ choice: "deny" }]);
});
test("historical, modified and foreign URLs stay ordinary links without action reads", async () => {
  let reads = 0;
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    reads++;
    return respond(200, request());
  });
  const links = [
    "https://app.okou.ai/mail/drafts/" + id,
    "https://app.okou.ai/connectors/permissions?permission=search",
    "https://app.okou.ai/chats/" +
      RUN_THREAD_ID +
      "?remoteConnectionApproval=" +
      id,
    "https://app.okou.ai/chats/" +
      RUN_THREAD_ID +
      "#gmail-attachment?file=invoice.pdf",
    "https://app.okou.ai/remote/permissions/batch?items=old",
    "https://app.okou.ai.attacker.example" + path,
    "https://other@app.okou.ai" + path,
    "https://app.okou.ai:9000" + path,
    "https://other-app.vm7.ai" + path,
    "https://api.okou.ai" + path,
    url + "?duration=always",
    url + "#approve",
    "https://app.okou.ai/actions/" + id.toUpperCase(),
    "https://app.okou.ai/actions/00000000-0000-0000-0000-000000000000",
  ];
  await chat(
    links
      .map((link, i) => {
        return "[Original " + i + "](" + link + ")";
      })
      .join("\n\n"),
  );
  await screen.findByText("Original 8");
  expect(screen.queryByTestId("chat-action-card")).toBeNull();
  expect(reads).toBe(0);
});

test("a narrowed policy forces a new review before a second submission", async () => {
  const user = userEvent.setup();
  const view = request();
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    if (writes.length === 1) {
      view.dialog.actions = [
        { id: "approve", durations: ["1h"] },
        { id: "deny" },
      ];
      view.dialog.details = ["A one-hour limit now applies"];
      view.dialog.reviewRequired = true;
      return respond(409, {
        error: { message: "Policy changed", code: "CONFLICT" },
      });
    }
    return respond(200, {
      ...view,
      status: "approved",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chat("[Review](" + url + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  await user.click(await card.findByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  await user.click(card.getByText(/24 hours/i));
  const modal = within(await screen.findByRole("dialog"));
  await modal.findByText("A one-hour limit now applies");
  expect(writes).toStrictEqual([{ choice: "approve", duration: "24h" }]);
  expect(modal.queryByLabelText(/more/i)).toBeNull();
  await user.click(modal.getByText(/1 hour/i));
  await card.findByText("Approved");
  expect(writes[1]).toStrictEqual({ choice: "approve", duration: "1h" });
});
