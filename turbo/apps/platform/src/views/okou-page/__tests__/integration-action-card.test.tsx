import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  actionLink,
  approval,
  approvalCard,
  chatWithActions,
  installApproval,
} from "./approval-story.ts";
import { mockReview, reviewId } from "./chat-action-fixture.ts";

const context = testContext();
const channels = [
  "email",
  "agentphone",
  "whatsapp",
  "slack",
  "discord",
  "teams",
  "telegram",
  "wechat",
  "feishu",
  "lark",
  "github",
] as const;
function channelReview(channel: (typeof channels)[number]) {
  return approval(
    { actionType: "channel.connect", arguments: { channel } },
    {
      title: "Connect " + channel,
      description: "Open settings and confirm the connection to continue.",
      actions: [{ id: "open" }],
    },
  );
}
test.each(channels)(
  "the %s settings handoff requires review, keeps the requested destination and never confirms a binding",
  async (channel) => {
    const view = channelReview(channel);
    const popup = context.mocks.browser.authWindow();
    const opened = context.mocks.browser.open(popup);
    const writes: unknown[] = [];
    const destination = "https://app.okou.ai/settings/" + channel;
    const user = userEvent.setup();
    installApproval(context, view);
    context.mocks.api(
      chatActionsContract.decide,
      ({ params, body, respond }) => {
        writes.push({ id: params.actionId, body });
        return respond(202, { url: destination });
      },
    );
    await chatWithActions(
      context,
      "[Open an unrelated account](" + actionLink + ")",
    );
    const previous = location.href;
    const card = await approvalCard(view.dialog.title);
    await user.click(card.getByText("Review"));
    const dialog = within(await screen.findByRole("dialog"));
    expect(dialog.getByText(view.dialog.description)).toBeInTheDocument();
    expect(writes).toStrictEqual([]);
    expect(opened.calls).toHaveLength(0);
    await user.click(dialog.getByText("Open settings"));
    await waitFor(() => {
      expect(popup.location.href).toBe(destination);
    });
    expect(popup.opener).toBeNull();
    expect(popup.closed).toBeFalsy();
    expect(location.href).toBe(previous);
    expect(writes).toStrictEqual([{ id: reviewId, body: { choice: "open" } }]);
    expect(card.queryByText(/Completed|Task queued/u)).toBeNull();
  },
);

test.each([
  "https://app.okou.ai/settings/slack",
  "https://app.okou.ai/settings/telegram?threadId=other",
  "https://app.link.com/approve",
  "https://app.okou.ai.example.org/settings/telegram",
])("reject a mismatched channel handoff to %s", async (url) => {
  const user = userEvent.setup();
  const view = channelReview("telegram");
  installApproval(context, view);
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    return respond(202, { url });
  });
  await chatWithActions(context, actionLink);
  const popup = context.mocks.browser.authWindow();
  context.mocks.browser.open(popup);
  const previous = location.href;
  const card = await approvalCard(view.dialog.title);
  await user.click(card.getByText("Review"));
  const dialog = within(await screen.findByRole("dialog"));
  await user.click(dialog.getByText("Open settings"));
  await dialog.findByText("Decision unconfirmed. Check the request status.");
  expect(popup.closed).toBeTruthy();
  expect(popup.location.href).toBe("about:blank");
  expect(location.href).toBe(previous);
  expect(card.queryByText(/Task queued/u)).toBeNull();
});

test("returning from settings reads the receipt without opening another window", async () => {
  const view = channelReview("slack");
  const popup = context.mocks.browser.authWindow();
  const opened = context.mocks.browser.open(popup);
  const url = "https://app.okou.ai/settings/slack";
  installApproval(context, view);
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    return respond(202, { url });
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(view.dialog.title);
  click(card.getByText("Review"));
  click(within(await screen.findByRole("dialog")).getByText("Open settings"));
  await waitFor(() => {
    expect(popup.location.href).toBe(url);
  });
  mockReview(context, view.request, reviewId, {
    ...view,
    status: "completed",
    dialog: { ...view.dialog, actions: [] },
  });
  window.dispatchEvent(new Event("focus"));
  await card.findByText("Completed");
  expect(opened.calls).toHaveLength(1);
});

test("a later turn cannot bind a channel from another chat", async () => {
  const { writes } = installApproval(context, {
    ...channelReview("agentphone"),
    threadId: crypto.randomUUID(),
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard("Unable to load this request.");
  expect(card.queryByText("Review")).toBeNull();
  expect(writes).toStrictEqual([]);
});
