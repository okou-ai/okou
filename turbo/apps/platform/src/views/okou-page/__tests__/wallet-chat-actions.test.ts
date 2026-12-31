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
import { reviewId } from "./chat-action-fixture.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
const context = testContext();
const verification =
  "https://hooks.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_";
const authorization =
  "https://login.link.com/auth?scope=userinfo%3Aread&state=" +
  "demo".repeat(12) +
  "&lang=en";
const purchase =
  "https://app.link.com/activity/approve/sample-coffee?locale=en&screen=review";
test("wallet-action-card-017 Ordinary and untrusted provider destinations retain their original links", async () => {
  const links = [
    authorization,
    purchase,
    verification,
    "https://login.link.com/help",
    "https://stripe.com/payments",
    "https://app.link.com.example.test/approve/fixture",
    "https://reader@app.link.com/approve/a",
    "https://app.link.com:8443/approve/b",
    "http://app.link.com/approve/c",
  ];
  await chatWithActions(
    context,
    links
      .map((url, index) => {
        return "[Reference " + String(index + 1) + "](" + url + ")";
      })
      .join("\n\n"),
  );
  for (const [index, url] of links.entries()) {
    await expect(
      findFastControl("link", "Reference " + String(index + 1)),
    ).resolves.toHaveAttribute("href", url);
  }
  expect(screen.queryByTestId("chat-action-card")).toBeNull();
  expect(
    queryFastControl("link", /^(?:Review|Authorize|Continue)$/),
  ).toBeNull();
});
function wallet(consent: boolean) {
  return approval(
    consent
      ? { actionType: "wallet.connect", arguments: {} }
      : { actionType: "wallet.approval", arguments: { requestId: reviewId } },
    {
      title: consent ? "Connect Link" : "Review purchase on Link",
      description: consent ? "Check the provider" : "Coffee · 10.00 USD",
      details: consent
        ? ["login.link.com"]
        : ["https://coffee.example.org", "Approval does not confirm payment."],
      actions: [{ id: "open" }],
    },
  );
}
test("a blocked window keeps the wallet review available without starting consent", async () => {
  const view = wallet(true);
  const { writes } = installApproval(context, view);
  context.mocks.browser.open(null);
  await chatWithActions(context, actionLink);
  const previous = location.href;
  const card = await approvalCard(view.dialog.title);
  click(card.getByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  click(modal.getByText("Review on Link"));
  await screen.findByText(/allow pop-ups for this site/i);
  expect(modal.getByText("Review on Link")).toBeEnabled();
  expect(location.href).toBe(previous);
  expect(writes).toStrictEqual([]);
});
test.each([
  authorization,
  purchase,
  verification,
  "https://app.link.com/approve?intent=lunch%2Ftwo&review=1",
])(
  "an explicit handoff preserves %s without reporting a payment or continuing the chat",
  async (url) => {
    const user = userEvent.setup();
    const view = wallet(url === authorization);
    const popup = context.mocks.browser.authWindow();
    const opened = context.mocks.browser.open(popup);
    const writes: unknown[] = [];
    installApproval(context, view);
    context.mocks.api(
      chatActionsContract.decide,
      ({ body, params, respond }) => {
        writes.push({ id: params.actionId, body });
        return respond(202, { url });
      },
    );
    await chatWithActions(
      context,
      "Before checkout\n\n[Review the receipt](" +
        actionLink +
        ")\n\nKeep the receipt.",
    );
    const previous = location.href;
    const card = await approvalCard(view.dialog.title);
    expect(screen.getByText("Keep the receipt.")).toBeInTheDocument();
    expect(card.getByText(view.dialog.description)).toBeInTheDocument();
    await user.click(card.getByText("Review"));
    const modal = within(await screen.findByRole("dialog"));
    for (const line of view.dialog.details) {
      expect(modal.getByText(line)).toBeInTheDocument();
    }
    expect(writes).toStrictEqual([]);
    expect(opened.calls).toHaveLength(0);
    await user.click(modal.getByText("Review on Link"));
    await waitFor(() => {
      expect(popup.location.href).toBe(url);
    });
    expect(popup.opener).toBeNull();
    expect(popup.closed).toBeFalsy();
    expect(location.href).toBe(previous);
    expect(writes).toStrictEqual([{ id: reviewId, body: { choice: "open" } }]);
    expect(card.queryByText(/Approved|Completed|Task queued/u)).toBeNull();
  },
);
test.each([
  "http://app.link.com/approve",
  "https://app.link.com:8443/approve",
  "https://app.link.com.example.org/approve",
  "https://user@app.link.com/approve",
  "https://hooks.stripe.com.example.org/3d_secure_2/hosted/test",
])("a wallet handoff rejects %s", async (url) => {
  const user = userEvent.setup();
  const view = wallet(false);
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
  const modal = within(await screen.findByRole("dialog"));
  await user.click(modal.getByText("Review on Link"));
  await modal.findByText("Decision unconfirmed. Check the request status.");
  expect(popup.closed).toBeTruthy();
  expect(popup.location.href).toBe("about:blank");
  expect(location.href).toBe(previous);
});
test.each(["expired", "cancelled", "denied", "completed"] as const)(
  "an authoritative %s wallet receipt cannot open Link or dispatch a second message",
  async (status) => {
    const view = wallet(false);
    const { writes } = installApproval(context, {
      ...view,
      status,
      dialog: { ...view.dialog, actions: [] },
    });
    await chatWithActions(context, actionLink);
    const card = await approvalCard(view.dialog.title);
    expect(
      card.getByText((text) => {
        return text.toLowerCase() === status;
      }),
    ).toBeInTheDocument();
    expect(card.queryByText("Review")).toBeNull();
    expect(card.queryByText(/Task queued/u)).toBeNull();
    expect(writes).toStrictEqual([]);
  },
);
