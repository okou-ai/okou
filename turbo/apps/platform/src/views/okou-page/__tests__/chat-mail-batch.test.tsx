import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { mailDraftChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { HttpResponse } from "msw";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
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
  mockMailReviews,
  singleMailUrl,
} from "./mail-batch-test-helpers.ts";
import {
  closeBatch,
  gmailApproval,
  notifyDraftChanged,
  openBatch,
  selectMail,
  sendConfirmation,
} from "./chat-mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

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
  notifyDraftChanged(context, second);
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

test("Folding a batch preserves the expanded draft and the reviewer's selection", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [id], "Proposal review"),
    ),
  });
  const fixture = batchMailPageFixture();
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...fixture,
    featureSwitches: {
      ...fixture.featureSwitches,
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
  await readyChat();
  const panel = await openBatch();
  const selected = await within(panel).findByRole("checkbox", {
    name: "Select Proposal 1",
  });
  click(selected);
  click(await findMailButton("Expand all", panel));
  const body = await within(panel).findByText("Message contents 1");
  click(await findMailButton("Toggle right panel", panel));
  await waitFor(() => {
    expect(body).not.toBeVisible();
  });
  click(await findMailButton("Toggle right panel"));
  await waitFor(() => {
    expect(body).toBeVisible();
  });
  expect(selected).not.toBeChecked();
  expect(mailbox.sends).toStrictEqual([]);
});

test.each(["collapse", "close"] as const)(
  "An expanded batch row drops its late MIME preview on %s",
  async (action) => {
    const id = batchMailId(1);
    const draft = batchGmailDraft(1, {
      attachments: [
        {
          filename: "plan.pdf",
          partId: "2",
          contentType: "application/pdf",
          size: 12,
        },
      ],
    });
    installBatchMailApi(context, [[id, draft]]);
    const started = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    context.mocks.http.get(
      /\/api\/mail\/drafts\/[^/]+\/attachments\/[^/]+$/u,
      async () => {
        if (!started.settled()) {
          started.resolve();
          await release.promise;
        }
        return new HttpResponse(new Blob(["%PDF-1.4"]));
      },
    );
    installCapabilityChat({
      events: completedConversation(
        batchMailUrl(context, [id], "Proposal review"),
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
    expect(within(panel).queryByText("plan.pdf")).toBeNull();
    click(await findMailButton("Expand all", panel));
    await within(panel).findByText("plan.pdf");
    await started.promise;
    if (action === "collapse") {
      click(await findMailButton("Collapse all", panel));
    } else {
      await closeBatch(panel);
    }
    await waitFor(() => {
      expect(screen.queryByText("plan.pdf")).toBeNull();
    });
    if (action === "collapse") {
      click(await findMailButton("Expand all", panel));
      await findMailButton("Open pdf preview for plan.pdf", panel);
    }
  },
);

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
  notifyDraftChanged(context, second);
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
      new URL(url).pathname.slice("/actions/".length),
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
  notifyDraftChanged(context, first);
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

test.each(["missing", "duplicate"])(
  "A %s receipt locks only the email with an uncertain outcome",
  async (receipt) => {
    const ids = [batchMailId(1), batchMailId(2)];
    installBatchMailApi(
      context,
      ids.map((id, index) => {
        return [id, batchGmailDraft(index + 1)] as const;
      }),
    );
    context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
      return respond(200, {
        results: [
          { mailDraftId: body.mailDraftIds[0]!, outcome: "failed" },
          ...(receipt === "duplicate"
            ? [
                {
                  mailDraftId: body.mailDraftIds[1]!,
                  outcome: "queued" as const,
                },
                {
                  mailDraftId: body.mailDraftIds[1]!,
                  outcome: "failed" as const,
                },
              ]
            : []),
        ],
      });
    });
    installCapabilityChat({
      events: completedConversation(
        batchMailUrl(context, ids, "Unknown delivery"),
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
    click(await findBatchSendButton(panel, "Send 2 emails"));
    const dialog = await sendConfirmation(2);
    click(await findMailButton("Send", dialog));
    await findBatchStatus(panel, ids[0]!, "Failed");
    await findBatchStatus(panel, ids[1]!, "Outcome unknown");
    expectSelectionBlocked(batchRow(panel, ids[1]!), "Proposal 2");
    expect(
      within(batchRow(panel, ids[0]!)).getByRole("checkbox"),
    ).toBeChecked();
  },
);

test("A lost batch response releases confirmation but keeps every dispatched email locked", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  // Transport loss has no typed HTTP response to return.
  context.mocks.http.post("*/api/mail/drafts/send", () => {
    return HttpResponse.error();
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, ids, "Unknown delivery"),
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
  click(await findBatchSendButton(panel, "Send 2 emails"));
  const dialog = await sendConfirmation(2);
  click(await findMailButton("Send", dialog));
  for (const [index, id] of ids.entries()) {
    await findBatchStatus(panel, id, "Outcome unknown");
    expectSelectionBlocked(batchRow(panel, id), "Proposal " + (index + 1));
  }
  expect(dialog).not.toBeInTheDocument();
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
      `${singleMailUrl(context, id)}\n\n${batchMailUrl(context, [id, batchMailId(2)], "Shared review")}`,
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
  notifyDraftChanged(context, id);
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
        `${singleMailUrl(context, id)}\n\n${batchMailUrl(context, [id], "Shared uncertainty")}`,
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
  click(await findMailButton("More options", firstReview));
  const recipient = await screen.findByText("Always allow for this recipient");
  click(recipient);
  click(recipient);
  const recipientReview = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await expect(
    within(recipientReview).findByText("Confirm recipient"),
  ).resolves.toBeInTheDocument();
  expect(
    within(panel).getByRole("progressbar", { hidden: true }),
  ).toHaveAttribute("aria-valuenow", "0");
  click(await findMailButton("Allow once", recipientReview));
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

test("Reopening a batch with updated members preserves existing row snapshots", async () => {
  const id = batchMailId(1);
  const sibling = batchMailId(2);
  const added = batchMailId(3);
  const batchId = "b0000000-0000-4000-a000-000000000099";
  const mailbox = installBatchMailApi(context, [
    [id, batchGmailDraft(1)],
    [sibling, batchOutlookDraft(2)],
    [added, batchGmailDraft(3)],
  ]);
  installBatchRefApi(
    context,
    [[batchId, { mailDraftIds: [id, sibling], title: "Review" }]],
    mailbox.drafts,
  );
  installCapabilityChat({
    events: completedConversation(batchMailRefUrl(context, batchId)),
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

  await closeBatch(panel);
  installBatchRefApi(
    context,
    [[batchId, { mailDraftIds: [id, sibling, added], title: "Review" }]],
    mailbox.drafts,
  );
  const reopened = await openBatch();
  await waitFor(() => {
    expect(batchRow(reopened, added)).toHaveTextContent("Proposal 3");
  });
  const discardedRow = batchRow(reopened, id);
  expect(discardedRow).toHaveTextContent("Proposal 1");
  expect(discardedRow).toHaveTextContent("reviewer@example.com");
  await findBatchStatus(reopened, id, "Discarded");
});
