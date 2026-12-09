import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { MAIL_RATE_LIMITED_CODE } from "@okouai/api-contracts/validators/mail";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { createChatEvent } from "../../../mocks/mock-helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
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
  scrollBatchList,
  singleMailUrl,
} from "./mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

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

  const panel = await openBatch(card);
  await findBatchSendButton(panel, "Send 2 emails");
  expect(mailbox.sends).toStrictEqual([]);
});

test("The chat card uses a fresher batch status when a message was sent after its detail read", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchGmailDraft(2)],
  ]);
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    const id = params.mailDraftId;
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
    return respond(200, mailResponse(id, draft));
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
  await within(card).findByText("2 emails · 1 sent");
  expect(mailbox.batchReads).toHaveLength(2);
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
  context.mocks.api(mailContract.getDraft, async ({ params, respond }) => {
    const id = params.mailDraftId.toLowerCase();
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
    return respond(200, mailResponse(id, mailbox.drafts.get(id)!));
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
  await within(card).findByText("3 emails · 2 sent");
  await waitFor(() => {
    return expect(mailbox.batchReads).toHaveLength(2);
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
  const started = new Map(
    ids.map((id) => {
      return [id, context.mocks.deferred<void>()] as const;
    }),
  );
  const releases = new Map(
    ids.map((id) => {
      return [id, context.mocks.deferred<void>()] as const;
    }),
  );
  let inFlight = 0;
  let peakInFlight = 0;
  context.mocks.api(mailContract.sendDraft, async ({ params, respond }) => {
    const id = params.mailDraftId;
    mailbox.sends.push(id);
    inFlight += 1;
    peakInFlight = Math.max(peakInFlight, inFlight);
    started.get(id)?.resolve();
    try {
      await releases.get(id)?.promise;
    } finally {
      inFlight -= 1;
    }
    const draft = mailbox.drafts.get(id);
    if (!draft) {
      throw new Error("Expected a selected draft");
    }
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [...ids, sentId], "Parallel review"),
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
    await Promise.all([
      started.get(ids[0])!.promise,
      started.get(ids[1])!.promise,
    ]);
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
    expect(mailbox.sends).toStrictEqual([ids[0], ids[1]]);
    expect(peakInFlight).toBe(2);

    // A provider event during an in-flight POST must not start a duplicate write.
    mailbox.drafts.set(
      ids[0],
      batchOutlookDraft(1, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
    );
    context.mocks.ably.triggerOnChannel(
      `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
      `mailDraftChanged:${ids[0]}`,
    );
    expect(mailbox.sends).toStrictEqual([ids[0], ids[1]]);

    // Releasing draft 2 while draft 1 is still blocked immediately backfills draft 3.
    releases.get(ids[1])!.resolve();
    await started.get(ids[2])!.promise;
    await findBatchStatus(panel, ids[1], "Sent");
    expect(mailbox.sends).toStrictEqual([ids[0], ids[1], ids[2]]);
    expect(peakInFlight).toBe(2);
    await waitFor(() => {
      expect(within(footer).getByRole("progressbar")).toHaveAttribute(
        "aria-valuetext",
        "Sending 1 of 6…",
      );
    });

    for (const id of [ids[0], ids[2], ids[3], ids[4], ids[5]]) {
      releases.get(id)!.resolve();
    }
    for (const id of ids) {
      await findBatchStatus(panel, id, "Sent");
    }
    expect(peakInFlight).toBe(2);
    expect(new Set(mailbox.sends).size).toBe(6);
    expect(mailbox.sends).toHaveLength(6);
    expectSelectionBlocked(batchRow(panel, ids[0]), "Proposal 1");
    expectSelectionBlocked(batchRow(panel, ids[5]), "Proposal 6");
    click(await findMailButton("Drafts", panel));
    await within(panel).findByText("No drafts left");
    expect(mailButton("Expand all", panel)).toBeNull();
    const resultFooter = panel.querySelector("footer");
    expect(resultFooter).not.toBeNull();
    expect(within(resultFooter!).getByRole("status")).toHaveTextContent(
      "6 completed · 0 failed",
    );
    expect(queryAllByRoleFast("button", resultFooter!)).toHaveLength(0);
  } finally {
    for (const release of releases.values()) {
      if (!release.settled()) {
        release.resolve();
      }
    }
  }
});

test("A MAIL_RATE_LIMITED response stops further dispatches without reloading or locking remaining drafts", async () => {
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
  const firstStarted = context.mocks.deferred<void>();
  const releaseFirst = context.mocks.deferred<void>();
  const rateLimited = context.mocks.deferred<void>();
  let rateLimitThird = true;
  context.mocks.api(mailContract.sendDraft, async ({ params, respond }) => {
    const id = params.mailDraftId;
    mailbox.sends.push(id);
    if (id === ids[0]) {
      firstStarted.resolve();
      await releaseFirst.promise;
    } else if (id === ids[2] && rateLimitThird) {
      // The second worker reaches draft 3 while draft 1 is still in flight.
      rateLimitThird = false;
      rateLimited.resolve();
      return respond(400, {
        error: {
          code: MAIL_RATE_LIMITED_CODE,
          message: "Gmail is temporarily rate-limiting email requests.",
        },
      });
    }
    const draft = mailbox.drafts.get(id)!;
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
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
  const readsBeforeSend = mailbox.reads.length;

  click(await findBatchSendButton(panel, "Send 5 emails"));
  const dialog = await sendConfirmation(5);
  try {
    click(await findMailButton("Send", dialog));
    await Promise.all([firstStarted.promise, rateLimited.promise]);
    releaseFirst.resolve();

    const footer = panel.querySelector("footer")!;
    await waitFor(() => {
      expect(within(footer).getByRole("status")).toHaveTextContent(
        "2 completed · 3 not sent",
      );
    });
    // Drafts 4 and 5 were never dispatched; no reload GET storm fired after 429.
    expect(mailbox.sends).toStrictEqual([ids[0], ids[1], ids[2]]);
    expect(mailbox.reads).toHaveLength(readsBeforeSend);

    // Draft 3 (429) and drafts 4–5 remain ready drafts, checked for explicit retry.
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
      ids[2],
      ids[3],
      ids[4],
    ]);
  } finally {
    if (!releaseFirst.settled()) {
      releaseFirst.resolve();
    }
  }
});

test("A bad-recipient 400 and an uncertain 503 stay isolated while sibling sends complete without auto-retry", async () => {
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
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    const id = params.mailDraftId;
    mailbox.sends.push(id);
    if (id === ids[1]) {
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Invalid recipient" },
      });
    }
    if (id === ids[2]) {
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: "Upstream timeout" },
      });
    }
    const draft = mailbox.drafts.get(id)!;
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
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

test("A send the API answers with a 500 becomes a retryable failure when its readback still finds the draft", async () => {
  const ids = [batchMailId(1), batchMailId(2), batchMailId(3)] as const;
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, index) => {
      return [id, batchGmailDraft(index + 1)] as const;
    }),
  );
  let failSecond = true;
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    const id = params.mailDraftId;
    mailbox.sends.push(id);
    if (id === ids[1] && failSecond) {
      failSecond = false;
      // The API's answer to an unexpected provider error.
      return respond(500, { error: "Internal server error" });
    }
    const draft = mailbox.drafts.get(id)!;
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, ids, "Server error review"),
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
  await within(panel).findByRole("checkbox", { name: "Select Proposal 3" });
  click(await findBatchSendButton(panel, "Send 3 emails"));
  const dialog = await sendConfirmation(3);
  click(await findMailButton("Send", dialog));

  await findBatchStatus(panel, ids[1], "Failed");
  const footer = panel.querySelector("footer")!;
  await waitFor(() => {
    expect(within(footer).getByRole("status")).toHaveTextContent(
      "2 completed · 1 failed",
    );
  });
  expect(
    within(batchRow(panel, ids[1])).getByRole("checkbox", {
      name: "Select Proposal 2",
    }),
  ).toBeChecked();
  expect(
    within(batchRow(panel, ids[1])).queryByText("Outcome unknown"),
  ).toBeNull();
  expect(mailbox.sends).toHaveLength(3);
  expect(new Set(mailbox.sends)).toStrictEqual(new Set(ids));

  click(await findBatchSendButton(panel, "Send 1 email"));
  const retry = await sendConfirmation(1);
  click(await findMailButton("Send", retry));

  await findBatchStatus(panel, ids[1], "Sent");
  expect(mailbox.sends).toHaveLength(4);
  expect(mailbox.sends.at(-1)).toBe(ids[1]);
});

test("A send conflict stays unknown until a later readback finds the draft, then can be sent again", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  let readsFail = false;
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    const draftId = params.mailDraftId.toLowerCase();
    mailbox.reads.push(draftId);
    const draft = mailbox.drafts.get(draftId);
    if (readsFail || !draft) {
      return respond(503, {
        error: {
          code: "PROVIDER_UNAVAILABLE",
          message: "Gmail is unavailable",
        },
      });
    }
    return respond(200, mailResponse(draftId, draft));
  });
  let conflict = true;
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    mailbox.sends.push(params.mailDraftId);
    if (conflict) {
      conflict = false;
      readsFail = true;
      return respond(409, {
        error: {
          code: "CONFLICT",
          message: "This mail draft can no longer be sent",
        },
      });
    }
    const sent: MailDraft = {
      ...mailbox.drafts.get(id)!,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
  });
  installCapabilityChat({
    events: completedConversation(
      batchMailUrl(context, [id], "Conflict review"),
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
  click(
    await findMailButton(
      "Expand reviewer@example.com · Proposal 1",
      batchRow(panel, id),
    ),
  );
  await within(panel).findByText("Message contents 1");
  click(await findBatchSendButton(panel, "Send 1 email"));
  const dialog = await sendConfirmation(1);
  click(await findMailButton("Send", dialog));

  // The readback after the conflict failed, so the batch could not settle it.
  const footer = panel.querySelector("footer")!;
  await waitFor(() => {
    expect(within(footer).getByRole("status")).toHaveTextContent(
      "0 completed · 1 awaiting confirmation · 0 failed",
    );
  });
  let row = batchRow(panel, id);
  expect(within(row).getByRole("status")).toHaveTextContent("Outcome unknown");
  expect(within(row).getByRole("checkbox")).toHaveAttribute(
    "aria-disabled",
    "true",
  );
  expectMailActionBlocked("Send", row);
  const refresh = await findMailButton("Refresh status", row);

  readsFail = false;
  click(refresh);

  await findBatchStatus(panel, id, "Failed");
  row = batchRow(panel, id);
  expect(
    within(row).getByRole("checkbox", { name: "Select Proposal 1" }),
  ).toBeEnabled();
  expect(mailbox.sends).toStrictEqual([id]);
  click(await findMailButton("Send", row));
  const retry = await sendConfirmation(1);
  click(await findMailButton("Send", retry));

  await findBatchStatus(panel, id, "Sent");
  expect(mailbox.sends).toStrictEqual([id, id]);
});

test("A partial send keeps a gateway timeout unknown across close, reopen, and a read that still reports draft", async () => {
  const first = batchMailId(1);
  const uncertain = batchMailId(2);
  const remaining = batchMailId(3);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [uncertain, batchOutlookDraft(2)],
    [remaining, batchGmailDraft(3)],
  ]);
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    const id = params.mailDraftId;
    mailbox.sends.push(id);
    if (id === uncertain) {
      // A gateway can answer while the API is still sending.
      return respond(504, {
        error: { code: "GATEWAY_TIMEOUT", message: "Upstream timeout" },
      });
    }
    const draft = mailbox.drafts.get(id);
    if (!draft) {
      throw new Error("Expected a batch member");
    }
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    mailbox.drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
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

test("A sent member is shared by the batch and the existing single email card and sidebar", async () => {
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

test("An unknown batch member also blocks the existing single email sidebar after a draft readback", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    mailbox.sends.push(params.mailDraftId);
    return respond(504, {
      error: { code: "GATEWAY_TIMEOUT", message: "Upstream timeout" },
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
});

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

test("A 100-draft review filters its loaded rows locally and keeps the batch selection", async () => {
  const ids = Array.from({ length: 100 }, (_, i) => {
    return batchMailId(i + 1);
  });
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, i) => {
      return [id, batchGmailDraft(i + 1, i < 2 ? { to: [] } : {})] as const;
    }),
  );
  const url = batchMailUrl(context, ids, "Outreach");
  installCapabilityChat({
    events: completedConversation(url),
  });
  await setupPage({
    context,
    path: `${RUN_PATH}#inbox`,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  const card = await screen.findByTestId("mail-draft-batch-card-shell");
  await within(card).findByText("100 emails");
  const panel = await openBatch(card);
  await findBatchSendButton(panel, "Send 98 emails");
  // The chat URL names the stored batch, never its members.
  expect(new URLSearchParams(location.search).get("mailBatch")).toBe(
    new URL(url).searchParams.get("batch"),
  );
  expect(location.search).not.toContain(ids[0]);
  expect(location.hash).toBe("#inbox");
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(20);
  expect(mailButton("Next page", panel)).toBeNull();
  for (const count of [40, 60, 80, 100]) {
    scrollBatchList(panel);
    await within(panel).findByText(`Proposal ${count}`);
    expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(
      count,
    );
    await findBatchSendButton(panel, "Send 98 emails");
  }
  selectMail(panel, 100);
  click(await findBatchSendButton(panel, "Send 97 emails"));
  const dialog = await sendConfirmation(97);
  click(await findMailButton("Cancel", dialog));
  const allRows = within(panel).getAllByTestId("mail-draft-batch-row");
  const batchReads = mailbox.batchReads.length;
  expect(mailbox.reads).toHaveLength(100);
  click(await findMailButton("Drafts", panel));
  const matching = within(panel).getAllByTestId("mail-draft-batch-row");
  expect(matching).toHaveLength(100);
  for (const [index, row] of matching.entries()) {
    expect(row).toBe(allRows[index]);
  }
  click(await findMailButton("Sent", panel));
  expect(within(panel).queryByTestId("mail-draft-batch-row")).toBeNull();
  click(await findMailButton("All", panel));
  await findBatchSendButton(panel, "Send 97 emails");
  expect(mailbox.reads).toHaveLength(100);
  expect(mailbox.batchReads).toHaveLength(batchReads);
  await closeBatch(panel);
  expect(location.hash).toBe("#inbox");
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
      requested.resolve();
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
      mailThread: RUN_THREAD_ID,
      mailView: "batch",
      mailBatch: batchId,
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
    const url = batchMailRefUrl("b0000000-0000-4000-a000-000000000001");
    const otherBatchId = "b0000000-0000-4000-a000-000000000002";
    const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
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
  expect(mailbox.batchReads).toStrictEqual([]);
});

test("With MailBatchSend off the batch stays a portable plain link and legacy single email cards still work", async () => {
  const id = batchMailId(1);
  const url = batchMailUrl(context, [id], "Batch compatibility");
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  installCapabilityChat({
    events: completedConversation(
      `${url}\n\n${singleMailUrl(id)}\n\nCompatibility response complete.`,
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(false),
  });
  const transcript = await readyChat();
  await findMailButton("Open draft email: Proposal 1");
  const link = queryAllByRoleFast("link", transcript).find((candidate) => {
    return candidate.getAttribute("href") === url;
  });
  expect(link).toHaveAttribute("href", url);
  expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
  expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();

  click(await findMailButton("Open draft email: Proposal 1"));

  const single = await screen.findByTestId("mail-draft-sidebar");
  await expect(
    within(single).findByText("Message contents 1"),
  ).resolves.toBeInTheDocument();
  expect(mailbox.sends).toStrictEqual([]);
});

test.each(["batch", "detail"] as const)(
  "With batch mail off a customer sees plain batch links and cannot load a direct %s URL",
  async (view) => {
    const id = batchMailId(1);
    const url = batchMailUrl(context, [id], "Private review");
    const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
    installCapabilityChat({
      events: completedConversation(
        `${url}\n\n[Inline review](${url})\n\nPrivate review response complete.`,
      ),
    });
    const params = new URLSearchParams({
      mailThread: RUN_THREAD_ID,
      mailView: view,
      mailBatch: new URL(url).searchParams.get("batch")!,
      ...(view === "detail" ? { mailId: id, mailFrom: "batch" } : {}),
    });

    await setupPage({
      context,
      path: `${RUN_PATH}?${params.toString()}`,
      host: "app.okou.ai",
      ...batchMailPageFixture(false, "customer-mail-user", "org_customer"),
    });

    const transcript = await readyChat();
    await within(transcript).findByText("Private review response complete.");
    expect(
      queryAllByRoleFast("link", transcript).filter((link) => {
        return link.getAttribute("href") === url;
      }),
    ).toHaveLength(2);
    expect(screen.queryByTestId("mail-draft-batch-card-shell")).toBeNull();
    expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();
    expect(screen.queryByTestId("mail-draft-sidebar")).toBeNull();
    expect(mailbox.reads).toStrictEqual([]);
    expect(mailbox.batchReads).toStrictEqual([]);
    expect(mailbox.sends).toStrictEqual([]);
    expect(mailbox.discards).toStrictEqual([]);
  },
);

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
    events: completedConversation(
      `${url}\n\nRestored review response complete.`,
    ),
  });
  const params = new URLSearchParams({
    mailThread: RUN_THREAD_ID,
    mailView: view,
    mailBatch: batchId,
    ...(view === "detail" ? { mailId: second, mailFrom: "batch" } : {}),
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
  expect(new URLSearchParams(location.search).get("mailBatch")).toBe(batchId);
  expect(mailbox.batchReads).toContain(batchId);
  expect(mailbox.sends).toStrictEqual([]);
}

test("A reloaded chat restores its batch review from the batch ID in the URL", async () => {
  await expectRestoredBatch(await openRestoredChat("batch"));
  expect(screen.queryByTestId("mail-draft-sidebar")).toBeNull();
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
