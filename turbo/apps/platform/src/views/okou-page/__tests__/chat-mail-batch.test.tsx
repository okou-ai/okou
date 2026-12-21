import {
  mailContract,
  type MailDraft,
  type GmailApproval,
} from "@okouai/api-contracts/contracts/mail";
import {
  mailDraftChangedEvent,
  sessionOutputChannelName,
} from "@okouai/api-contracts/validators/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { createChatEvent } from "../../../mocks/mock-helpers.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import {
  mockSplitAttachmentChats,
  SECOND_ATTACHMENT_THREAD_ID,
} from "./chat-attachment-test-helpers.ts";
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
  mailResponse,
  mockMailReviews,
  singleMailUrl,
} from "./mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const host = "app.okou.ai";
const panelId = "mail-draft-batch-panel";
const cardId = "mail-draft-batch-card-shell";
const sidebarId = "mail-draft-sidebar";
const first = batchMailId(1);
const second = batchMailId(2);
const third = batchMailId(3);
const delivered = { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP } as const;

function inbox(...messages: MailDraft[]) {
  const ids = messages.map((_, i) => {
    return batchMailId(i + 1);
  });
  const box = installBatchMailApi(
    context,
    messages.map((draft, i) => {
      return [batchMailId(i + 1), draft] as const;
    }),
  );
  function message(id: string) {
    const draft = box.drafts.get(id);
    if (!draft) {
      throw new Error("Unknown mail draft " + id);
    }
    return draft;
  }
  function markSent(id: string) {
    const sent = { ...message(id), ...delivered };
    box.drafts.set(id, sent);
    return sent;
  }
  return {
    ...box,
    ids,
    message,
    markSent,
    url: batchMailUrl(context, ids, "Partner review"),
  };
}

function proposals(count: number) {
  return inbox(
    ...Array.from({ length: count }, (_, i) => {
      return batchGmailDraft(i + 1);
    }),
  );
}

function notify(id: string) {
  context.mocks.ably.triggerOnChannel(
    `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
    mailDraftChangedEvent(id),
  );
}

async function showChat(
  text: string,
  path = RUN_PATH,
  fixture = batchMailPageFixture(),
) {
  installCapabilityChat({ events: completedConversation(text) });
  await setupPage({ context, host, path, ...fixture });
  return readyChat();
}

function reviewPath(url: string, detail = false) {
  const batch = new URL(url).searchParams.get("batch");
  if (!batch) {
    throw new Error("Missing batch ID");
  }
  const params = new URLSearchParams({
    mailThread: RUN_THREAD_ID,
    mailBatch: batch,
    mailView: detail ? "detail" : "batch",
  });
  if (detail) {
    params.set("mailId", second);
    params.set("mailFrom", "batch");
  }
  return RUN_PATH + "?" + params.toString();
}

async function review() {
  const card = await screen.findByTestId(cardId);
  click(await findMailButton("Review batch emails", card));
  return screen.findByTestId(panelId);
}

async function closeReview(panel: HTMLElement, label = "Close emails") {
  const button = await findMailButton(label, panel);
  await waitFor(() => {
    return expect(button).toBeEnabled();
  });
  click(button);
  await waitFor(() => {
    return expect(panel).not.toBeInTheDocument();
  });
}

function choice(panel: HTMLElement, n: number) {
  return within(batchRow(panel, batchMailId(n))).getByRole("checkbox", {
    name: "Select Proposal " + String(n),
  });
}

function blocked(panel: HTMLElement, n: number) {
  expectSelectionBlocked(
    batchRow(panel, batchMailId(n)),
    "Proposal " + String(n),
  );
}

function sendLabel(count: number) {
  return `Send ${String(count)} ${count === 1 ? "email" : "emails"}`;
}

async function confirmSelection(
  panel: HTMLElement,
  count: number,
  cancel = false,
) {
  const label = sendLabel(count);
  const button = await findBatchSendButton(panel, label);
  expect(button).toBeEnabled();
  click(button);
  const dialog = await screen.findByRole("dialog", { name: label + "?" });
  click(await findMailButton(cancel ? "Cancel" : "Send", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
}

test("Cancelling a review sends nothing and confirming sends only the checked Outlook message", async () => {
  const box = inbox(batchGmailDraft(1), batchOutlookDraft(2));
  box.drafts.set(batchMailId(99), batchGmailDraft(99));
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: Array.from(box.drafts, ([mailDraftId, draft]) => {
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
  await showChat(box.url);
  const card = await screen.findByTestId(cardId);
  await within(card).findByText("Partner review");
  expect(screen.getAllByTestId(cardId)).toHaveLength(1);
  expect(mailButton(/^Open draft email:/u)).toBeNull();
  const panel = await review();
  await findBatchSendButton(panel, "Send 2 emails");
  expect(within(panel).queryByText("Proposal 99")).toBeNull();
  expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(2);
  click(await findMailButton("Expand all", panel));
  for (const [n, recipient, provider, domain] of [
    [1, "reviewer@example.com", "Gmail", "mail.google.com"],
    [2, "partner@example.com", "Outlook", "outlook.office.com"],
  ] as const) {
    const row = batchRow(panel, batchMailId(n));
    await within(row).findByText("Message contents " + String(n));
    expect(row).toHaveTextContent(recipient);
    expect(choice(panel, n)).toBeChecked();
    expect(
      queryAllByRoleFast("link", row).find((a) => {
        return a.textContent?.trim() === "Open in " + provider;
      }),
    ).toHaveAttribute("href", expect.stringContaining(domain));
  }
  expect(box.sends).toStrictEqual([]);
  expect(box.discards).toStrictEqual([]);
  click(choice(panel, 1));
  await confirmSelection(panel, 1, true);
  expect(box.sends).toStrictEqual([]);
  await confirmSelection(panel, 1);
  await findBatchStatus(panel, second, "Sent");
  await within(card).findByText("2 emails · 1 sent");
  expect(card).toHaveTextContent("1 draft");
  expect(choice(panel, 1)).toBeEnabled();
  blocked(panel, 2);
  expect(box.sends).toStrictEqual([second]);
  expect(location.pathname).toBe(RUN_PATH);
});

test("The summary counts missing members but offers only available drafts for sending", async () => {
  const box = proposals(3);
  box.markSent(first);
  await showChat(
    batchMailUrl(context, [...box.ids, batchMailId(4)], "Mixed review"),
  );
  const card = await screen.findByTestId(cardId);
  await within(card).findByText("4 emails · 1 sent");
  expect(card).toHaveTextContent("2 drafts");
  expect(box.reads).toStrictEqual([]);
  expect(box.reviews).toStrictEqual([]);
  const panel = await review();
  await expect(
    findBatchSendButton(panel, "Send 2 emails"),
  ).resolves.toBeEnabled();
  expect(box.sends).toStrictEqual([]);
});

test("A delivery notification identifies the bounced recipient without changing draft counts", async () => {
  const box = proposals(6);
  for (const id of box.ids.slice(0, 4)) {
    box.markSent(id);
  }
  await showChat(box.url);
  const card = await screen.findByTestId(cardId);
  await within(card).findByText("2 drafts");
  box.drafts.set(
    first,
    batchGmailDraft(1, {
      ...delivered,
      bounces: [
        {
          recipient: "reviewer@example.com",
          reason: "address_not_found",
          bouncedAt: MAIL_BATCH_TIMESTAMP,
        },
      ],
    }),
  );
  notify(first);
  await within(card).findByText("1 bounced");
  expect(card).toHaveTextContent("6 emails · 4 sent · 1 bounced");
  expect(card).toHaveTextContent("2 drafts");
  const panel = await review();
  await findBatchStatus(panel, first, "Bounced");
  const row = batchRow(panel, first);
  click(await findMailButton("Expand reviewer@example.com · Proposal 1", row));
  await within(row).findByText("Message contents 1");
  expect(row).toHaveTextContent("reviewer@example.com · Address not found");
  await findBatchStatus(panel, second, "Sent");
});

test("Opening a review picks up mail delivered elsewhere after the detail snapshot", async () => {
  const box = proposals(2);
  mockMailReviews(context, (id) => {
    const copy = box.message(id);
    if (id === second) {
      box.markSent(id);
    }
    return copy;
  });
  await showChat(box.url);
  const card = await screen.findByTestId(cardId);
  await within(card).findByText("Draft");
  const panel = await review();
  await within(panel).findByText("Proposal 2");
  await within(card).findByText("2 emails · 1 sent");
  expect(box.sends).toStrictEqual([]);
});

test("Late mail details preserve order and the user's deselection while filters remain usable", async () => {
  const box = inbox(
    batchGmailDraft(1),
    batchOutlookDraft(2),
    batchGmailDraft(3),
  );
  const firstDetail = context.mocks.deferred<void>();
  const secondDetail = context.mocks.deferred<void>();
  mockMailReviews(context, async (id) => {
    if (id === third) {
      return box.message(id);
    }
    await (id === first ? firstDetail : secondDetail).promise;
    return box.markSent(id);
  });
  await showChat(box.url);
  const panel = await review();
  const view = within(panel);
  await view.findByText("Proposal 3");
  expect(view.queryByText("Proposal 1")).toBeNull();
  const all = view.getByRole("checkbox", { name: "Select all ready emails" });
  click(all);
  await waitFor(() => {
    return expect(choice(panel, 3)).toBeChecked();
  });
  click(all);
  await waitFor(() => {
    return expect(choice(panel, 3)).not.toBeChecked();
  });
  click(await findMailButton("Expand all", panel));
  await view.findByText("Message contents 3");
  click(await findMailButton("Sent", panel));
  await view.findByText("No matching emails");
  click(await findMailButton("All", panel));
  await view.findByText("Proposal 3");
  secondDetail.resolve();
  await findBatchStatus(panel, second, "Sent");
  await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent("2");
  await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("1");
  firstDetail.resolve();
  await findBatchStatus(panel, first, "Sent");
  expect(rowOrder(panel)).toStrictEqual(box.ids);
  await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent("1");
  await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("2");
  expect(choice(panel, 3)).not.toBeChecked();
  expect(box.sends).toStrictEqual([]);
});

test("A Gmail CC and an Outlook BCC are sufficient to send without To addresses", async () => {
  const box = inbox(
    batchGmailDraft(1, { to: [], cc: ["reviewer@example.com"] }),
    batchOutlookDraft(2, { to: [], bcc: ["partner@example.com"] }),
  );
  await showChat(box.url);
  const panel = await review();
  await confirmSelection(panel, 2);
  for (const id of box.ids) {
    await findBatchStatus(panel, id, "Sent");
  }
  expect(box.sends).toStrictEqual(box.ids);
});

type Inbox = ReturnType<typeof inbox>;

function simulateDelivery(
  box: Inbox,
  outcome: (
    id: string,
  ) =>
    "sent" | "sending" | "queued" | "rate_limited" | "not_started" | "failed",
  gate?: Promise<void>,
) {
  const batches: string[][] = [];
  context.mocks.api(mailContract.sendDrafts, async ({ body, respond }) => {
    batches.push(body.mailDraftIds);
    box.sends.push(...body.mailDraftIds);
    if (gate) {
      await gate;
    }
    const results = body.mailDraftIds.map((mailDraftId) => {
      const result = outcome(mailDraftId);
      switch (result) {
        case "sent": {
          return {
            mailDraftId,
            outcome: result,
            mailDraft: box.markSent(mailDraftId),
          } as const;
        }
        case "sending": {
          return {
            mailDraftId,
            outcome: result,
            mailDraft: { ...box.message(mailDraftId), status: "sending" },
          } as const;
        }
        case "queued": {
          box.drafts.set(mailDraftId, {
            ...box.message(mailDraftId),
            status: "queued",
          });
          return { mailDraftId, outcome: result } as const;
        }
        case "rate_limited": {
          return {
            mailDraftId,
            outcome: result,
            message: "Please retry later",
          } as const;
        }
        case "failed": {
          return {
            mailDraftId,
            outcome: result,
            message: "Invalid recipient",
          } as const;
        }
        default: {
          return { mailDraftId, outcome: result } as const;
        }
      }
    });
    return respond(200, { results });
  });
  return batches;
}

test("A delivery update during send cannot resubmit the queued selection", async () => {
  const box = proposals(7);
  box.markSent(batchMailId(7));
  const release = context.mocks.deferred<void>();
  const batches = simulateDelivery(
    box,
    (id) => {
      return id === first ? "sent" : "queued";
    },
    release.promise,
  );
  await showChat(box.url);
  const panel = await review();
  await confirmSelection(panel, 6);
  const view = within(panel);
  await expect(view.findByRole("progressbar")).resolves.toHaveAttribute(
    "aria-valuetext",
    "Sending 0 of 6…",
  );
  expect(choice(panel, 4)).toHaveAttribute("aria-disabled", "true");
  await expect(
    findBatchSendButton(panel, "Send 6 emails"),
  ).resolves.toBeDisabled();
  notify(second);
  release.resolve();
  await view.findByText("1 sent · 5 queued");
  const selected = box.ids.slice(0, 6);
  for (const id of selected.slice(1)) {
    await findBatchStatus(panel, id, "Queued");
    box.markSent(id);
    notify(id);
  }
  for (const id of selected) {
    await findBatchStatus(panel, id, "Sent");
  }
  click(await findMailButton("Drafts", panel));
  await view.findByText("No drafts left");
  expect(batches).toStrictEqual([selected]);
});

test("A retry after rate limiting targets only the three unsent drafts", async () => {
  const box = proposals(5);
  let limited = true;
  const batches = simulateDelivery(box, (id) => {
    if (!limited || id === first || id === second) {
      return "sent";
    }
    return id === third ? "rate_limited" : "not_started";
  });
  await showChat(box.url);
  const panel = await review();
  await confirmSelection(panel, 5);
  await within(panel).findByText("2 completed · 3 not sent");
  for (const n of [3, 4, 5]) {
    expect(choice(panel, n)).toBeChecked();
  }
  limited = false;
  await confirmSelection(panel, 3);
  for (const id of box.ids) {
    await findBatchStatus(panel, id, "Sent");
  }
  expect(batches).toStrictEqual([box.ids, box.ids.slice(2)]);
});

test("A failed recipient is retryable while an unconfirmed delivery is locked", async () => {
  const box = proposals(4);
  simulateDelivery(box, (id) => {
    if (id === second) {
      return "failed";
    }
    return id === third ? "sending" : "sent";
  });
  await showChat(box.url);
  const panel = await review();
  await confirmSelection(panel, 4);
  await findBatchStatus(panel, first, "Sent");
  await findBatchStatus(panel, batchMailId(4), "Sent");
  await findBatchStatus(panel, second, "Failed");
  await findBatchStatus(panel, third, "Outcome unknown");
  expect(choice(panel, 2)).toBeChecked();
  blocked(panel, 3);
  expect(box.sends).toStrictEqual(box.ids);
});

test("A stale Outlook draft cannot rejoin a send after an unknown outcome", async () => {
  const box = inbox(
    batchGmailDraft(1),
    batchOutlookDraft(2),
    batchGmailDraft(3),
  );
  const batches = simulateDelivery(box, (id) => {
    return id === second ? "sending" : "sent";
  });
  await showChat(box.url);
  const original = await review();
  await findBatchSendButton(original, "Send 3 emails");
  click(choice(original, 3));
  await confirmSelection(original, 2);
  await findBatchStatus(original, second, "Outcome unknown");
  await closeReview(original);
  const panel = await review();
  await findBatchStatus(panel, second, "Outcome unknown");
  const row = batchRow(panel, second);
  blocked(panel, 2);
  click(await findMailButton("Expand partner@example.com · Proposal 2", row));
  await within(row).findByText(/Check the provider before trying again/u);
  box.drafts.set(second, batchOutlookDraft(2, { body: "Last known draft" }));
  click(await findMailButton("Refresh status", row));
  await within(panel).findByText("Last known draft");
  await findBatchStatus(panel, second, "Outcome unknown");
  expectMailActionBlocked("Send", batchRow(panel, second));
  expect(choice(panel, 3)).not.toBeChecked();
  click(
    within(panel).getByRole("checkbox", { name: "Select all ready emails" }),
  );
  await waitFor(() => {
    return expect(choice(panel, 3)).toBeChecked();
  });
  blocked(panel, 1);
  blocked(panel, 2);
  await confirmSelection(panel, 1);
  await findBatchStatus(panel, third, "Sent");
  box.markSent(second);
  click(await findMailButton("Refresh status", batchRow(panel, second)));
  await findBatchStatus(panel, second, "Sent");
  expect(batches).toStrictEqual([[first, second], [third]]);
});

test.each(["Sent", "Outcome unknown"])(
  "The %s result also prevents sending from the single-message sidebar",
  async (status) => {
    const sent = status === "Sent";
    const box = proposals(sent ? 2 : 1);
    if (!sent) {
      simulateDelivery(box, () => {
        return "sending";
      });
    }
    await showChat(singleMailUrl(first) + "\n\n" + box.url);
    await findMailButton("Open draft email: Proposal 1");
    const panel = await review();
    if (sent) {
      await findBatchSendButton(panel, "Send 2 emails");
      click(choice(panel, 2));
    }
    await confirmSelection(panel, 1);
    await findBatchStatus(panel, first, status);
    await closeReview(panel);
    click(
      await findMailButton(
        sent ? "Open sent email: Proposal 1" : "Open draft email: Proposal 1",
      ),
    );
    const detail = await screen.findByTestId(sidebarId);
    await within(detail).findByText("Message contents 1");
    expectMailActionBlocked("Send", detail);
    if (!sent) {
      box.drafts.set(
        first,
        batchGmailDraft(1, { body: "Latest draft from Gmail" }),
      );
      click(await findMailButton("Refresh status", detail));
      await within(detail).findByText("Latest draft from Gmail");
      expectMailActionBlocked("Send", detail);
    }
    expect(detail).toHaveTextContent(sent ? "Sent" : "Latest draft from Gmail");
    await closeReview(detail, "Close email details");
    const reopened = await review();
    await findBatchStatus(reopened, first, status);
    blocked(reopened, 1);
    await expect(findBatchSendButton(reopened, "Send")).resolves.toBeDisabled();
    expect(box.sends).toStrictEqual([first]);
  },
);

function linkFor(container: HTMLElement, url: string) {
  const link = queryAllByRoleFast("link", container).find((a) => {
    return a.getAttribute("href") === url;
  });
  if (!link) {
    throw new Error("Missing link to " + url);
  }
  return link;
}

test("Only standalone batches become cards while four Markdown contexts open scoped reviews", async () => {
  const box = proposals(2);
  const links = ["Inline", "Table", "List", "Quoted"].map((name) => {
    return batchMailUrl(context, box.ids, name + " review");
  });
  const literal = batchMailUrl(context, box.ids, "Code sample");
  const transcript = await showChat(
    [
      box.url,
      `Before sending, see [inline](${links[0]}).`,
      `| Emails | Team |\n| --- | --- |\n| [table](${links[1]}) | Finance |`,
      `- Open [list](${links[2]})`,
      `> Check [quote](${links[3]}).`,
      "`" + literal + "`",
    ].join("\n\n"),
  );
  await screen.findByTestId(cardId);
  expect(screen.getAllByTestId(cardId)).toHaveLength(1);
  expect(within(transcript).getByText(literal).closest("code")).not.toBeNull();
  expect(within(transcript).getByText("Finance").closest("td")).not.toBeNull();
  for (const [index, url] of links.entries()) {
    const link = linkFor(transcript, url);
    const tag = ["p", "td", "li", "blockquote"][index];
    expect(link.closest(tag)).not.toBeNull();
    click(link);
    const panel = await screen.findByTestId(panelId);
    expect(panel).toHaveAttribute(
      "aria-label",
      ["Inline review", "Table review", "List review", "Quoted review"][index],
    );
    await findBatchSendButton(panel, "Send 2 emails");
    expect(within(panel).getAllByTestId("mail-draft-batch-row")).toHaveLength(
      2,
    );
    expect(location.pathname).toBe(RUN_PATH);
    await closeReview(panel);
  }
  expect(box.sends).toStrictEqual([]);
});

test("A sentence after a bare URL stays readable next to a separate labelled review", async () => {
  const box = proposals(1);
  const other = batchMailUrl(context, [first], "Labelled review");
  const text = `${box.url}. Check the recipient.\n\n[Review separately](${other})\n\nKeep the original details.`;
  const transcript = await showChat(text);
  const card = await screen.findByTestId(cardId);
  expect(card).toHaveTextContent("Labelled review");
  expect(transcript).toHaveTextContent("Check the recipient.");
  expect(transcript).toHaveTextContent("Keep the original details.");
  click(linkFor(transcript, box.url));
  const panel = await screen.findByTestId(panelId);
  await findBatchSendButton(panel, "Send 1 email");
  click(await findMailButton("Expand all", panel));
  await within(panel).findByText("Message contents 1");
  await closeReview(panel);
  await expect(review()).resolves.toHaveAttribute(
    "aria-label",
    "Labelled review",
  );
  expect(screen.getAllByTestId(cardId)).toHaveLength(1);
  expect(box.sends).toStrictEqual([]);
  expect(box.discards).toStrictEqual([]);
});

const reviewId = "b0000000-0000-4000-a000-000000000001";
const otherId = "b0000000-0000-4000-a000-000000000002";
const summary = {
  mailDraftId: first,
  provider: "gmail",
  status: "draft",
} as const;

test.each(["normal chat", "restored sidebar"])(
  "A slow batch leaves the transcript readable in a %s",
  async (entry) => {
    const restore = entry === "restored sidebar";
    const box = proposals(1);
    const url = batchMailRefUrl(reviewId);
    const gate = context.mocks.deferred<void>();
    context.mocks.api(mailContract.getBatch, async ({ respond }) => {
      await gate.promise;
      if (restore) {
        return respond(503, {
          error: {
            code: "INTERNAL_SERVER_ERROR",
            message: "Batch unavailable",
          },
        });
      }
      return respond(200, { title: "Slow review", drafts: [summary] });
    });
    const note = "Continue reading while the review loads.";
    await showChat(
      `[Read batch](${url})\n\n${note}`,
      restore ? reviewPath(url) : RUN_PATH,
    );
    const busy = await findMailButton("Review batch emails");
    expect(busy).toBeDisabled();
    expect(busy).toHaveAttribute("aria-busy", "true");
    expect(screen.getByText(note)).toBeInTheDocument();
    gate.resolve();
    await screen.findByText(restore ? "Batch unavailable" : "Slow review");
    expect(screen.getByText(note)).toBeInTheDocument();
    expect(screen.queryByText("Read batch")?.getAttribute("href")).toBe(
      restore ? url : undefined,
    );
    expect(box.reads).toStrictEqual([]);
    expect(box.reviews).toStrictEqual([]);
  },
);

test.each(["current", "missing", "superseded"])(
  "Returning to chat respects the latest review choice when the pending batch is %s",
  async (result) => {
    const box = proposals(1);
    const title = "Partner outreach";
    const alternate = "Another review";
    const url = batchMailRefUrl(reviewId);
    const other = batchMailRefUrl(otherId);
    installBatchRefApi(
      context,
      [
        [reviewId, { title, mailDraftIds: [first] }],
        [otherId, { title: alternate, mailDraftIds: [first] }],
      ],
      box.drafts,
    );
    let returning = false;
    const refresh = context.mocks.deferred<void>();
    context.mocks.api(mailContract.getBatch, async ({ params, respond }) => {
      if (params.batchId === otherId) {
        return respond(200, { title: alternate, drafts: [summary] });
      }
      if (!returning) {
        return respond(200, { title, drafts: [summary] });
      }
      await refresh.promise;
      if (result === "missing") {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Batch not found" },
        });
      }
      return respond(200, { title, drafts: [{ ...summary, status: "sent" }] });
    });
    const change = result === "superseded";
    mockSplitAttachmentChats(
      context,
      {
        threadId: RUN_THREAD_ID,
        title: "Outgoing mail",
        events: completedConversation(change ? url + "\n\n" + other : url),
      },
      { threadId: SECOND_ATTACHMENT_THREAD_ID, title: "Schedule", events: [] },
    );
    await setupPage({
      context,
      path: RUN_PATH,
      host,
      ...batchMailPageFixture(),
    });
    await screen.findByText(title);
    click(await findLink("Schedule"));
    await waitFor(() => {
      return expect(location.pathname).toBe(
        "/chats/" + SECOND_ATTACHMENT_THREAD_ID,
      );
    });
    returning = true;
    click(await findLink("Outgoing mail"));
    const card = await findMailButton("Review batch emails");
    expect(card).toHaveAttribute("aria-busy", "true");
    expect(card).toBeEnabled();
    expect(card).toHaveTextContent(title);
    expect(card).toHaveTextContent("1 email");
    expect(card).toHaveTextContent("Draft");
    expect(screen.queryByText(url)).toBeNull();
    click(card);
    expect(screen.queryByTestId(panelId)).toBeNull();
    expect(box.reads).toStrictEqual([]);
    expect(box.reviews).toStrictEqual([]);
    if (change) {
      click(await screen.findByText(alternate));
      await screen.findByTestId(panelId);
    }
    expect(screen.queryByTestId(panelId)?.getAttribute("aria-label")).toBe(
      change ? alternate : undefined,
    );
    refresh.resolve();
    const missing = result === "missing";
    if (missing) {
      await screen.findByText(url);
    } else {
      await within(card).findByText("Sent");
    }
    expect(screen.queryByText(url)?.getAttribute("href")).toBe(
      missing ? url : undefined,
    );
    const expected = change ? alternate : title;
    await waitFor(() => {
      return expect(
        screen.queryByTestId(panelId)?.getAttribute("aria-label"),
      ).toBe(missing ? undefined : expected);
    });
  },
);

test("An unavailable batch stays a link alongside a review in stored order", async () => {
  const box = proposals(2);
  installBatchRefApi(
    context,
    [[reviewId, { title: "Stored review", mailDraftIds: [second, first] }]],
    box.drafts,
  );
  const missing = batchMailRefUrl(otherId);
  const transcript = await showChat(
    `${batchMailRefUrl(reviewId)}\n\n[Missing batch](${missing})`,
  );
  await screen.findByText("Stored review");
  await expect(
    within(transcript).findByText("Missing batch"),
  ).resolves.toHaveAttribute("href", missing);
  expect(screen.getAllByTestId(cardId)).toHaveLength(1);
  const panel = await review();
  await findBatchSendButton(panel, "Send 2 emails");
  expect(rowOrder(panel)).toStrictEqual([second, first]);
  expect(box.sends).toStrictEqual([]);
});

function rowOrder(panel: HTMLElement) {
  return within(panel)
    .getAllByTestId("mail-draft-batch-row")
    .map((row) => {
      return row.dataset.mailDraftId;
    });
}

test("Off-site and ambiguous mail links cannot initiate a batch read", async () => {
  const box = proposals(2);
  const url = box.url;
  const path = "/mail/drafts/batch";
  const urls = [
    url.replace(host, "example.org"),
    url.replace(host, host + ".example.org"),
    url.replace(host, "reader@" + host),
    `https://${host}${path}?batch=invalid`,
    url + "&batch=" + second,
    url + "&title=Other",
    url + "#mailBatchIds=1," + first,
    `https://${host}${path}?ids=${first},${second}&title=Legacy`,
  ];
  const transcript = await showChat(
    urls
      .map((href, i) => {
        return `[Message ${String(i)}](${href})`;
      })
      .join("\n\n"),
  );
  await within(transcript).findByText("Message 7");
  for (const href of urls) {
    expect(linkFor(transcript, href)).toBeInTheDocument();
  }
  expect(screen.queryByTestId(cardId)).toBeNull();
  expect(screen.queryByTestId(panelId)).toBeNull();
  expect(box.batchReads).toStrictEqual([]);
  expect(box.reads).toStrictEqual([]);
});

test("Turning off batch sending leaves individual Gmail drafts accessible", async () => {
  const box = proposals(1);
  const transcript = await showChat(
    box.url + "\n\n" + singleMailUrl(first),
    RUN_PATH,
    batchMailPageFixture(false),
  );
  click(await findMailButton("Open draft email: Proposal 1"));
  await within(await screen.findByTestId(sidebarId)).findByText(
    "Message contents 1",
  );
  expect(linkFor(transcript, box.url)).toBeInTheDocument();
  expect(screen.queryByTestId(cardId)).toBeNull();
  expect(screen.queryByTestId(panelId)).toBeNull();
  expect(box.sends).toStrictEqual([]);
});

test("A disabled customer batch cannot be reopened through a direct review URL", async () => {
  const box = proposals(1);
  const transcript = await showChat(
    `${box.url}\n\n[Review here](${box.url})\n\nEnd of review.`,
    reviewPath(box.url),
    batchMailPageFixture(false, "customer-mail-user", "org_customer"),
  );
  await within(transcript).findByText("End of review.");
  expect(
    queryAllByRoleFast("link", transcript).filter((a) => {
      return a.getAttribute("href") === box.url;
    }),
  ).toHaveLength(2);
  for (const id of [cardId, panelId, sidebarId]) {
    expect(screen.queryByTestId(id)).toBeNull();
  }
  expect([
    ...box.reads,
    ...box.batchReads,
    ...box.reviews,
    ...box.sends,
    ...box.discards,
  ]).toStrictEqual([]);
});

test.each(["batch", "second email"])(
  "Reloading a link to the %s preserves batch identity and order",
  async (entry) => {
    const box = proposals(2);
    const url = batchMailUrl(context, box.ids, "Restored review");
    await showChat(url, reviewPath(url, entry === "second email"));
    if (entry === "second email") {
      await within(await screen.findByTestId(sidebarId)).findByText(
        "Message contents 2",
      );
      click(await findLink("Back to emails"));
    }
    const panel = await screen.findByTestId(panelId);
    await findBatchSendButton(panel, "Send 2 emails");
    expect(panel).toHaveAttribute("aria-label", "Restored review");
    expect(rowOrder(panel)).toStrictEqual(box.ids);
    expect(new URL(location.href).searchParams.get("mailBatch")).toBe(
      new URL(url).searchParams.get("batch"),
    );
    expect(screen.queryByTestId(sidebarId)).toBeNull();
    expect(box.sends).toStrictEqual([]);
  },
);

async function streamReply() {
  const runId = crypto.randomUUID();
  const eventId = crypto.randomUUID();
  const channel = sessionOutputChannelName(
    MAIL_BATCH_OWNER_ID,
    MAIL_BATCH_STAFF_ORG_ID,
    runId,
  );
  const text = "Draft two updates for review";
  const chatEvents = [promptEvent({ id: "outgoing", seqId: 1, runId, text })];
  createChatRunFixtures(context).installRunChat({
    chatEvents,
    activeRunIds: [runId],
  });
  await setupPage({ context, host, path: RUN_PATH, ...batchMailPageFixture() });
  await screen.findByText(text);
  await waitFor(() => {
    return expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, runId),
    ).toBeTruthy();
  });
  let chunkIndex = 0;
  let reply = "";
  return {
    append(delta: string) {
      reply += delta;
      context.mocks.ably.triggerOnChannel(channel, runId, {
        runId,
        eventId,
        threadId: RUN_THREAD_ID,
        runEventId: "review-stream",
        createdAt: MAIL_BATCH_TIMESTAMP,
        chunkIndex: chunkIndex++,
        delta,
      });
    },
    finish() {
      chatEvents.push(
        assistantEvent({
          runId,
          id: eventId,
          text: reply,
          seqId: 2,
          createdAt: MAIL_BATCH_TIMESTAMP,
        }),
        completedEvent({ id: "done", runId, seqId: 3 }),
      );
      createChatEvent(RUN_THREAD_ID);
    },
  };
}

test("A streamed bare URL becomes one review only after its boundary arrives", async () => {
  const box = proposals(2);
  const stream = await streamReply();
  const prefix = box.url.slice(0, -8);
  stream.append(prefix);
  await screen.findByText(prefix);
  expect(screen.queryByTestId(cardId)).toBeNull();
  stream.append(box.url.slice(-8));
  await waitFor(() => {
    return expect(linkFor(document.body, box.url)).toBeInTheDocument();
  });
  expect(screen.queryByTestId(cardId)).toBeNull();
  const note = "Review both messages.";
  stream.append("\n\n" + note);
  const panel = await review();
  await findBatchSendButton(panel, "Send 2 emails");
  expect(rowOrder(panel)).toStrictEqual(box.ids);
  await closeReview(panel);
  stream.finish();
  await screen.findByText(note);
  expect(screen.getAllByTestId(cardId)).toHaveLength(1);
  expect(screen.getByTestId(cardId)).toHaveTextContent("Partner review");
  expect(box.sends).toStrictEqual([]);
});

test("Closing a Markdown link allows review before the response finishes", async () => {
  const box = proposals(2);
  const stream = await streamReply();
  stream.append("[Review both drafts](" + box.url);
  await screen.findByText(/Review both drafts/u);
  expect(screen.queryByTestId(cardId)).toBeNull();
  stream.append(")");
  const panel = await review();
  await findBatchSendButton(panel, "Send 2 emails");
  expect(rowOrder(panel)).toStrictEqual(box.ids);
  expect(box.sends).toStrictEqual([]);
});

test("A full-width parenthesis ends the inline review URL without swallowing the note", async () => {
  const box = proposals(2);
  const url = batchMailUrl(context, box.ids, "CJK inline batch");
  const transcript = await showChat("请查看 " + url + "（共两封）");
  const link = await waitFor(() => {
    return linkFor(transcript, url);
  });
  expect(link.textContent).toBe(url);
  expect(transcript).toHaveTextContent("（共两封）");
  click(link);
  const panel = await screen.findByTestId(panelId);
  expect(panel).toHaveAttribute("aria-label", "CJK inline batch");
  await findBatchSendButton(panel, "Send 2 emails");
  expect(choice(panel, 2)).toBeChecked();
});

function approval(requestId: string, message: string): GmailApproval {
  return {
    requestId,
    payload: {
      v: 1,
      source: "gmail",
      message,
      requestedSchema: {
        type: "object",
        properties: {
          approval_choice: {
            title: "Send this email?",
            type: "string",
            enum: ["ALLOW_ONCE", "DENY_ONCE"],
            enumNames: ["Allow once", "Deny"],
          },
        },
        required: ["approval_choice"],
      },
    },
  };
}

function googleReview(box: Inbox) {
  const fixture = batchMailPageFixture();
  const followUp = crypto.randomUUID();
  const requests: string[] = [];
  const answers: string[] = [];
  context.mocks.api(
    mailContract.sendReviewedDraft,
    ({ params, body, respond }) => {
      const id = params.mailDraftId;
      const answer = body.answer;
      if (!answer) {
        requests.push(id);
        return respond(202, approval(id, "Review " + box.message(id).subject));
      }
      answers.push(answer.requestId);
      if (answer.choice === "DENY_ONCE") {
        return respond(204);
      }
      if (id === first && answer.requestId === first) {
        return respond(202, approval(followUp, "Confirm recipient"));
      }
      if (id !== first || answer.requestId !== followUp) {
        throw new Error("Unexpected approval response");
      }
      return respond(200, mailResponse(id, box.markSent(id)));
    },
  );
  installCapabilityChat({ events: completedConversation(box.url) });
  const page = {
    path: RUN_PATH,
    host,
    ...fixture,
    featureSwitches: {
      ...fixture.featureSwitches,
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    },
  };
  return { page, requests, answers, followUp };
}

test.each(["recipient confirmation", "delivery from another page"])(
  "Gmail advances only after %s and respects denial for the next recipient",
  async (mode) => {
    const box = proposals(2);
    const { page, requests, answers, followUp } = googleReview(box);
    await setupPage({ context, ...page });
    await readyChat();
    const panel = await review();
    const view = within(panel);
    await confirmSelection(panel, 2);
    await view.findByText("Review Proposal 1");
    const local = mode === "recipient confirmation";
    if (local) {
      const allow = await findMailButton("Allow once", panel);
      click(allow);
      click(allow);
      await view.findByText("Confirm recipient");
    }
    expect(view.getByRole("progressbar")).toHaveAttribute("aria-valuenow", "0");
    if (local) {
      click(await findMailButton("Allow once", panel));
    } else {
      box.markSent(first);
      notify(first);
    }
    await view.findByText("Review Proposal 2");
    expect(view.getByRole("progressbar")).toHaveAttribute("aria-valuenow", "1");
    click(await findMailButton("Deny", panel));
    await view.findByText("1 completed · 0 failed");
    await findBatchStatus(panel, first, "Sent");
    expect(requests).toStrictEqual([first, second]);
    expect(answers).toStrictEqual(local ? [first, followUp, second] : [second]);
    click(choice(panel, 2));
    await expect(
      findBatchSendButton(panel, "Send 1 email"),
    ).resolves.toBeEnabled();
  },
);

test("Reloading during Gmail approval keeps only selected drafts that are still unsent", async () => {
  const box = proposals(3);
  const { page, requests } = googleReview(box);
  // Keep the provider and tab storage alive across the two document lifetimes.
  const original = createTestRuntime(context);
  installPlatformLifecycle(original.signal);
  await setupPage({ context, ...page });
  await readyChat();
  const panel = await review();
  await findBatchSendButton(panel, "Send 3 emails");
  click(choice(panel, 2));
  await confirmSelection(panel, 2);
  await within(panel).findByText("Review Proposal 1");
  cleanup();
  original.dispose();
  box.markSent(first);
  const next = createTestRuntime(context);
  installPlatformLifecycle(next.signal);
  await setupPage({ context: next, ...page });
  await readyChat();
  const restored = await review();
  await findBatchSendButton(restored, "Send 1 email");
  blocked(restored, 1);
  expect(choice(restored, 2)).not.toBeChecked();
  expect(choice(restored, 3)).toBeChecked();
  expect(requests).toStrictEqual([first]);
  expect(box.sends).toStrictEqual([]);
});
