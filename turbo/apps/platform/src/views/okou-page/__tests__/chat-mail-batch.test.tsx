import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  mailContract,
  type MailDraft,
  type GmailApproval,
} from "@okouai/api-contracts/contracts/mail";
import {
  mailDraftChangedEvent,
  sessionOutputChannelName,
} from "@okouai/api-contracts/validators/realtime";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { createChatEvent } from "../../../mocks/mock-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-capability-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findLink,
  promptEvent,
} from "./chat-run-test-fixtures.ts";
import {
  mockSplitAttachmentChats,
  SECOND_ATTACHMENT_THREAD_ID,
} from "./chat-attachment-test-helpers.ts";
import {
  batchGmailDraft,
  batchMailId,
  batchMailPath,
  batchMailPageFixture,
  batchMailRefUrl,
  batchMailUrl,
  batchOutlookDraft,
  batchRow,
  expectMailActionBlocked,
  expectSelectionBlocked,
  findBatchSendButton,
  findBatchStatus,
  findMailButton,
  installBatchMailApi,
  installBatchRefApi,
  MAIL_BATCH_OWNER_ID,
  MAIL_BATCH_STAFF_ORG_ID,
  MAIL_BATCH_TIMESTAMP,
  mailButton,
  mailResponse,
  mockMailReviews,
  singleMailUrl,
} from "./mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

function notifyDraftChanged(id: string) {
  context.mocks.ably.triggerOnChannel(
    `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
    mailDraftChangedEvent(id),
  );
}

async function openBatch(card?: HTMLElement): Promise<HTMLElement> {
  const shell =
    card ?? (await screen.findByTestId("mail-draft-batch-card-shell"));
  click(await findMailButton("Review batch emails", shell));
  return await screen.findByTestId("mail-draft-batch-panel");
}

async function closeBatch(panel: HTMLElement): Promise<void> {
  const close = await waitFor(() => {
    const button = mailButton("Close emails", panel);
    expect(button).toBeEnabled();
    return button!;
  });
  click(close);
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
}

function selectMail(panel: HTMLElement, number: number): void {
  click(
    within(batchRow(panel, batchMailId(number))).getByRole("checkbox", {
      name: `Select Proposal ${String(number)}`,
    }),
  );
}

async function sendConfirmation(quantity: number): Promise<HTMLElement> {
  return await screen.findByRole("dialog", {
    name: `Send ${String(quantity)} ${quantity === 1 ? "email" : "emails"}?`,
  });
}

test("One batch card opens the existing sidebar, expands without sending, and sends only the human-selected member", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const unrelated = batchMailId(99);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchOutlookDraft(2)],
    [unrelated, batchGmailDraft(99)],
  ]);
  // The full thread has another draft: a batch must never become Manage emails.
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: [...mailbox.drafts].map(([mailDraftId, draft]) => {
        return {
          mailDraftId,
          subject: draft.subject,
          from: draft.from,
          status: "draft" as const,
          createdAt: draft.createdAt,
        };
      }),
    });
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [first, second], "Partner review"),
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
  expect(within(card).getByText("Partner review")).toBeInTheDocument();
  expect(screen.getAllByTestId("mail-draft-batch-card-shell")).toHaveLength(1);
  expect(screen.queryAllByTestId("mail-draft-card-shell")).toHaveLength(0);
  expect(mailbox.sends).toStrictEqual([]);

  await within(card).findByText("2 emails");
  await within(card).findByText("Draft");
  const panel = await openBatch(card);
  expect(panel).toHaveAttribute("aria-label", "Partner review");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  const gmail = batchRow(panel, first);
  const outlook = batchRow(panel, second);
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(2);
  expect(within(panel).queryByText("Proposal 99")).toBeNull();
  expect(gmail).toHaveTextContent("reviewer@example.com");
  expect(outlook).toHaveTextContent("partner@example.com");
  expect(gmail).not.toHaveTextContent("studio@example.com");
  expect(outlook).not.toHaveTextContent("sales@example.com");
  expect(
    within(gmail).getByRole("checkbox", { name: "Select Proposal 1" }),
  ).toBeChecked();
  expect(
    within(outlook).getByRole("checkbox", { name: "Select Proposal 2" }),
  ).toBeChecked();

  click(await findMailButton("Expand all", panel));

  await expect(
    within(gmail).findByText("Message contents 1"),
  ).resolves.toBeInTheDocument();
  expect(within(outlook).getByText("Message contents 2")).toBeInTheDocument();
  expect(
    queryAllByRoleFast("link", gmail).find((link) => {
      return link.textContent?.trim() === "Open in Gmail";
    }),
  ).toHaveAttribute("href", expect.stringContaining("mail.google.com"));
  expect(
    queryAllByRoleFast("link", outlook).find((link) => {
      return link.textContent?.trim() === "Open in Outlook";
    }),
  ).toHaveAttribute("href", "https://outlook.office.com/mail/deeplink/read/2");
  expect(
    within(outlook).getByRole("checkbox", { name: "Select Proposal 2" }),
  ).toBeChecked();
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);

  await expect(
    findBatchSendButton(panel, "Send 2 emails"),
  ).resolves.toBeEnabled();
  // Ready members start selected; leave only the Outlook member selected.
  selectMail(panel, 1);
  click(await findBatchSendButton(panel, "Send 1 email"));

  const cancelled = await sendConfirmation(1);
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Cancel", cancelled));
  await waitFor(() => {
    expect(cancelled).not.toBeInTheDocument();
  });
  expect(mailbox.sends).toStrictEqual([]);

  click(await findBatchSendButton(panel, "Send 1 email"));
  const confirmation = await sendConfirmation(1);
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Send", confirmation));

  await findBatchStatus(panel, second, "Sent");
  await waitFor(() => {
    expect(confirmation).not.toBeInTheDocument();
  });
  notifyDraftChanged(second);
  await within(card).findByText("2 emails · 1 sent");
  await within(card).findByText("1 draft");
  expect(mailbox.sends).toStrictEqual([second]);
  expect(
    within(batchRow(panel, first)).getByRole("checkbox", {
      name: "Select Proposal 1",
    }),
  ).toBeEnabled();
  expectSelectionBlocked(batchRow(panel, second), "Proposal 2");
  expect(location.pathname).toBe(RUN_PATH);
});

test("A batch card counts sent and unsent members from the batch read before any draft is read", async () => {
  const ids = [1, 2, 3, 4].map(batchMailId);
  const mailbox = installBatchMailApi(context, [
    [
      ids[0]!,
      batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
    ],
    [ids[1]!, batchGmailDraft(2)],
    [ids[2]!, batchGmailDraft(3)],
  ]);
  installCapabilityChat({
    events: completedConversation(batchMailUrl(context, ids, "Mixed review")),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();

  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  // One sent, two unsent, and one member that no longer exists.
  await within(card).findByText("4 emails · 1 sent");
  expect(within(card).getByText("2 drafts")).toBeInTheDocument();
  expect(mailbox.reads).toStrictEqual([]);
  expect(mailbox.reviews).toStrictEqual([]);

  const panel = await openBatch(card);
  await findBatchSendButton(panel, "Send 2 emails");
  expect(mailbox.sends).toStrictEqual([]);
});

test.each([1, 6])(
  "A %i-email chat card labels a bounce and shows it on the affected row",
  async (count) => {
    const ids = Array.from({ length: count }, (_, index) => {
      return batchMailId(index + 1);
    });
    const mailbox = installBatchMailApi(
      context,
      ids.map((id, index) => {
        return [
          id,
          batchGmailDraft(index + 1, {
            status: index < 4 ? "sent" : "draft",
            bounces: [],
          }),
        ] as const;
      }),
    );
    installCapabilityChat({
      events: completedConversation(
        batchMailUrl(context, ids, "Delivery review"),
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
    await within(card).findByText(count === 1 ? "Sent" : "2 drafts");

    const first = ids[0]!;
    mailbox.drafts.set(first, {
      ...mailbox.drafts.get(first)!,
      bounces: [
        {
          recipient: "reviewer@example.com",
          reason: "address_not_found",
          bouncedAt: MAIL_BATCH_TIMESTAMP,
        },
      ],
    });
    context.mocks.ably.triggerOnChannel(
      `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
      `mailDraftChanged:${first}`,
    );

    // One email: the badge says Bounced. Several: the badge keeps its status
    // and the progress line counts the bounce.
    await within(card).findByText(count === 1 ? "Bounced" : "1 bounced");
    expect(
      within(card).getByText(count === 1 ? "Bounced" : "2 drafts"),
    ).toBeInTheDocument();
    expect(within(card).getByText(/^\d+ emails?/)).toHaveTextContent(
      count === 1 ? "1 email" : "6 emails · 4 sent · 1 bounced",
    );
    expect(within(card).queryAllByText("Bounced")).toHaveLength(
      count === 1 ? 1 : 0,
    );
    const panel = await openBatch(card);
    await findBatchStatus(panel, first, "Bounced");
    const row = batchRow(panel, first);
    click(
      await findMailButton("Expand reviewer@example.com · Proposal 1", row),
    );
    await within(row).findByText("Message contents 1");
    expect(within(row).getByText("Bounced")).toBeInTheDocument();
    expect(
      within(row).getByText("reviewer@example.com · Address not found"),
    ).toBeInTheDocument();
    if (count > 1) {
      await findBatchStatus(panel, ids[1]!, "Sent");
    }
  },
);

test("The chat card uses a fresher batch status when a message was sent after its detail read", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  mockMailReviews(context, (id) => {
    const draft = mailbox.drafts.get(id)!;
    if (id === second) {
      // Another client sends this message after the detail snapshot was taken.
      mailbox.drafts.set(
        second,
        batchGmailDraft(2, {
          status: "sent",
          sentAt: MAIL_BATCH_TIMESTAMP,
        }),
      );
    }
    return draft;
  });
  installCapabilityChat({
    events: completedConversation(batchMailUrl(context, [first, second])),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  await within(card).findByText("Draft");
  const panel = await openBatch(card);
  await within(panel).findByText("Proposal 2");
  notifyDraftChanged(second);
  await within(card).findByText("2 emails · 1 sent");
  expect(mailbox.batchReads).toHaveLength(4);
  expect(mailbox.sends).toStrictEqual([]);
});

test("The review shows stored counts and resolved rows in batch order while the first draft is pending", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const third = batchMailId(3);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchOutlookDraft(2)],
    [third, batchGmailDraft(3)],
  ]);
  const reads: string[] = [];
  const release = context.mocks.deferred<void>();
  const releaseSecond = context.mocks.deferred<void>();
  mockMailReviews(context, async (id) => {
    reads.push(id);
    if (id === first) {
      await release.promise;
      mailbox.drafts.set(
        first,
        batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
      );
    } else if (id === second) {
      await releaseSecond.promise;
      mailbox.drafts.set(
        second,
        batchOutlookDraft(2, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
      );
    }
    return mailbox.drafts.get(id);
  });
  const url = batchMailUrl(context, [first, second, third], "Partner review");
  installCapabilityChat({
    events: completedConversation(url),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  try {
    await within(card).findByText("Draft");
    expect(within(card).getByText("Partner review")).toBeInTheDocument();
    expect(within(card).getByText("3 emails")).toBeInTheDocument();
    expect(
      within(card).queryByTestId("mail-draft-batch-card-loading"),
    ).not.toBeInTheDocument();
    // The card's statuses come with the batch; no member draft is read.
    expect(mailbox.batchReads).toStrictEqual([
      new URL(url).searchParams.get("batch"),
    ]);
    expect(reads).toStrictEqual([]);
    const panel = await openBatch(card);
    await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent(
      "3",
    );
    await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("0");
    await within(panel).findByText("Proposal 3");
    expect(within(panel).queryByText("Proposal 1")).not.toBeInTheDocument();
    const selectReady = within(panel).getByRole("checkbox", {
      name: "Select all ready emails",
    });
    click(selectReady);
    const thirdCheckbox = within(batchRow(panel, third)).getByRole("checkbox");
    await waitFor(() => {
      expect(thirdCheckbox).toBeChecked();
    });
    click(selectReady);
    await waitFor(() => {
      expect(thirdCheckbox).not.toBeChecked();
    });
    click(await findMailButton("Expand all", panel));
    await within(panel).findByText("Message contents 3");

    // An empty filter is usable even while two details are outstanding.
    click(await findMailButton("Sent", panel));
    await within(panel).findByText("No matching emails");
    await expect(findMailButton("Sent", panel)).resolves.toHaveAttribute(
      "aria-pressed",
      "true",
    );
    click(await findMailButton("Drafts", panel));
    await within(panel).findByText("Message contents 3");
    click(await findMailButton("Collapse all", panel));
    click(await findMailButton("All", panel));
    releaseSecond.resolve();
    await findBatchStatus(panel, second, "Sent");
    click(await findMailButton("Drafts", panel));
    await within(panel).findByText("Proposal 3");
    expect(within(panel).queryByText("Proposal 2")).not.toBeInTheDocument();
    await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent(
      "2",
    );
    await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("1");
    click(await findMailButton("Sent", panel));
    await within(panel).findByText("Proposal 2");
    expect(within(panel).queryByText("Proposal 3")).not.toBeInTheDocument();
    click(await findMailButton("All", panel));
    await within(panel).findByText("Proposal 3");
  } finally {
    release.resolve();
    if (!releaseSecond.settled()) {
      releaseSecond.resolve();
    }
  }
  const panel = screen.getByTestId("mail-draft-batch-panel");
  await findBatchStatus(panel, first, "Sent");
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toStrictEqual([
    batchRow(panel, first),
    batchRow(panel, second),
    batchRow(panel, third),
  ]);
  await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent("1");
  await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("2");
  expect(
    within(batchRow(panel, third)).getByRole("checkbox"),
  ).not.toBeChecked();
  notifyDraftChanged(first);
  await within(card).findByText("3 emails · 2 sent");
  await waitFor(() => {
    return expect(mailbox.batchReads).toHaveLength(4);
  });
  expect(reads).toHaveLength(3);
  expect(mailbox.sends).toStrictEqual([]);
});

test("CC-only and BCC-only drafts are ready and sendable in the same batch", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  installBatchMailApi(context, [
    [first, batchGmailDraft(1, { to: [], cc: ["reviewer@example.com"] })],
    [second, batchOutlookDraft(2, { to: [], bcc: ["partner@example.com"] })],
  ]);
  installCapabilityChat({
    events: completedConversation(batchMailUrl(context, [first, second])),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const panel = await openBatch();
  const send = await findBatchSendButton(panel, "Send 2 emails");
  expect(send).toBeEnabled();
  click(send);
  const confirmation = await sendConfirmation(2);
  click(await findMailButton("Send", confirmation));
  await findBatchStatus(panel, first, "Sent");
  await findBatchStatus(panel, second, "Sent");
});

test("The all-selected CTA confirms a fixed count, skips sent mail, and sends up to 2 drafts with rolling concurrency", async () => {
  const ids = [
    batchMailId(1),
    batchMailId(2),
    batchMailId(3),
    batchMailId(4),
    batchMailId(5),
    batchMailId(6),
  ] as const;
  const sentId = batchMailId(7);
  const mailbox = installBatchMailApi(context, [
    [ids[0], batchOutlookDraft(1)],
    [ids[1], batchGmailDraft(2)],
    [ids[2], batchGmailDraft(3)],
    [ids[3], batchOutlookDraft(4)],
    [ids[4], batchGmailDraft(5)],
    [ids[5], batchGmailDraft(6)],
    [
      sentId,
      batchGmailDraft(7, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
    ],
  ]);
  const batchStarted = context.mocks.deferred<void>();
  const releaseBatch = context.mocks.deferred<void>();
  const recordedBatchRequests: string[][] = [];
  context.mocks.api(mailContract.sendDrafts, async ({ body, respond }) => {
    recordedBatchRequests.push([...body.mailDraftIds]);
    mailbox.sends.push(...body.mailDraftIds);
    batchStarted.resolve();
    await releaseBatch.promise;
    const results = body.mailDraftIds.map((id, index) => {
      const draft = mailbox.drafts.get(id);
      if (!draft) {
        throw new Error("Expected a selected draft");
      }
      if (index === 0) {
        const sent: MailDraft = {
          ...draft,
          status: "sent",
          sentAt: MAIL_BATCH_TIMESTAMP,
        };
        mailbox.drafts.set(id, sent);
        return { mailDraftId: id, outcome: "sent" as const, mailDraft: sent };
      }
      const queued: MailDraft = {
        ...draft,
        status: "queued",
      };
      mailbox.drafts.set(id, queued);
      return { mailDraftId: id, outcome: "queued" as const };
    });
    return respond(200, { results });
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [...ids, sentId], "Server batch review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const panel = await openBatch();
  await within(panel).findByRole("checkbox", { name: "Select Proposal 6" });
  expectSelectionBlocked(batchRow(panel, sentId), "Proposal 7");

  click(await findBatchSendButton(panel, "Send 6 emails"));

  const dialog = await sendConfirmation(6);
  expect(mailbox.sends).toStrictEqual([]);
  try {
    click(await findMailButton("Send", dialog));
    await batchStarted.promise;
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    const footer = panel.querySelector("footer")!;
    expect(within(footer).getByRole("progressbar")).toHaveAttribute(
      "aria-valuetext",
      "Sending 0 of 6…",
    );
    expect(mailButton("Send 6 emails", footer)).toBeDisabled();
    expect(
      within(batchRow(panel, ids[3])).getByRole("checkbox", {
        name: "Select Proposal 4",
      }),
    ).toHaveAttribute("aria-disabled", "true");
    expect(recordedBatchRequests).toStrictEqual([[...ids]]);

    // A provider event during an in-flight batch POST must not start a duplicate write.
    context.mocks.ably.triggerOnChannel(
      `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
      `mailDraftChanged:${ids[0]}`,
    );
    expect(recordedBatchRequests).toHaveLength(1);

    releaseBatch.resolve();
    await findBatchStatus(panel, ids[0], "Sent");
    for (const id of ids.slice(1)) {
      await findBatchStatus(panel, id, "Queued");
    }
    const resultFooter = panel.querySelector("footer");
    expect(within(resultFooter!).getByRole("status")).toHaveTextContent(
      "1 sent · 5 queued",
    );

    // Ably mailDraftChanged refreshes queued drafts from the API and updates them to Sent when delivered.
    const reviewsBeforeAbly = mailbox.reviews.length;
    const readsBeforeAbly = mailbox.reads.length;
    context.mocks.ably.triggerOnChannel(
      `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
      `mailDraftChanged:${ids[1]}`,
    );
    await waitFor(() => {
      expect(mailbox.reads.slice(readsBeforeAbly)).toStrictEqual([ids[1]]);
    });
    await findBatchStatus(panel, ids[1], "Queued");
    expect(mailbox.reviews).toHaveLength(reviewsBeforeAbly);

    for (const id of ids.slice(1)) {
      const current = mailbox.drafts.get(id)!;
      mailbox.drafts.set(id, {
        ...current,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      });
      context.mocks.ably.triggerOnChannel(
        `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
        `mailDraftChanged:${id}`,
      );
    }
    for (const id of ids) {
      await findBatchStatus(panel, id, "Sent");
    }
    expect(recordedBatchRequests).toHaveLength(1);
    expectSelectionBlocked(batchRow(panel, ids[0]), "Proposal 1");
    expectSelectionBlocked(batchRow(panel, ids[5]), "Proposal 6");
    click(await findMailButton("Drafts", panel));
    await within(panel).findByText("No drafts left");
    expect(mailButton("Expand all", panel)).toBeNull();
  } finally {
    if (!releaseBatch.settled()) {
      releaseBatch.resolve();
    }
  }
});

test("A rate_limited batch outcome keeps remaining drafts checked for retry without reloading", async () => {
  const ids = [
    batchMailId(1),
    batchMailId(2),
    batchMailId(3),
    batchMailId(4),
    batchMailId(5),
  ] as const;
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  let rateLimitFirstBatch = true;
  context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
    mailbox.sends.push(...body.mailDraftIds);
    if (rateLimitFirstBatch) {
      rateLimitFirstBatch = false;
      const results = body.mailDraftIds.map((id, index) => {
        if (index < 2) {
          const sent: MailDraft = {
            ...mailbox.drafts.get(id)!,
            status: "sent",
            sentAt: MAIL_BATCH_TIMESTAMP,
          };
          mailbox.drafts.set(id, sent);
          return { mailDraftId: id, outcome: "sent" as const, mailDraft: sent };
        }
        if (index === 2) {
          return {
            mailDraftId: id,
            outcome: "rate_limited" as const,
            message: "Gmail is temporarily rate-limiting email requests.",
          };
        }
        return { mailDraftId: id, outcome: "not_started" as const };
      });
      return respond(200, { results });
    }
    const results = body.mailDraftIds.map((id) => {
      const sent: MailDraft = {
        ...mailbox.drafts.get(id)!,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      mailbox.drafts.set(id, sent);
      return { mailDraftId: id, outcome: "sent" as const, mailDraft: sent };
    });
    return respond(200, { results });
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, ids, "Rate limited review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const panel = await openBatch();
  await within(panel).findByRole("checkbox", { name: "Select Proposal 5" });
  const readsBeforeSend = mailbox.reviews.length;

  click(await findBatchSendButton(panel, "Send 5 emails"));
  const dialog = await sendConfirmation(5);
  click(await findMailButton("Send", dialog));

  const footer = panel.querySelector("footer")!;
  await waitFor(() => {
    expect(within(footer).getByRole("status")).toHaveTextContent(
      "2 completed · 3 not sent",
    );
  });
  expect(mailbox.reviews).toHaveLength(readsBeforeSend);

  for (const [id, index] of [
    [ids[2], 3],
    [ids[3], 4],
    [ids[4], 5],
  ] as const) {
    expect(within(batchRow(panel, id)).queryByRole("status")).toBeNull();
    expect(
      within(batchRow(panel, id)).getByRole("checkbox", {
        name: `Select Proposal ${String(index)}`,
      }),
    ).toBeChecked();
  }

  // Explicit re-confirmation sends the remaining 3 drafts cleanly.
  click(await findBatchSendButton(panel, "Send 3 emails"));
  const retryDialog = await sendConfirmation(3);
  click(await findMailButton("Send", retryDialog));
  for (const id of [ids[2], ids[3], ids[4]]) {
    await findBatchStatus(panel, id, "Sent");
  }
  expect(mailbox.sends).toStrictEqual([
    ids[0],
    ids[1],
    ids[2],
    ids[3],
    ids[4],
    ids[2],
    ids[3],
    ids[4],
  ]);
});

test("A failed draft and an uncertain sending draft stay isolated while sibling sends complete without auto-retry", async () => {
  const ids = [
    batchMailId(1),
    batchMailId(2),
    batchMailId(3),
    batchMailId(4),
  ] as const;
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
    const results = body.mailDraftIds.map((id) => {
      mailbox.sends.push(id);
      if (id === ids[1]) {
        return {
          mailDraftId: id,
          outcome: "failed" as const,
          message: "Invalid recipient",
        };
      }
      if (id === ids[2]) {
        const sending: MailDraft = {
          ...mailbox.drafts.get(id)!,
          status: "sending",
        };
        mailbox.drafts.set(id, sending);
        return {
          mailDraftId: id,
          outcome: "sending" as const,
          mailDraft: sending,
        };
      }
      const draft = mailbox.drafts.get(id)!;
      const sent: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      mailbox.drafts.set(id, sent);
      return { mailDraftId: id, outcome: "sent" as const, mailDraft: sent };
    });
    return respond(200, { results });
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, ids, "Mixed outcome review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const panel = await openBatch();
  await within(panel).findByRole("checkbox", { name: "Select Proposal 4" });
  click(await findBatchSendButton(panel, "Send 4 emails"));
  const dialog = await sendConfirmation(4);
  click(await findMailButton("Send", dialog));

  await findBatchStatus(panel, ids[0], "Sent");
  await findBatchStatus(panel, ids[3], "Sent");
  await findBatchStatus(panel, ids[2], "Outcome unknown");
  await findBatchStatus(panel, ids[1], "Failed");
  expect(
    within(batchRow(panel, ids[1])).getByRole("checkbox", {
      name: "Select Proposal 2",
    }),
  ).toBeChecked();
  expectSelectionBlocked(batchRow(panel, ids[2]), "Proposal 3");
  expect(mailbox.sends).toHaveLength(4);
  expect(new Set(mailbox.sends).size).toBe(4);
});

test("A partial send keeps an uncertain sending outcome unknown across close, reopen, and a read that still reports draft", async () => {
  const first = batchMailId(1);
  const uncertain = batchMailId(2);
  const remaining = batchMailId(3);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [uncertain, batchOutlookDraft(2)],
    [remaining, batchGmailDraft(3)],
  ]);
  context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
    const results = body.mailDraftIds.map((id) => {
      mailbox.sends.push(id);
      const draft = mailbox.drafts.get(id);
      if (!draft) {
        throw new Error("Expected a batch member");
      }
      if (id === uncertain) {
        return {
          mailDraftId: id,
          outcome: "sending" as const,
          mailDraft: { ...draft, status: "sending" as const },
        };
      }
      const sent: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      mailbox.drafts.set(id, sent);
      return { mailDraftId: id, outcome: "sent" as const, mailDraft: sent };
    });
    return respond(200, { results });
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [first, uncertain, remaining], "Partial review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  let panel = await openBatch();
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  selectMail(panel, 3);
  click(await findBatchSendButton(panel, "Send 2 emails"));
  const dialog = await sendConfirmation(2);
  click(await findMailButton("Send", dialog));

  await findBatchStatus(panel, uncertain, "Outcome unknown");
  expect(within(batchRow(panel, first)).getByRole("status")).toHaveTextContent(
    "Sent",
  );
  expect(mailbox.sends).toStrictEqual([first, uncertain]);
  await closeBatch(panel);

  panel = await openBatch();
  await findBatchStatus(panel, uncertain, "Outcome unknown");
  let row = batchRow(panel, uncertain);
  expectSelectionBlocked(row, "Proposal 2");
  click(await findMailButton("Expand partner@example.com · Proposal 2", row));
  await within(row).findByText("Message contents 2");
  expectMailActionBlocked("Send", row);
  expect(
    within(row).getByText(
      "Check the provider before trying again. This email will not be sent again automatically.",
    ),
  ).toBeInTheDocument();

  mailbox.drafts.set(
    uncertain,
    batchOutlookDraft(2, { body: "Readback still reports an Outlook draft" }),
  );
  click(await findMailButton("Refresh status", row));

  await within(panel).findByText("Readback still reports an Outlook draft");
  row = batchRow(panel, uncertain);
  expect(within(row).getByRole("status")).toHaveTextContent("Outcome unknown");
  expectSelectionBlocked(row, "Proposal 2");
  expectMailActionBlocked("Send", row);
  expect(mailbox.sends).toStrictEqual([first, uncertain]);

  expect(
    within(batchRow(panel, remaining)).getByRole("checkbox", {
      name: "Select Proposal 3",
    }),
  ).not.toBeChecked();
  click(
    within(panel).getByRole("checkbox", { name: "Select all ready emails" }),
  );
  await waitFor(() => {
    expect(
      within(batchRow(panel, remaining)).getByRole("checkbox", {
        name: "Select Proposal 3",
      }),
    ).toBeChecked();
  });
  expectSelectionBlocked(batchRow(panel, first), "Proposal 1");
  expectSelectionBlocked(row, "Proposal 2");
  click(await findBatchSendButton(panel, "Send 1 email"));
  const remainingDialog = await sendConfirmation(1);
  click(await findMailButton("Send", remainingDialog));

  await findBatchStatus(panel, remaining, "Sent");
  expect(mailbox.sends).toStrictEqual([first, uncertain, remaining]);

  mailbox.drafts.set(
    uncertain,
    batchOutlookDraft(2, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
  );
  click(await findMailButton("Refresh status", batchRow(panel, uncertain)));

  await findBatchStatus(panel, uncertain, "Sent");
  expect(
    within(batchRow(panel, uncertain)).queryByText("Outcome unknown"),
  ).toBeNull();
  expect(mailbox.sends).toStrictEqual([first, uncertain, remaining]);
});

test("A credential notice updates the single email card after a send in the independent batch panel", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [
    [id, batchGmailDraft(1)],
    [batchMailId(2), batchOutlookDraft(2)],
  ]);
  installCapabilityChat({
    events: completedConversation(
      `${singleMailUrl(id)}\n\n${batchMailUrl(context, [id, batchMailId(2)], "Shared review")}`,
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  await findMailButton("Open draft email: Proposal 1");
  const panel = await openBatch();
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  selectMail(panel, 2);
  click(await findBatchSendButton(panel, "Send 1 email"));
  const confirmation = await sendConfirmation(1);
  click(await findMailButton("Send", confirmation));

  await findBatchStatus(panel, id, "Sent");
  await closeBatch(panel);
  notifyDraftChanged(id);
  click(await findMailButton("Open sent email: Proposal 1"));

  const single = await screen.findByTestId("mail-draft-sidebar");
  await expect(
    within(single).findByText("Message contents 1"),
  ).resolves.toBeInTheDocument();
  expect(within(single).getByText("Sent")).toBeInTheDocument();
  expectMailActionBlocked("Send", single);
  expect(mailbox.sends).toStrictEqual([id]);
  click(await findMailButton("Close email details", single));
  await waitFor(() => {
    expect(single).not.toBeInTheDocument();
  });

  const reopened = await openBatch();
  await findBatchStatus(reopened, id, "Sent");
  expectSelectionBlocked(batchRow(reopened, id), "Proposal 1");
  expect(mailbox.sends).toStrictEqual([id]);
});

test.each(["directly", "after viewing mail in another chat"])(
  "An unknown batch member blocks resending when opened %s",
  async (route) => {
    const id = batchMailId(1);
    const mailbox = installBatchMailApi(context, [
      [id, batchGmailDraft(1)],
      [batchMailId(2), batchGmailDraft(2)],
    ]);
    context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
      mailbox.sends.push(...body.mailDraftIds);
      return respond(200, {
        results: body.mailDraftIds.map((mailDraftId) => {
          return {
            mailDraftId,
            outcome: "sending" as const,
            mailDraft: {
              ...mailbox.drafts.get(mailDraftId)!,
              status: "sending" as const,
            },
          };
        }),
      });
    });
    installCapabilityChat({
      events: completedConversation(
        `${singleMailUrl(id)}\n\n${batchMailUrl(context, [id], "Shared uncertainty")}`,
      ),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      ...batchMailPageFixture(),
    });
    await readyChat();
    const panel = await openBatch();
    await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
    click(await findBatchSendButton(panel, "Send 1 email"));
    const confirmation = await sendConfirmation(1);
    click(await findMailButton("Send", confirmation));

    await findBatchStatus(panel, id, "Outcome unknown");
    await closeBatch(panel);
    if (route === "after viewing mail in another chat") {
      const otherMail = new URLSearchParams({
        pnl_type: "mail",
        pnl_threadId: "9678a871-245e-426e-93f8-8c0d21043926",
        pnl_mailId: batchMailId(2),
      });
      window.history.pushState(null, "", RUN_PATH + "?" + otherMail.toString());
      window.dispatchEvent(new PopStateEvent("popstate"));
      const other = await screen.findByTestId("mail-draft-sidebar");
      await within(other).findByText("Message contents 2");
      click(await findMailButton("Close email details", other));
    }
    await waitFor(() => {
      expect(
        screen.queryByTestId("mail-draft-sidebar"),
      ).not.toBeInTheDocument();
    });
    click(await findMailButton("Open draft email: Proposal 1"));

    const single = await screen.findByTestId("mail-draft-sidebar");
    await within(single).findByText("Message contents 1");
    expectMailActionBlocked("Send", single);
    mailbox.drafts.set(
      id,
      batchGmailDraft(1, { body: "Single-view readback still says draft" }),
    );
    click(await findMailButton("Refresh status", single));

    await within(single).findByText("Single-view readback still says draft");
    expectMailActionBlocked("Send", single);
    expect(mailbox.sends).toStrictEqual([id]);
    click(await findMailButton("Close email details", single));
    await waitFor(() => {
      expect(single).not.toBeInTheDocument();
    });
    const reopened = await openBatch();

    await findBatchStatus(reopened, id, "Outcome unknown");
    expectSelectionBlocked(batchRow(reopened, id), "Proposal 1");
    await expect(findBatchSendButton(reopened, "Send")).resolves.toBeDisabled();
    expect(mailbox.sends).toStrictEqual([id]);
  },
);

test("Inline, table, list, and quoted batch links keep their Markdown context and open the same subset panel", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  const contexts = [
    ["inline batch", "Inline review"],
    ["table batch", "Table review"],
    ["list batch", "List review"],
    ["quoted batch", "Quoted review"],
  ] as const;
  installCapabilityChat({
    events: completedConversation(
      [
        batchMailUrl(context, ids, "Standalone review"),
        `Please inspect [inline batch](${batchMailUrl(context, ids, "Inline review")}) before approval.`,
        `| Review | Owner |\n| --- | --- |\n| [table batch](${batchMailUrl(context, ids, "Table review")}) | Finance |`,
        `- Follow up with [list batch](${batchMailPath(context, ids, "List review")})`,
        `> Consider [quoted batch](${batchMailUrl(context, ids, "Quoted review")}).`,
        `\`${batchMailUrl(context, ids, "Code review")}\``,
      ].join("\n\n"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const transcript = await readyChat();
  await screen.findByTestId("mail-draft-batch-card-shell");
  expect(screen.getAllByTestId("mail-draft-batch-card-shell")).toHaveLength(1);
  expect(within(transcript).getByText("Finance").closest("td")).not.toBeNull();
  expect(
    within(transcript)
      .getByText(batchMailUrl(context, ids, "Code review"))
      .closest("code"),
  ).not.toBeNull();

  for (const [label, title] of contexts) {
    const link = queryAllByRoleFast("link", transcript).find((candidate) => {
      return candidate.textContent?.trim() === label;
    });
    expect(link).toBeDefined();
    click(link!);

    const panel = await screen.findByTestId("mail-draft-batch-panel");
    expect(panel).toHaveAttribute("aria-label", title);
    await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
    expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(
      2,
    );
    expect(location.pathname).toBe(RUN_PATH);
    expect(mailbox.sends).toStrictEqual([]);
    await closeBatch(panel);
  }
});

test("A punctuated bare batch URL preserves following prose while a standalone custom-labelled link still becomes a card", async () => {
  const id = batchMailId(1);
  const url = batchMailUrl(context, [id], "Batch email");
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  installCapabilityChat({
    events: completedConversation(
      `${url}. Please review before sending.\n\n[Review outgoing emails](${batchMailUrl(context, [id], "Labelled review")})\n\nKeep this follow-up paragraph.`,
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const transcript = await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  expect(screen.getAllByTestId("mail-draft-batch-card-shell")).toHaveLength(1);
  expect(within(card).getByText("Labelled review")).toBeInTheDocument();
  expect(
    within(transcript).getByText(/Please review before sending\./u),
  ).toBeInTheDocument();
  expect(
    within(transcript).getByText("Keep this follow-up paragraph."),
  ).toBeInTheDocument();
  const link = queryAllByRoleFast("link", transcript).find((candidate) => {
    return candidate.textContent?.trim() === url;
  });
  // A batch ID cannot end in punctuation, so the sentence keeps its period.
  expect(link).toHaveAttribute("href", url);
  click(link!);

  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(1);
  click(await findMailButton("Expand all", panel));
  await within(panel).findByText("Message contents 1");
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
  expect(location.pathname).toBe(RUN_PATH);
  await closeBatch(panel);

  const labelledPanel = await openBatch(card);
  expect(labelledPanel).toHaveAttribute("aria-label", "Labelled review");
  await within(labelledPanel).findByRole("checkbox", {
    name: "Select Proposal 1",
  });
  expect(
    within(transcript).getByText(/Please review before sending\./u),
  ).toBeInTheDocument();
  expect(mailbox.sends).toStrictEqual([]);
});

test.each([
  { status: 200, restorePanel: false, result: "Slow review" },
  { status: 503, restorePanel: false, result: "Batch unavailable" },
  { status: 503, restorePanel: true, result: "Batch unavailable" },
] as const)(
  "The transcript stays readable during a batch read ($status, restore panel $restorePanel)",
  async ({ status, restorePanel, result }) => {
    const id = batchMailId(1);
    const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
    const batchId = "b0000000-0000-4000-a000-000000000001";
    const url = batchMailRefUrl(batchId);
    const requested = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    context.mocks.api(mailContract.getBatch, async ({ respond }) => {
      if (!requested.settled()) {
        requested.resolve();
      }
      await release.promise;
      return status === 200
        ? respond(200, {
            title: "Slow review",
            drafts: [{ mailDraftId: id, provider: "gmail", status: "draft" }],
          })
        : respond(503, {
            error: {
              code: "INTERNAL_SERVER_ERROR",
              message: "Batch unavailable",
            },
          });
    });
    installCapabilityChat({
      events: completedConversation(
        `[Review outgoing emails](${url})\n\nRead this while the batch loads.`,
      ),
    });
    const params = new URLSearchParams({
      pnl_type: "mail-batch",
      pnl_threadId: RUN_THREAD_ID,
      pnl_batchId: batchId,
    });
    const path = restorePanel ? `${RUN_PATH}?${params.toString()}` : RUN_PATH;
    try {
      await setupPage({
        context,
        path,
        host: "app.okou.ai",
        ...batchMailPageFixture(),
      });
      await requested.promise;
      await screen.findByText("Read this while the batch loads.");
      const loading = await findMailButton("Review batch emails");
      expect(loading).toHaveAttribute("aria-busy", "true");
      expect(loading).toBeDisabled();
      expect(
        screen.queryByText("Review outgoing emails"),
      ).not.toBeInTheDocument();
    } finally {
      release.resolve();
    }

    await expect(screen.findByText(result)).resolves.toBeInTheDocument();
    expect(
      screen.queryByText("Review outgoing emails")?.getAttribute("href"),
    ).toBe(status === 200 ? undefined : url);
    expect(mailbox.reads).toStrictEqual([]);
    expect(mailbox.reviews).toStrictEqual([]);
  },
);

test.each([
  { status: 200, openAnother: false },
  { status: 404, openAnother: false },
  { status: 200, openAnother: true },
] as const)(
  "Switching back keeps the previous card while its review is revalidated ($status, open another batch $openAnother)",
  async ({ status, openAnother }) => {
    const id = batchMailId(1);
    const batchId = "b0000000-0000-4000-a000-000000000001";
    const url = batchMailRefUrl(batchId);
    const otherBatchId = "b0000000-0000-4000-a000-000000000002";
    const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
    installBatchRefApi(context, [
      [batchId, { mailDraftIds: [id], title: "Partner outreach" }],
      [otherBatchId, { mailDraftIds: [id], title: "Another review" }],
    ]);
    const refresh = context.mocks.deferred<void>();
    let revisiting = false;
    context.mocks.api(mailContract.getBatch, async ({ params, respond }) => {
      if (params.batchId === otherBatchId) {
        return respond(200, {
          title: "Another review",
          drafts: [{ mailDraftId: id, provider: "gmail", status: "draft" }],
        });
      }
      if (revisiting) {
        await refresh.promise;
        if (status === 404) {
          return respond(404, {
            error: { code: "NOT_FOUND", message: "Batch not found" },
          });
        }
      }
      return respond(200, {
        title: "Partner outreach",
        drafts: [
          {
            mailDraftId: id,
            provider: "gmail",
            status: revisiting ? "sent" : "draft",
          },
        ],
      });
    });
    mockSplitAttachmentChats(
      context,
      {
        threadId: RUN_THREAD_ID,
        title: "Email conversation",
        events: completedConversation(
          openAnother ? `${url}\n\n${batchMailRefUrl(otherBatchId)}` : url,
        ),
      },
      {
        threadId: SECOND_ATTACHMENT_THREAD_ID,
        title: "Other conversation",
        events: [],
      },
    );
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      ...batchMailPageFixture(),
    });
    await screen.findByText("Partner outreach");
    click(await findLink("Other conversation"));
    await waitFor(() => {
      return expect(location.pathname).toBe(
        `/chats/${SECOND_ATTACHMENT_THREAD_ID}`,
      );
    });
    revisiting = true;
    try {
      click(await findLink("Email conversation"));
      const card = await findMailButton("Review batch emails");
      const frame = card.parentElement;
      expect(card).toHaveAttribute("aria-busy", "true");
      expect(card).toBeEnabled();
      expect(within(card).getByText("Partner outreach")).toBeInTheDocument();
      expect(within(card).getByText("1 email")).toBeInTheDocument();
      expect(within(card).getByText("Draft")).toBeInTheDocument();
      expect(screen.queryByText(url)).not.toBeInTheDocument();
      click(card);
      expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();
      expect(mailbox.reads).toStrictEqual([]);
      expect(mailbox.reviews).toStrictEqual([]);
      if (openAnother) {
        click(await screen.findByText("Another review"));
        await screen.findByTestId("mail-draft-batch-panel");
      }
      expect(
        screen
          .queryByTestId("mail-draft-batch-panel")
          ?.getAttribute("aria-label"),
      ).toBe(openAnother ? "Another review" : undefined);
      refresh.resolve();
      const result =
        status === 200
          ? within(card).findByText("Sent")
          : screen.findByText(url);
      expect(frame).toContainElement(await result);
      expect(frame).toBeInTheDocument();
      const expectedPanel =
        status === 404
          ? undefined
          : openAnother
            ? "Another review"
            : "Partner outreach";
      await waitFor(() => {
        expect(
          screen
            .queryByTestId("mail-draft-batch-panel")
            ?.getAttribute("aria-label"),
        ).toBe(expectedPanel);
      });
      expect(screen.queryByText(url)?.getAttribute("href")).toBe(
        status === 404 ? url : undefined,
      );
    } finally {
      if (!refresh.settled()) {
        refresh.resolve();
      }
    }
  },
);

test("A short batch link reads its stored batch once and becomes the same review card while an unavailable one stays a link", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchOutlookDraft(2)],
  ]);
  const batchId = "b0000000-0000-4000-a000-000000000001";
  const missingId = "b0000000-0000-4000-a000-000000000002";
  const stored = installBatchRefApi(
    context,
    [[batchId, { mailDraftIds: [second, first], title: "Stored review" }]],
    mailbox.drafts,
  );
  const url = batchMailRefUrl(batchId);
  const missingUrl = batchMailRefUrl(missingId);
  installCapabilityChat({
    events: completedConversation(
      `${url}\n\n[Missing batch](${missingUrl})\n\nBoth links are ready.`,
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const transcript = await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  expect(within(card).getByText("Stored review")).toBeInTheDocument();
  await within(card).findByText("2 emails");
  await within(card).findByText("Draft");
  expect(screen.getAllByTestId("mail-draft-batch-card-shell")).toHaveLength(1);
  // Re-rendering the transcript reuses each read instead of repeating it.
  expect(stored.reads).toHaveLength(2);
  expect(new Set(stored.reads)).toStrictEqual(new Set([batchId, missingId]));
  expect(mailbox.reads).toStrictEqual([]);
  expect(mailbox.reviews).toStrictEqual([]);
  const missing = queryAllByRoleFast("link", transcript).find((candidate) => {
    return candidate.textContent?.trim() === "Missing batch";
  });
  expect(missing).toHaveAttribute("href", missingUrl);

  const panel = await openBatch(card);
  expect(panel).toHaveAttribute("aria-label", "Stored review");
  await findBatchSendButton(panel, "Send 2 emails");
  expect(
    within(panel)
      .getAllByTestId("mail-draft-batch-row")
      .map((row) => {
        return row.dataset.mailDraftId;
      }),
  ).toStrictEqual([second, first]);
  await closeBatch(panel);
  // Opening the review refreshes the card's statuses with one batch read.
  expect(stored.reads).toHaveLength(3);
  expect(stored.reads[2]).toBe(batchId);
  expect(mailbox.sends).toStrictEqual([]);
});

test("Untrusted or malformed batch links remain ordinary links without partially rendering a batch", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  const mailbox = installBatchMailApi(context, [[ids[0]!, batchGmailDraft(1)]]);
  const path = batchMailPath(context, ids, "External");
  const url = `https://app.okou.ai${path}`;
  const badLinks = [
    ["Untrusted batch", `https://mail.example.org${path}`],
    ["Lookalike host", `https://app.okou.ai.example.org${path}`],
    ["Credential URL", `https://viewer@app.okou.ai${path}`],
    [
      "Malformed batch",
      "https://app.okou.ai/mail/drafts/batch?batch=not-a-uuid",
    ],
    ["Repeated batch", `${url}&batch=${ids[1]}`],
    ["Extra query", `${url}&title=External`],
    ["Fragment", `${url}#mailBatchIds=1,${ids[0]}`],
    [
      "Member list link",
      `https://app.okou.ai/mail/drafts/batch?ids=${ids.join(",")}&title=Legacy`,
    ],
  ] as const;
  installCapabilityChat({
    events: completedConversation(
      badLinks
        .map(([label, url]) => {
          return `[${label}](${url})`;
        })
        .join("\n\n") + "\n\nAll links are ready for review.",
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const transcript = await readyChat();
  await within(transcript).findByText("All links are ready for review.");
  expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
  expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();
  for (const [label, href] of badLinks) {
    const link = queryAllByRoleFast("link", transcript).find((candidate) => {
      return candidate.textContent?.trim() === label;
    });
    expect(link).toHaveAttribute("href", href);
  }
  expect(mailbox.reads).toStrictEqual([]);
  expect(mailbox.reviews).toStrictEqual([]);
  expect(mailbox.batchReads).toStrictEqual([]);
});

async function openRestoredChat(view: "batch" | "detail") {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const url = batchMailUrl(context, [first, second], "Restored review");
  const batchId = new URL(url).searchParams.get("batch")!;
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  installCapabilityChat({
    events: completedConversation(`${url}\n\n${singleMailUrl(second)}`),
  });
  const params = new URLSearchParams({
    pnl_type: view === "batch" ? "mail-batch" : "mail",
    pnl_threadId: RUN_THREAD_ID,
    pnl_batchId: batchId,
    ...(view === "detail" ? { pnl_mailId: second, pnl_mailFrom: "batch" } : {}),
  });
  await setupPage({
    context,
    path: `${RUN_PATH}?${params.toString()}`,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  return { first, second, batchId, mailbox };
}

async function expectRestoredBatch({
  first,
  second,
  batchId,
  mailbox,
}: Awaited<ReturnType<typeof openRestoredChat>>): Promise<void> {
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  expect(panel).toHaveAttribute("aria-label", "Restored review");
  await findBatchSendButton(panel, "Send 2 emails");
  expect(
    within(panel)
      .getAllByTestId("mail-draft-batch-row")
      .map((row) => {
        return row.dataset.mailDraftId;
      }),
  ).toStrictEqual([first, second]);
  expect(new URLSearchParams(location.search).get("pnl_batchId")).toBe(batchId);
  expect(mailbox.batchReads).toContain(batchId);
  expect(mailbox.sends).toStrictEqual([]);
}

test("A reloaded chat restores its batch review from the batch ID in the URL", async () => {
  await expectRestoredBatch(await openRestoredChat("batch"));
  expect(screen.queryByTestId("mail-draft-sidebar")).toBeNull();
});

test("A chat card opens a standalone email and browser Back restores the batch", async () => {
  const restored = await openRestoredChat("batch");
  await expectRestoredBatch(restored);

  click(await findMailButton("Open draft email: Proposal 2"));
  const detail = await screen.findByTestId("mail-draft-sidebar");
  await within(detail).findByText("Message contents 2");
  expect(
    Object.fromEntries(new URLSearchParams(location.search)),
  ).toStrictEqual({
    pnl_type: "mail",
    pnl_threadId: RUN_THREAD_ID,
    pnl_mailId: restored.second,
  });

  window.history.back();
  await expectRestoredBatch(restored);
});

test("A reloaded chat restores a draft opened from its batch and returns to that batch", async () => {
  const restored = await openRestoredChat("detail");
  const detail = await screen.findByTestId("mail-draft-sidebar");
  await within(detail).findByText("Message contents 2");
  const back = await waitFor(() => {
    const link = queryAllByRoleFast("link").find((candidate) => {
      return candidate.textContent?.trim() === "Back to emails";
    });
    expect(link).toBeDefined();
    return link!;
  });
  click(back);
  await expectRestoredBatch(restored);
});

async function streamingBatchChat() {
  const runId = "d0000000-0000-4000-a000-000000000861";
  const eventId = "d0000000-0000-4000-a000-000000000862";
  const channel = sessionOutputChannelName(
    MAIL_BATCH_OWNER_ID,
    MAIL_BATCH_STAFF_ORG_ID,
    runId,
  );
  const events = [
    promptEvent({
      id: "prepare-batch",
      runId,
      seqId: 1,
      text: "Prepare the batch review",
    }),
  ];
  createChatRunFixtures(context).installRunChat({
    activeRunIds: [runId],
    chatEvents: events,
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await screen.findByText("Prepare the batch review");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, runId),
    ).toBeTruthy();
  });
  let index = 0;
  return {
    chunk(delta: string) {
      context.mocks.ably.triggerOnChannel(channel, runId, {
        threadId: RUN_THREAD_ID,
        runId,
        eventId,
        runEventId: "mail-batch-output",
        createdAt: MAIL_BATCH_TIMESTAMP,
        chunkIndex: index++,
        delta,
      });
    },
    finish(text: string) {
      events.push(
        assistantEvent({
          id: eventId,
          runId,
          seqId: 2,
          text,
          createdAt: MAIL_BATCH_TIMESTAMP,
        }),
      );
      events.push(
        completedEvent({ id: "mail-batch-completed", runId, seqId: 3 }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
  };
}

test("A streaming bare batch URL waits for its complete batch ID before becoming one card", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  const wire = await streamingBatchChat();
  const url = batchMailUrl(context, [first, second], "Launch review");
  const prefix = url.slice(0, -12);
  wire.chunk(prefix);

  await screen.findByText(prefix);
  expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
  wire.chunk(url.slice(-12));

  await waitFor(() => {
    const link = queryAllByRoleFast("link").find((candidate) => {
      return candidate.getAttribute("href") === url;
    });
    expect(link).toBeDefined();
  });
  // A bare URL may still grow until the stream shows where it ends.
  expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
  wire.chunk("\n\nReview these two emails.");

  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  expect(within(card).getByText("Launch review")).toBeInTheDocument();
  const panel = await openBatch(card);
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(2);
  expect(mailbox.sends).toStrictEqual([]);
  await closeBatch(panel);
  wire.finish(`${url}\n\nReview these two emails.`);

  await screen.findByText("Review these two emails.");
  expect(screen.getAllByTestId("mail-draft-batch-card-shell")).toHaveLength(1);
  expect(
    within(screen.getByTestId("mail-draft-batch-card-shell")).getByText(
      "Launch review",
    ),
  ).toBeInTheDocument();
});

test("A closed streaming Markdown batch link becomes reviewable before the run finishes", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  const wire = await streamingBatchChat();
  const url = batchMailUrl(context, ids, "Live review");
  wire.chunk(`[Review outgoing emails](${url}`);

  await screen.findByText(/Review outgoing emails/u);
  expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
  wire.chunk(")");

  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  expect(within(card).getByText("Live review")).toBeInTheDocument();
  const panel = await openBatch(card);
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(2);
});

test("an inline bare mail batch URL followed by CJK punctuation stays clickable without swallowing the note", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  const url = batchMailUrl(context, ids, "CJK inline batch");
  installCapabilityChat({
    events: completedConversation(`请查看 ${url}（共两封）`),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();

  const link = await waitFor(() => {
    const found = queryAllByRoleFast("link").find((candidate) => {
      return candidate.getAttribute("href") === url;
    });
    if (!found) {
      throw new Error("Expected inline batch mail link");
    }
    return found;
  });
  expect(link.textContent).not.toContain("（共两封）");
  expect(link.closest("p")?.textContent).toContain("（共两封）");
  click(link);
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  expect(panel).toHaveAttribute("aria-label", "CJK inline batch");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
});

function gmailApproval(id: string, message: string): GmailApproval {
  return {
    requestId: id,
    payload: {
      v: 1,
      source: "gmail",
      message,
      requestedSchema: {
        type: "object",
        properties: {
          approval_choice: {
            type: "string",
            title: "Send this email?",
            enum: ["ALLOW_ONCE", "ALLOW_AUDIENCE_ALWAYS", "DENY_ONCE"],
            enumNames: [
              "Allow once",
              "Always allow for this recipient",
              "Deny",
            ],
          },
        },
        required: ["approval_choice"],
      },
    },
  };
}

test("reviewed Gmail headers keep the batch on the reviewed endpoint when the browser switch is stale", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [
    [id, batchGmailDraft(1, { gmailReview: "ready" })],
  ]);
  const choices: string[] = [];
  context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
    if (body.answer) {
      choices.push(body.answer.choice);
      return respond(204);
    }
    return respond(202, gmailApproval(id, "Confirm this Gmail revision"));
  });
  installCapabilityChat({
    events: completedConversation(batchMailUrl(context, [id], "Review emails")),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: false },
  });
  await readyChat();
  const panel = await openBatch();
  click(await findBatchSendButton(panel, "Send 1 email"));
  click(await findMailButton("Send", await sendConfirmation(1)));
  const review = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await within(review).findByText("Confirm this Gmail revision");
  click(await findMailButton("Deny", review));
  await within(panel).findByText("0 completed · 0 failed");
  expect(choices).toStrictEqual(["DENY_ONCE"]);
  expect(mailbox.sends).toStrictEqual([]);
});

test("Gmail pauses the batch on each Google approval and resumes only that draft", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  const followUpId = crypto.randomUUID();
  const answered = new Set<string>();
  const choices: string[] = [];

  context.mocks.api(
    mailContract.sendReviewedDraft,
    ({ params, body, respond }) => {
      const id = params.mailDraftId;
      const draft = mailbox.drafts.get(id);
      if (!draft) {
        throw new Error("Missing draft");
      }
      if (!body.answer) {
        return respond(202, gmailApproval(id, "Review " + draft.subject));
      }
      if (answered.has(body.answer.requestId)) {
        return respond(409, {
          error: { code: "CONFLICT", message: "Approval already consumed" },
        });
      }
      answered.add(body.answer.requestId);
      choices.push(body.answer.choice);
      if (body.answer.choice === "DENY_ONCE") {
        return respond(204);
      }
      if (id === first && body.answer.requestId === first) {
        return respond(202, gmailApproval(followUpId, "Confirm recipient"));
      }
      if (id === first && body.answer.requestId !== followUpId) {
        throw new Error("Unexpected follow-up approval");
      }
      const sent: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      mailbox.drafts.set(id, sent);
      return respond(200, {
        mailDraftId: id,
        mailDraftUrl: "https://app.okou.ai/mail/drafts/" + id,
        mailDraft: sent,
      });
    },
  );
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [first, second], "Review emails"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: {
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    },
  });
  await readyChat();
  const panel = await openBatch();
  click(await findBatchSendButton(panel, "Send 2 emails"));
  click(await findMailButton("Send", await sendConfirmation(2)));
  const firstReview = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await expect(
    within(firstReview).findByText("Review Proposal 1"),
  ).resolves.toBeInTheDocument();
  const scope = within(firstReview).getByLabelText("Permission scope");
  click(scope);
  click(await screen.findByText("Always allow for this recipient"));
  expect(scope).toHaveTextContent("Always allow for this recipient");
  const allow = await findMailButton("Allow and continue", firstReview);
  click(allow);
  click(allow);
  const recipientReview = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await expect(
    within(recipientReview).findByText("Confirm recipient"),
  ).resolves.toBeInTheDocument();
  expect(
    within(panel).getByRole("progressbar", { hidden: true }),
  ).toHaveAttribute("aria-valuenow", "0");
  expect(
    within(recipientReview).getByLabelText("Permission scope"),
  ).toHaveTextContent("Just once");
  click(await findMailButton("Allow and continue", recipientReview));
  const secondReview = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await expect(
    within(secondReview).findByText("Review Proposal 2"),
  ).resolves.toBeInTheDocument();
  expect(
    within(panel).getByRole("progressbar", { hidden: true }),
  ).toHaveAttribute("aria-valuenow", "1");
  click(await findMailButton("Deny", secondReview));
  await expect(
    within(panel).findByText("1 completed · 0 failed · 1 skipped"),
  ).resolves.toBeInTheDocument();
  expect(choices).toStrictEqual([
    "ALLOW_AUDIENCE_ALWAYS",
    "ALLOW_ONCE",
    "DENY_ONCE",
  ]);
  await findBatchStatus(panel, first, "Sent");
  selectMail(panel, 2);
  await expect(
    findBatchSendButton(panel, "Send 1 email"),
  ).resolves.toBeEnabled();
});

test("Ably completes a Gmail review sent in another page and advances to the next draft", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  context.mocks.api(
    mailContract.sendReviewedDraft,
    ({ params, body, respond }) => {
      if (body.answer?.choice === "DENY_ONCE") {
        return respond(204);
      }
      return respond(
        202,
        gmailApproval(params.mailDraftId, "Review " + params.mailDraftId),
      );
    },
  );
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [first, second], "Review emails"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: {
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    },
  });
  await readyChat();
  const panel = await openBatch();
  click(await findBatchSendButton(panel, "Send 2 emails"));
  click(await findMailButton("Send", await sendConfirmation(2)));
  await screen.findByText("Review " + first);

  const channel = `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`;
  mailbox.drafts.set(
    first,
    batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
  );
  context.mocks.ably.triggerOnChannel(channel, mailDraftChangedEvent(first));
  await screen.findByText("Review " + second);
  expect(
    within(panel).getByRole("progressbar", { hidden: true }),
  ).toHaveAttribute("aria-valuenow", "1");
  const review = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  click(await findMailButton("Deny", review));
  await within(panel).findByText("1 completed · 0 failed · 1 skipped");
  await findBatchStatus(panel, first, "Sent");
  selectMail(panel, 2);
  await expect(
    findBatchSendButton(panel, "Send 1 email"),
  ).resolves.toBeEnabled();
});

const routes = ["sidebar", "standalone"] as const;
const first = batchMailId(1);
const second = batchMailId(2);
const third = batchMailId(3);

async function reviewBatch(
  route: (typeof routes)[number],
  {
    enabled = true,
    denial = "complete",
  }: { enabled?: boolean; denial?: "complete" | "interrupt" | "fail" } = {},
) {
  const ids = [first, second, third];
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, i) => {
      return [
        id,
        batchGmailDraft(i + 1, { to: [`person${String(i + 1)}@example.com`] }),
      ] as const;
    }),
  );
  const requests: string[] = [];
  const answers: [string, string][] = [];
  const sent: string[] = [];
  context.mocks.api(
    mailContract.sendReviewedDraft,
    ({ params, body, respond, never }) => {
      const id = params.mailDraftId;
      const draft = mailbox.drafts.get(id)!;
      if (!body.answer) {
        requests.push(id);
        return respond(
          202,
          gmailApproval(crypto.randomUUID(), "Review " + draft.subject),
        );
      }
      answers.push([id, body.answer.choice]);
      if (body.answer.choice === "DENY_ONCE") {
        if (denial === "fail") {
          return respond(403, {
            error: { code: "FORBIDDEN", message: "Mail access denied" },
          });
        }
        return denial === "interrupt" ? never() : respond(204);
      }
      sent.push(id);
      const updated: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      mailbox.drafts.set(id, updated);
      return respond(200, mailResponse(id, updated));
    },
  );
  const path = batchMailPath(context, ids, "Review proposals");
  if (route === "sidebar") {
    installCapabilityChat({
      events: completedConversation(`https://app.okou.ai${path}`),
    });
  }
  const page = {
    path: route === "sidebar" ? RUN_PATH : path,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: enabled },
  };
  // A reload disposes the document while keeping the tab and mock mailbox.
  let documentOwner = createTestRuntime(context);
  installPlatformLifecycle(documentOwner.signal);
  await setupPage({ ...page, context });
  const panel =
    route === "sidebar"
      ? await openBatch()
      : await screen.findByTestId("mail-draft-batch-panel");
  await findBatchSendButton(panel, "Send 3 emails");

  async function reload(
    overrides: Partial<Parameters<typeof setupPage>[0]> = {},
  ) {
    const path = location.pathname + location.search;
    cleanup();
    documentOwner.dispose();
    documentOwner = createTestRuntime(context);
    installPlatformLifecycle(documentOwner.signal);
    await setupPage({
      ...page,
      path,
      ...overrides,
      context: createTestRuntime(context),
    });
    return await screen.findByTestId("mail-draft-batch-panel");
  }
  return { panel, reload, mailbox, requests, answers, sent, ids };
}

async function confirmOne(panel: HTMLElement, n: number) {
  click(await findBatchSendButton(panel, "Send 1 email"));
  const dialog = await sendConfirmation(1);
  expect(
    within(dialog).getByText(`To: person${String(n)}@example.com`),
  ).toBeInTheDocument();
  click(await findMailButton("Send", dialog));
}

async function confirmSelection(panel: HTMLElement, numbers: number[]) {
  click(
    await findBatchSendButton(panel, `Send ${String(numbers.length)} emails`),
  );
  const dialog = await sendConfirmation(numbers.length);
  expect(
    within(dialog).getByText("Each draft will be sent separately."),
  ).toBeInTheDocument();
  expect(
    within(dialog)
      .getAllByRole("listitem")
      .map((item) => {
        return item.textContent;
      }),
  ).toStrictEqual(
    numbers.map((n) => {
      return `person${String(n)}@example.com · Proposal ${String(n)}`;
    }),
  );
  click(await findMailButton("Send", dialog));
}

async function answerReview(
  number: number,
  action: "Allow and continue" | "Deny",
) {
  const dialog = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await within(dialog).findByText(`Review Proposal ${String(number)}`);
  click(await findMailButton(action, dialog));
}

function selection(panel: HTMLElement, number: number) {
  return within(panel).getByRole("checkbox", {
    name: `Select Proposal ${String(number)}`,
  });
}

test.each(routes)(
  "%s preserves exclusions before confirmation and resumes only the remaining reviewed draft",
  async (route) => {
    const { panel, reload, requests, answers, mailbox, sent } =
      await reviewBatch(route);
    selectMail(panel, 2);
    await findBatchSendButton(panel, "Send 2 emails");
    const restored = await reload();
    await findBatchSendButton(restored, "Send 2 emails");
    expect(selection(restored, 2)).not.toBeChecked();
    expect(requests).toStrictEqual([]);
    await confirmSelection(restored, [1, 3]);
    await answerReview(1, "Allow and continue");
    await screen.findByText("Review Proposal 3");

    const interrupted = await reload();
    await findBatchSendButton(interrupted, "Send 1 email");
    await findBatchStatus(interrupted, first, "Sent");
    expect(selection(interrupted, 2)).not.toBeChecked();
    expect(selection(interrupted, 3)).toBeChecked();
    expect(screen.queryByRole("dialog")).toBeNull();
    expect(requests).toStrictEqual([first, third]);
    expect(answers).toStrictEqual([[first, "ALLOW_ONCE"]]);

    await confirmOne(interrupted, 3);
    await answerReview(3, "Allow and continue");
    await findBatchStatus(interrupted, third, "Sent");
    expect(requests).toStrictEqual([first, third, third]);
    expect(answers).toStrictEqual([
      [first, "ALLOW_ONCE"],
      [third, "ALLOW_ONCE"],
    ]);
    expect(sent).toStrictEqual([first, third]);
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test.each(routes)(
  "%s remembers an explicit empty selection before confirmation",
  async (route) => {
    const { panel, reload, requests, mailbox } = await reviewBatch(route);
    click(
      within(panel).getByRole("checkbox", { name: "Select all ready emails" }),
    );
    await within(panel).findByText("0 selected");
    const restored = await reload();
    await within(restored).findByText("0 selected");
    await expect(findBatchSendButton(restored, "Send")).resolves.toBeDisabled();
    for (const n of [1, 2, 3]) {
      expect(selection(restored, n)).not.toBeChecked();
    }
    expect(requests).toStrictEqual([]);
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test.each([
  { route: "sidebar", includeThird: false },
  { route: "standalone", includeThird: false },
  { route: "sidebar", includeThird: true },
  { route: "standalone", includeThird: true },
] as const)(
  "$route keeps a denied draft unchecked after reload (third selected: $includeThird)",
  async ({ route, includeThird }) => {
    const { panel, reload, requests, answers, mailbox, sent } =
      await reviewBatch(route);
    if (!includeThird) {
      selectMail(panel, 3);
    }
    await confirmSelection(panel, includeThird ? [1, 2, 3] : [1, 2]);
    await answerReview(1, "Allow and continue");
    await answerReview(2, "Deny");
    if (includeThird) {
      await answerReview(3, "Allow and continue");
    }
    await within(panel).findByText(
      includeThird
        ? "2 completed · 0 failed · 1 skipped"
        : "1 completed · 0 failed · 1 skipped",
    );
    await expect(findBatchSendButton(panel, "Send")).resolves.toBeDisabled();
    const restored = await reload();
    await within(restored).findByText("0 selected");
    expect(selection(restored, 2)).not.toBeChecked();
    await findBatchStatus(restored, first, "Sent");
    if (includeThird) {
      await findBatchStatus(restored, third, "Sent");
    }
    expect(
      within(restored).queryAllByRole("checkbox", {
        name: "Select Proposal 3",
        checked: false,
      }),
    ).toHaveLength(includeThird ? 0 : 1);
    expect(requests).toStrictEqual(
      includeThird ? [first, second, third] : [first, second],
    );
    expect(sent).toStrictEqual(includeThird ? [first, third] : [first]);
    const decisions = [
      [first, "ALLOW_ONCE"],
      [second, "DENY_ONCE"],
    ];
    if (includeThird) {
      decisions.push([third, "ALLOW_ONCE"]);
    }
    expect(answers).toStrictEqual(decisions);
    selectMail(restored, 2);
    await confirmOne(restored, 2);
    await answerReview(2, "Allow and continue");
    await findBatchStatus(restored, second, "Sent");
    expect(requests).toStrictEqual(
      includeThird ? [first, second, third, second] : [first, second, second],
    );
    expect(answers).toStrictEqual([...decisions, [second, "ALLOW_ONCE"]]);
    expect(sent).toStrictEqual(
      includeThird ? [first, third, second] : [first, second],
    );
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test("An exclusion while another draft is loading survives an interrupted review", async () => {
  const { panel, reload, requests, mailbox } = await reviewBatch("standalone");
  const waiting = context.mocks.deferred<void>();
  mockMailReviews(context, async (id) => {
    if (id === first) {
      await waiting.promise;
    }
    return mailbox.drafts.get(id);
  });
  selectMail(panel, 3);
  await findBatchSendButton(panel, "Send 2 emails");
  let restored: HTMLElement;
  try {
    const loading = await reload();
    await within(loading).findByText("Proposal 2");
    click(
      within(loading).getByRole("checkbox", {
        name: "Select all ready emails",
      }),
    );
    await waitFor(() => {
      expect(selection(loading, 2)).toBeChecked();
    });
    selectMail(loading, 2);
    await waitFor(() => {
      expect(selection(loading, 2)).not.toBeChecked();
    });
    restored = await reload();
  } finally {
    waiting.resolve();
  }
  await within(restored).findByText("Proposal 1");
  await within(restored).findByText("0 selected");
  expect(selection(restored, 2)).not.toBeChecked();
  expect(requests).toStrictEqual([]);
  expect(mailbox.sends).toStrictEqual([]);
});

test("Deny takes effect even when the response is interrupted by a reload", async () => {
  const { panel, reload, requests, answers, sent } = await reviewBatch(
    "standalone",
    { denial: "interrupt" },
  );
  selectMail(panel, 1);
  selectMail(panel, 3);
  await confirmOne(panel, 2);
  await answerReview(2, "Deny");
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Review permissions" }),
    ).toBeNull();
  });
  const restored = await reload();
  await within(restored).findByText("0 selected");
  expect(selection(restored, 2)).not.toBeChecked();
  expect(requests).toStrictEqual([second]);
  expect(answers).toStrictEqual([[second, "DENY_ONCE"]]);
  expect(sent).toStrictEqual([]);
});

test.each(routes)(
  "%s keeps a denied draft excluded after a failed response, a selection change and a reload",
  async (route) => {
    const { panel, reload, requests, answers, sent, mailbox } =
      await reviewBatch(route, { denial: "fail" });
    selectMail(panel, 1);
    selectMail(panel, 3);
    await confirmOne(panel, 2);
    await answerReview(2, "Deny");
    await within(panel).findByText("0 completed · 1 failed");
    expect(selection(panel, 2)).not.toBeChecked();
    await expect(findBatchSendButton(panel, "Send")).resolves.toBeDisabled();

    selectMail(panel, 3);
    await findBatchSendButton(panel, "Send 1 email");
    const restored = await reload();
    await findBatchSendButton(restored, "Send 1 email");
    expect(selection(restored, 1)).not.toBeChecked();
    expect(selection(restored, 2)).not.toBeChecked();
    expect(selection(restored, 3)).toBeChecked();
    expect(requests).toStrictEqual([second]);
    expect(answers).toStrictEqual([[second, "DENY_ONCE"]]);
    expect(sent).toStrictEqual([]);

    await confirmOne(restored, 3);
    await answerReview(3, "Allow and continue");
    await findBatchStatus(restored, third, "Sent");
    expect(requests).toStrictEqual([second, third]);
    expect(answers).toStrictEqual([
      [second, "DENY_ONCE"],
      [third, "ALLOW_ONCE"],
    ]);
    expect(sent).toStrictEqual([third]);
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test("A previous send finishing in the background cannot overwrite another review's exclusions", async () => {
  const previous = batchMailUrl(context, [first], "First review");
  const current = batchMailUrl(context, [second, third], "Second review");
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
    [third, batchGmailDraft(3)],
  ]);
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  const requests: string[] = [];
  context.mocks.api(
    mailContract.sendReviewedDraft,
    async ({ params, respond }) => {
      requests.push(params.mailDraftId);
      started.resolve();
      await release.promise;
      const sent = batchGmailDraft(1, {
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      });
      mailbox.drafts.set(first, sent);
      return respond(200, mailResponse(first, sent));
    },
  );
  installCapabilityChat({
    events: completedConversation(`${previous}\n\n${current}`),
  });
  const page = {
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  };
  await setupPage({ context, path: RUN_PATH, ...page });
  const firstCard = await screen.findByText("First review");
  const secondCard = await screen.findByText("Second review");
  try {
    click(firstCard);
    const initial = await screen.findByRole("region", { name: "First review" });
    click(await findBatchSendButton(initial, "Send 1 email"));
    click(await findMailButton("Send", await sendConfirmation(1)));
    await started.promise;
    click(secondCard);
    const next = await screen.findByRole("region", { name: "Second review" });
    await findBatchSendButton(next, "Send 2 emails");
    selectMail(next, 3);
    await findBatchSendButton(next, "Send 1 email");
  } finally {
    release.resolve();
  }
  click(firstCard);
  const finished = await screen.findByRole("region", { name: "First review" });
  await within(finished).findByText("1 completed · 0 failed");
  cleanup();
  const url = new URL(current);
  await setupPage({
    ...page,
    path: url.pathname + url.search,
    context: createTestRuntime(context),
  });
  const restored = await screen.findByRole("region", { name: "Second review" });
  await findBatchSendButton(restored, "Send 1 email");
  expect(selection(restored, 2)).toBeChecked();
  expect(selection(restored, 3)).not.toBeChecked();
  expect(requests).toStrictEqual([first]);
});

test.each(["user", "workspace", "session", "batch", "expiry"] as const)(
  "Gmail selection recovery respects the %s boundary",
  async (change) => {
    const start = new Date(MAIL_BATCH_TIMESTAMP).getTime();
    mockNow(start, context.signal);
    const { panel, reload, requests, mailbox, ids } =
      await reviewBatch("standalone");
    selectMail(panel, 2);
    await findBatchSendButton(panel, "Send 2 emails");
    if (change === "expiry") {
      mockNow(start + 600_000, context.signal);
    }
    const { auth } = batchMailPageFixture(
      change === "user" ? "other-user" : MAIL_BATCH_OWNER_ID,
      change === "workspace" ? "other-org" : MAIL_BATCH_STAFF_ORG_ID,
    );
    const restored = await reload({
      auth:
        change === "session"
          ? { ...auth, session: { id: "other-session", token: "test" } }
          : auth,
      ...(change === "batch"
        ? { path: batchMailPath(context, ids, "Another review") }
        : {}),
    });
    await findBatchSendButton(restored, "Send 3 emails");
    expect(screen.queryByRole("dialog")).toBeNull();
    expect(requests).toStrictEqual([]);
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test("with Google remediation disabled, a fresh batch still selects all ready drafts and uses server batch send", async () => {
  const { panel, reload, requests, mailbox, ids } = await reviewBatch(
    "standalone",
    { enabled: false },
  );
  selectMail(panel, 2);
  await findBatchSendButton(panel, "Send 2 emails");
  const restored = await reload();
  await confirmSelection(restored, [1, 2, 3]);
  await findBatchStatus(restored, third, "Sent");
  expect(mailbox.sends).toStrictEqual(ids);
  expect(requests).toStrictEqual([]);
});

test("Gmail batch recovery narrows the selection to ready drafts and never sends on open", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const third = batchMailId(3);
  const url = batchMailUrl(context, [first, second, third], "Resume review");
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
    [third, batchGmailDraft(3)],
  ]);
  const requests: string[] = [];
  context.mocks.api(mailContract.sendReviewedDraft, ({ params, respond }) => {
    requests.push(params.mailDraftId);
    return respond(
      202,
      gmailApproval(params.mailDraftId, "Review selected proposal"),
    );
  });
  installCapabilityChat({ events: completedConversation(url) });
  const page = {
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: {
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    },
  };
  // Keep the tab and mock server alive across two document lifetimes.
  const documentOwner = createTestRuntime(context);
  installPlatformLifecycle(documentOwner.signal);
  await setupPage({ ...page, context });
  await readyChat();
  const original = await openBatch();
  await findBatchSendButton(original, "Send 3 emails");
  selectMail(original, 2);
  click(await findBatchSendButton(original, "Send 2 emails"));
  click(await findMailButton("Send", await sendConfirmation(2)));
  await screen.findByText("Review selected proposal");
  cleanup();
  documentOwner.dispose();
  mailbox.drafts.set(
    first,
    batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
  );
  const reloaded = createTestRuntime(context);
  installPlatformLifecycle(reloaded.signal);
  await setupPage({ ...page, context: reloaded });
  await readyChat();
  const panel = await openBatch();
  await findBatchSendButton(panel, "Send 1 email");
  expectSelectionBlocked(batchRow(panel, first), "Proposal 1");
  expect(
    within(batchRow(panel, second)).getByRole("checkbox"),
  ).not.toBeChecked();
  expect(within(batchRow(panel, third)).getByRole("checkbox")).toBeChecked();
  expect(requests).toStrictEqual([first]);
  expect(mailbox.sends).toStrictEqual([]);
});

test("Ably mailDraftChanged reloads a batch card only when the changed draft belongs to that batch", async () => {
  const memberId = batchMailId(1);
  const unrelatedId = batchMailId(99);
  const url = batchMailUrl(context, [memberId], "Partner outreach");
  const batchId = new URL(url).searchParams.get("batch")!;
  const mailbox = installBatchMailApi(context, [
    [memberId, batchGmailDraft(1)],
  ]);
  installCapabilityChat({ events: completedConversation(url) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const card = await findMailButton("Review batch emails");
  expect(within(card).getByText("Draft")).toBeInTheDocument();
  expect(mailbox.batchReads).toStrictEqual([batchId]);

  context.mocks.ably.triggerOnChannel(
    `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
    `mailDraftChanged:${unrelatedId}`,
  );

  mailbox.drafts.set(
    memberId,
    batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
  );
  context.mocks.ably.triggerOnChannel(
    `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
    `mailDraftChanged:${memberId}`,
  );
  await within(card).findByText("Sent");
  expect(mailbox.batchReads).toStrictEqual([batchId, batchId]);
});

test("Disposing the app cancels a pending batch preview while the document stays open", async () => {
  const app = createTestRuntime(context);
  const started = app.mocks.deferred<AbortSignal>();
  app.mocks.api(mailContract.getBatch, ({ request, never }) => {
    started.resolve(request.signal);
    return never();
  });
  createChatCapabilityHelpers(app).installCapabilityChat({
    events: completedConversation(batchMailUrl(app, [batchMailId(1)])),
  });
  await setupPage({
    context: app,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const request = await started.promise;
  await expect(findMailButton("Review batch emails")).resolves.toHaveAttribute(
    "aria-busy",
    "true",
  );
  expect(request.aborted).toBeFalsy();
  app.dispose();
  expect(window._okou?.rootSignal.aborted).toBeFalsy();
  expect(request.aborted).toBeTruthy();
});

test("Switching batches cancels the previous panel read while the chat stays open", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const firstUrl = batchMailUrl(context, [first], "First review");
  const secondUrl = batchMailUrl(context, [second], "Second review");
  installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  installCapabilityChat({
    events: completedConversation(`${firstUrl}\n\n${secondUrl}`),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const firstCard = await screen.findByText("First review");
  const secondCard = await screen.findByText("Second review");
  const started = context.mocks.deferred<AbortSignal>();
  const firstBatch = new URL(firstUrl).searchParams.get("batch");
  context.mocks.api(
    mailContract.getBatch,
    ({ params, request, never, respond }) => {
      if (params.batchId === firstBatch) {
        started.resolve(request.signal);
        return never();
      }
      return respond(200, {
        title: "Second review",
        drafts: [{ mailDraftId: second, provider: "gmail", status: "draft" }],
      });
    },
  );
  click(firstCard);
  const request = await started.promise;
  expect(request.aborted).toBeFalsy();
  click(secondCard);
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  expect(request.aborted).toBeTruthy();
});

test("A discarded draft keeps its own label and only the remaining draft can be confirmed", async () => {
  const id = batchMailId(1);
  const sibling = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [id, batchGmailDraft(1)],
    [sibling, batchOutlookDraft(2)],
  ]);
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [id, sibling], "Review"),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const panel = await openBatch();
  await findBatchSendButton(panel, "Send 2 emails");
  click(await findMailButton("Expand all", panel));
  click(await findMailButton(/Discard/i, batchRow(panel, id)));
  const dialog = await screen.findByRole("dialog", { name: /Discard/i });
  click(await findMailButton(/Discard/i, dialog));
  await findBatchStatus(panel, id, "Discarded");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  const row = batchRow(panel, id);
  expect(row).toHaveTextContent("Proposal 1");
  expect(row).toHaveTextContent("reviewer@example.com");
  expect(within(row).queryByRole("checkbox")).toBeNull();
  expect(mailbox.discards).toStrictEqual([id]);
  const remaining = batchRow(panel, sibling);
  expect(remaining).toHaveTextContent("partner@example.com");
  expect(
    within(remaining).getByRole("checkbox", { name: "Select Proposal 2" }),
  ).toBeChecked();
  click(await findBatchSendButton(panel, "Send 1 email"));
  const confirmation = await sendConfirmation(1);
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Send", confirmation));
  await findBatchStatus(panel, sibling, "Sent");
  expect(mailbox.sends).toStrictEqual([sibling]);
  expect(batchRow(panel, id)).toHaveTextContent("Proposal 1");
});

test("Restoring a batch follows a draft notice that overtakes the initial read", async () => {
  const id = batchMailId(1);
  const url = batchMailUrl(context, [id], "Mail review");
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  // The URL panel and the transcript now have independent batch readers.
  const reading = context.mocks.deferred<void>();
  const bothReading = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(mailContract.getBatch, async ({ respond }) => {
    const { provider, status } = mailbox.drafts.get(id)!;
    if (status === "draft") {
      if (!reading.settled()) {
        reading.resolve();
      } else if (!bothReading.settled()) {
        bothReading.resolve();
      }
      await release.promise;
    }
    return respond(200, {
      title: "Mail review",
      drafts: [{ mailDraftId: id, provider, status }],
    });
  });
  installCapabilityChat({ events: completedConversation(url) });
  const params = new URLSearchParams({
    pnl_type: "mail-batch",
    pnl_threadId: RUN_THREAD_ID,
    pnl_batchId: new URL(url).searchParams.get("batch")!,
  });
  try {
    await setupPage({
      context,
      path: `${RUN_PATH}?${params.toString()}`,
      host: "app.okou.ai",
      ...batchMailPageFixture(),
    });
    await bothReading.promise;
    const card = await findMailButton("Review batch emails");
    expect(card).toHaveAttribute("aria-busy", "true");
    mailbox.drafts.set(
      id,
      batchGmailDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
    );
    notifyDraftChanged(id);
    await within(card).findByText("Sent");
  } finally {
    release.resolve();
  }
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await findBatchStatus(panel, id, "Sent");
  expectSelectionBlocked(batchRow(panel, id), "Proposal 1");
  await expect(
    findMailButton("Review batch emails"),
  ).resolves.toHaveTextContent("Sent");
});
