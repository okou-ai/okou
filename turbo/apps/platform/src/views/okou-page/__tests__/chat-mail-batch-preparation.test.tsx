import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  readyChat,
  RUN_PATH,
} from "./chat-capability-test-helpers.ts";
import {
  batchGmailDraft,
  batchMailId,
  batchMailPageFixture,
  batchMailUrl,
  batchRow,
  findMailButton,
  installBatchMailApi,
  MAIL_BATCH_OWNER_ID,
  MAIL_BATCH_STAFF_ORG_ID,
  mailResponse,
} from "./mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

test("Closing a batch retires row confirmation preparation suspended on a provider refresh", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  const refreshStarted = context.mocks.deferred<void>();
  const releaseRefresh = context.mocks.deferred<void>();
  let suspended = false;
  context.mocks.api(mailContract.getDraft, async ({ respond }) => {
    if (suspended) {
      refreshStarted.resolve();
      await releaseRefresh.promise;
    }
    return respond(200, mailResponse(id, mailbox.drafts.get(id)!));
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [id], "Refresh review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  click(await findMailButton("Review batch emails", card));
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  const row = batchRow(panel, id);
  click(await findMailButton("Expand reviewer@example.com · Proposal 1", row));
  const send = await findMailButton("Send", row);
  expect(send).toBeEnabled();

  try {
    suspended = true;
    mailbox.drafts.set(
      id,
      batchGmailDraft(1, { subject: "Refreshed proposal" }),
    );
    context.mocks.ably.triggerOnChannel(
      `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
      `mailDraftChanged:${id}`,
    );
    await refreshStarted.promise;
    click(send);
    click(await findMailButton("Close emails", panel));
    await waitFor(() => {
      expect(panel).not.toBeInTheDocument();
    });

    suspended = false;
    releaseRefresh.resolve();
    click(await findMailButton("Review batch emails", card));
    const reopened = await screen.findByTestId("mail-draft-batch-panel");
    await within(reopened).findByText("Refreshed proposal");
    const reopenedRow = batchRow(reopened, id);
    expect(screen.queryByRole("dialog", { name: "Send 1 email?" })).toBeNull();
    expect(mailbox.sends).toStrictEqual([]);
    expect(mailbox.discards).toStrictEqual([]);

    click(await findMailButton("Send", reopenedRow));
    const fresh = await screen.findByRole("dialog", { name: "Send 1 email?" });
    click(await findMailButton("Cancel", fresh));
    await waitFor(() => {
      expect(fresh).not.toBeInTheDocument();
    });
  } finally {
    if (!releaseRefresh.settled()) {
      releaseRefresh.resolve();
    }
  }
});
