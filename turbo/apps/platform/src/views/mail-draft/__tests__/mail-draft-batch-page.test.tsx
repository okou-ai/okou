import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import { click, setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  batchGmailDraft,
  batchMailId,
  batchMailPath,
  batchMailPageFixture,
  batchMailRefPath,
  batchOutlookDraft,
  batchRow,
  expectMailActionBlocked,
  expectSelectionBlocked,
  findBatchSendButton,
  findBatchStatus,
  findMailButton,
  installBatchMailApi,
  installBatchRefApi,
  MAIL_BATCH_TIMESTAMP,
  mailButton,
  mailResponse,
  mockMailReviews,
  scrollBatchList,
} from "../../okou-page/__tests__/mail-batch-test-helpers.ts";

const context = testContext();
const UNAVAILABLE = "This email is no longer available.";
const STORED_BATCH_ID = "b0000000-0000-4000-a000-000000000003";

async function openPage(
  path: string,
  smoothExpansion = false,
): Promise<HTMLElement> {
  const fixture = batchMailPageFixture();
  await setupPage({
    context,
    path,
    host: "app.okou.ai",
    ...fixture,
    featureSwitches: {
      ...fixture.featureSwitches,
      [FeatureSwitchKey.SmoothMailDraftExpansion]: smoothExpansion,
    },
  });
  return await screen.findByTestId("mail-draft-batch-panel");
}

function renderedIds(panel: HTMLElement): (string | undefined)[] {
  return within(panel)
    .getAllByTestId("mail-draft-batch-row")
    .map((row) => {
      return row.dataset.mailDraftId;
    });
}

test("A stored batch link opens its ordered, case-normalized, deduplicated group without writing mail", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [first, batchGmailDraft(1)],
    [second, batchOutlookDraft(2)],
  ]);
  const title = "Partner & budget <review>";
  const path = batchMailPath(
    context,
    [second.toUpperCase(), first, second],
    title,
  );

  const panel = await openPage(path);

  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  expect(panel).toHaveAttribute("aria-label", title);
  expect(within(panel).getByText(title)).toBeInTheDocument();
  expect(renderedIds(panel)).toStrictEqual([second, first]);
  expect(
    within(panel).getAllByRole("checkbox", { name: "Select Proposal 2" }),
  ).toHaveLength(1);
  expect(panel.querySelector("review")).toBeNull();
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
  expect(location.pathname).toBe("/mail/drafts/batch");
  expect(location.search).toBe(new URL(path, location.origin).search);
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
});

test("expanded sent Gmail rows use only their own attachment metadata", async () => {
  const first = batchMailId(1);
  const second = batchMailId(2);
  const sent = {
    status: "sent",
    gmailReview: "ready",
    gmailThreadId: "shared-thread",
  } as const;
  installBatchMailApi(context, [
    [
      first,
      batchGmailDraft(1, {
        ...sent,
        sentGmailMessageId: "original",
        gmailAttachmentMetadata: [{ filename: "quote.pdf" }],
      }),
    ],
    [
      second,
      batchGmailDraft(2, {
        ...sent,
        sentGmailMessageId: "reply",
        gmailAttachmentMetadata: [],
      }),
    ],
  ]);
  await setupPage({
    context,
    path: batchMailPath(context, [first, second]),
    host: "app.okou.ai",
    ...batchMailPageFixture(),
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByText("Proposal 2");
  click(await findMailButton("Expand all", panel));
  await findMailButton("quote.pdf", batchRow(panel, first));
  const reply = batchRow(panel, second);
  await within(reply).findByText("Message contents 2");
  expect(mailButton("Load attachments", reply)).toBeNull();
  expect(mailButton("quote.pdf", reply)).toBeNull();
});

function installReadyBatch(quantity: number) {
  const ids = Array.from({ length: quantity }, (_, i) => {
    return batchMailId(i + 1);
  });
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, i) => {
      return [id, batchGmailDraft(i + 1)] as const;
    }),
  );
  return { ids, mailbox };
}

test.each([1, 20])(
  "A standalone batch accepts exactly %i UUID members and remains review-only on navigation",
  async (quantity) => {
    const { ids, mailbox } = installReadyBatch(quantity);
    const panel = await openPage(batchMailPath(context, ids, "Bounded review"));

    await within(panel).findByRole("checkbox", {
      name: `Select Proposal ${String(quantity)}`,
    });
    expect(renderedIds(panel)).toStrictEqual(ids);
    expect(mailbox.sends).toStrictEqual([]);
    expect(mailbox.discards).toStrictEqual([]);
  },
);

async function openScrollableBatch() {
  const ids = Array.from({ length: 25 }, (_, i) => {
    return batchMailId(i + 1);
  });
  const mailbox = installBatchMailApi(
    context,
    ids.map((id, i) => {
      return [
        id,
        batchGmailDraft(
          i + 1,
          i === 0 ? { status: "sent" } : i === 24 ? { to: [] } : {},
        ),
      ] as const;
    }),
  );
  const panel = await openPage(batchMailPath(context, [...ids, ids[0]!]));
  return { ids, mailbox, panel };
}

test("A scrolling review preserves earlier rows, filters and selections as drafts append", async () => {
  const { ids, mailbox, panel } = await openScrollableBatch();
  await findBatchSendButton(panel, "Send 23 emails");
  expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 20));
  const firstRow = batchRow(panel, ids[0]!);
  await expect(findMailButton("All", panel)).resolves.toHaveTextContent("25");
  await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent(
    "24",
  );

  scrollBatchList(panel, false);
  expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 20));
  scrollBatchList(panel);
  await within(panel).findByText("Proposal 25");
  expect(renderedIds(panel)).toStrictEqual(ids);
  expect(batchRow(panel, ids[0]!)).toBe(firstRow);
  const allReady = await within(panel).findByRole("checkbox", {
    name: "Select all ready emails",
  });
  click(allReady);
  await expect(findBatchSendButton(panel, "Send")).resolves.toBeDisabled();
  click(allReady);
  await findBatchSendButton(panel, "Send 23 emails");
  click(within(batchRow(panel, ids[20]!)).getByRole("checkbox"));
  await findBatchSendButton(panel, "Send 22 emails");

  click(await findMailButton("Sent", panel));
  await within(panel).findByText("Proposal 1");
  expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 1));
  click(await findMailButton("Drafts", panel));
  await within(panel).findByText("Proposal 2");
  expect(renderedIds(panel)).toStrictEqual(ids.slice(1));
  await findBatchSendButton(panel, "Send 22 emails");
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
});

test("One confirmation sends more than twenty selected drafts, including unrendered rows, in order", async () => {
  const { ids, mailbox, panel } = await openScrollableBatch();
  await findBatchSendButton(panel, "Send 23 emails");
  expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 20));
  // Deselect two visible drafts. The final four ready drafts have never been rendered.
  click(within(batchRow(panel, ids[2]!)).getByRole("checkbox"));
  click(within(batchRow(panel, ids[1]!)).getByRole("checkbox"));
  click(await findMailButton("Sent", panel));
  await within(panel).findByText("Proposal 1");
  click(await findBatchSendButton(panel, "Send 21 emails"));
  const dialog = await screen.findByRole("dialog", { name: "Send 21 emails?" });
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Send", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  // The dialog closes when the queue starts; the sends finish behind it.
  await waitFor(() => {
    expect(mailbox.sends).toStrictEqual(
      ids.filter((_, i) => {
        return i !== 0 && i !== 1 && i !== 2 && i !== 24;
      }),
    );
  });
  await expect(findMailButton("Drafts", panel)).resolves.toHaveTextContent("3");
  await expect(findMailButton("Sent", panel)).resolves.toHaveTextContent("22");
  expect(mailbox.discards).toStrictEqual([]);
});

test("Sending the last appended draft keeps the remaining rows visible in the Drafts filter", async () => {
  const { ids, mailbox } = installReadyBatch(21);
  const panel = await openPage(batchMailPath(context, ids));
  await findBatchSendButton(panel, "Send 21 emails");
  click(await findMailButton("Drafts", panel));
  await within(panel).findByText("Proposal 20");
  scrollBatchList(panel);
  await within(panel).findByText("Proposal 21");
  click(await findMailButton("Expand all", panel));
  click(await findMailButton("Send", batchRow(panel, ids[20]!)));
  const dialog = await screen.findByRole("dialog", { name: "Send 1 email?" });
  click(await findMailButton("Send", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(mailbox.sends).toStrictEqual(ids.slice(20));
  });
  expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 20));
  await findBatchSendButton(panel, "Send 20 emails");
});

test("A truncated review never enables the missing or unverified members", async () => {
  const ids = [batchMailId(1), batchMailId(2)];
  installBatchMailApi(context, [
    [ids[0]!, batchGmailDraft(1)],
    [ids[1]!, batchGmailDraft(2)],
  ]);
  context.mocks.api(mailContract.reviewBatch, ({ respond }) => {
    return respond(
      200,
      new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(
            new TextEncoder().encode(
              JSON.stringify({
                mailDraftId: ids[0],
                draft: batchGmailDraft(1),
              }) + "\n{",
            ),
          );
          controller.close();
        },
      }),
    );
  });
  const panel = await openPage(batchMailPath(context, ids));
  await expect(
    findBatchSendButton(panel, "Send 1 email"),
  ).resolves.toBeEnabled();
  expect(renderedIds(panel)).toStrictEqual(ids);
});

test("The first twenty drafts stay available while a later draft is still loading", async () => {
  const { ids, mailbox } = installReadyBatch(21);
  const release = context.mocks.deferred<void>();
  mockMailReviews(context, async (id) => {
    if (id === ids[20]) {
      await release.promise;
    }
    return mailbox.drafts.get(id);
  });
  const page = await startPage({
    context,
    path: batchMailPath(context, ids),
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  try {
    await page.content;
    const panel = await screen.findByTestId("mail-draft-batch-panel");
    await within(panel).findByText("Proposal 20");
    expect(renderedIds(panel)).toStrictEqual(ids.slice(0, 20));
    await expect(findBatchSendButton(panel, "Send")).resolves.toBeDisabled();
    expect(mailbox.sends).toStrictEqual([]);
  } finally {
    release.resolve();
  }
  await page.ready;
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await expect(
    findBatchSendButton(panel, "Send 21 emails"),
  ).resolves.toBeEnabled();
});

test.each([
  { action: "keep all", selected: [1, 2, 3], send: "Send 3 emails" },
  { action: "uncheck one", selected: [2, 3], send: "Send 2 emails" },
  { action: "clear all", selected: [], send: "Send" },
])(
  "Select all while drafts load, then $action",
  async ({ action, selected, send }) => {
    const ids = [1, 2, 3, 4].map(batchMailId);
    const mailbox = installBatchMailApi(context, [
      [ids[0]!, batchGmailDraft(1)],
      [ids[1]!, batchOutlookDraft(2)],
      [ids[2]!, batchGmailDraft(3)],
      [ids[3]!, batchGmailDraft(4, { to: [] })],
    ]);
    const second = context.mocks.deferred<void>();
    const rest = context.mocks.deferred<void>();
    mockMailReviews(context, async (id) => {
      if (id === ids[1]) {
        await second.promise;
      } else if (id !== ids[0]) {
        await rest.promise;
      }
      return mailbox.drafts.get(id);
    });
    const page = await startPage({
      context,
      path: batchMailPath(context, ids),
      host: "app.okou.ai",
      ...batchMailPageFixture(),
    });
    await page.content;
    const panel = await screen.findByTestId("mail-draft-batch-panel");
    const selection = (number: number) => {
      return within(panel).getByRole("checkbox", {
        name: `Select Proposal ${String(number)}`,
      });
    };
    try {
      await within(panel).findByText("Proposal 1");
      const all = within(panel).getByRole("checkbox", {
        name: "Select all ready emails",
      });
      click(all);
      await waitFor(() => {
        expect(selection(1)).toBeChecked();
      });
      if (action !== "keep all") {
        click(action === "clear all" ? all : selection(1));
        await within(panel).findByRole("checkbox", {
          name: "Select Proposal 1",
          checked: false,
        });
      }
      second.resolve();
      await within(panel).findByRole("checkbox", {
        name: "Select Proposal 2",
        checked: selected.includes(2),
      });
    } finally {
      if (!second.settled()) {
        second.resolve();
      }
      rest.resolve();
    }
    await page.ready;
    await findBatchSendButton(panel, send);
    expect(
      within(panel).queryAllByRole("checkbox", {
        name: /^Select Proposal /,
        checked: true,
      }),
    ).toStrictEqual(selected.map(selection));
    expectSelectionBlocked(batchRow(panel, ids[3]!), "Proposal 4");
    expect(mailbox.sends).toStrictEqual([]);
  },
);

test("A short link to an unavailable batch exposes no mail actions", async () => {
  const mailbox = installBatchMailApi(context, [
    [batchMailId(1), batchGmailDraft(1)],
  ]);
  const batchId = "b0000000-0000-4000-a000-000000000002";
  const stored = installBatchRefApi(context, []);

  await setupPage({
    context,
    path: batchMailRefPath(batchId),
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });

  await expect(screen.findByText(UNAVAILABLE)).resolves.toBeInTheDocument();
  expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();
  expect(stored.reads).toStrictEqual([batchId]);
  expect(mailbox.reads).toStrictEqual([]);
  expect(mailbox.reviews).toStrictEqual([]);
});

test("An absent title uses the Batch email fallback", async () => {
  const id = batchMailId(1);
  installBatchMailApi(context, [[id, batchGmailDraft(1)]]);

  const panel = await openPage(batchMailPath(context, [id]));

  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  expect(panel).toHaveAttribute("aria-label", "Batch email");
  expect(within(panel).getByText("Batch email")).toBeInTheDocument();
});

test("A 120-character title is preserved as escaped text rather than interpreted markup", async () => {
  const id = batchMailId(1);
  installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  const title = "<img src=x onerror=alert(1)>".padEnd(120, "x");

  const panel = await openPage(batchMailPath(context, [id], title));

  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  expect(panel).toHaveAttribute("aria-label", title);
  expect(within(panel).getByText(title)).toBeInTheDocument();
  expect(panel.querySelector("img[onerror], script")).toBeNull();
});

const storedPath = batchMailRefPath(STORED_BATCH_ID);
const invalidPaths = [
  ["no batch", "/mail/drafts/batch"],
  ["an empty batch ID", "/mail/drafts/batch?batch="],
  ["a malformed batch ID", "/mail/drafts/batch?batch=not-a-uuid"],
  ["a duplicate batch query", `${storedPath}&batch=${batchMailId(2)}`],
  ["an extra query", `${storedPath}&title=Second`],
  ["a fragment", `${storedPath}#not-allowed`],
  [
    "a member list instead of a stored batch",
    `/mail/drafts/batch?ids=${batchMailId(1)},${batchMailId(2)}&title=Review`,
  ],
  [
    "a member fragment instead of a stored batch",
    `/mail/drafts/batch?title=Review#mailBatchIds=2,${batchMailId(1)},${batchMailId(2)}`,
  ],
] as const;

test.each(invalidPaths)(
  "A batch link with %s is rejected as a whole and exposes no mail actions",
  async (_description, path) => {
    const mailbox = installBatchMailApi(context, [
      [batchMailId(1), batchGmailDraft(1)],
      [batchMailId(2), batchOutlookDraft(2)],
    ]);
    const stored = installBatchRefApi(
      context,
      [[STORED_BATCH_ID, { mailDraftIds: [batchMailId(1)], title: "Review" }]],
      mailbox.drafts,
    );

    await setupPage({
      context,
      path,
      host: "app.okou.ai",
      ...batchMailPageFixture(),
    });

    await expect(screen.findByText(UNAVAILABLE)).resolves.toBeInTheDocument();
    expect(screen.queryByTestId("mail-draft-batch-panel")).toBeNull();
    expect(screen.queryByText("Proposal 1")).toBeNull();
    expect(screen.queryByText("Proposal 2")).toBeNull();
    expect(mailButton("Send")).toBeNull();
    expect(mailButton(/^Send \d+ emails?$/u)).toBeNull();
    expect(stored.reads).toStrictEqual([]);
    expect(mailbox.sends).toStrictEqual([]);
    expect(mailbox.discards).toStrictEqual([]);
  },
);

test("A customer can review a standalone batch URL", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);

  await setupPage({
    context,
    path: batchMailPath(context, [id], "Private review"),
    host: "app.okou.ai",
    ...batchMailPageFixture("customer-mail-user", "org_customer"),
  });

  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  expect(panel).toHaveAccessibleName("Private review");
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
});

test("Select all ready excludes sent, pending, inaccessible, deleted, recipient-less and detail-less rows while filters preserve their status", async () => {
  const ids = Array.from({ length: 9 }, (_, index) => {
    return batchMailId(index + 1);
  });
  const mailbox = installBatchMailApi(context, [
    [ids[0]!, batchGmailDraft(1)],
    [ids[1]!, batchOutlookDraft(2)],
    // Member 3 is unavailable, not an excuse to drop all other members.
    [ids[3]!, batchGmailDraft(4, { to: [], cc: [], bcc: [] })],
    [
      ids[4]!,
      batchGmailDraft(5, {
        accessStatus: "reconnect",
        reconnectConnectionId: batchMailId(105),
      }),
    ],
    [ids[5]!, batchGmailDraft(6, { detailAvailable: false })],
    [
      ids[6]!,
      batchGmailDraft(7, { status: "sent", sentAt: MAIL_BATCH_TIMESTAMP }),
    ],
    [ids[7]!, batchGmailDraft(8, { status: "deleted" })],
    [ids[8]!, batchOutlookDraft(9, { status: "sending" })],
  ]);
  const panel = await openPage(batchMailPath(context, ids, "Readiness review"));
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  expect(renderedIds(panel)).toStrictEqual(ids);
  await expect(
    within(batchRow(panel, ids[2]!)).findByText(UNAVAILABLE),
  ).resolves.toBeInTheDocument();
  for (const number of [3, 4, 5, 6, 7, 8, 9]) {
    expectSelectionBlocked(
      batchRow(panel, batchMailId(number)),
      `Proposal ${String(number)}`,
    );
  }

  const selectAll = within(panel).getByRole("checkbox", {
    name: "Select all ready emails",
  });
  expect(selectAll).toBeChecked();
  await expect(
    findBatchSendButton(panel, "Send 2 emails"),
  ).resolves.toBeEnabled();
  expect(
    within(batchRow(panel, ids[0]!)).getByRole("checkbox", {
      name: "Select Proposal 1",
    }),
  ).toBeChecked();
  expect(
    within(batchRow(panel, ids[1]!)).getByRole("checkbox", {
      name: "Select Proposal 2",
    }),
  ).toBeChecked();

  click(selectAll);

  await expect(findBatchSendButton(panel, "Send")).resolves.toBeDisabled();
  expect(
    within(batchRow(panel, ids[0]!)).getByRole("checkbox", {
      name: "Select Proposal 1",
    }),
  ).not.toBeChecked();
  expect(
    within(batchRow(panel, ids[1]!)).getByRole("checkbox", {
      name: "Select Proposal 2",
    }),
  ).not.toBeChecked();
  expect(mailbox.sends).toStrictEqual([]);
  click(selectAll);

  await findBatchSendButton(panel, "Send 2 emails");
  expect(
    within(batchRow(panel, ids[0]!)).getByRole("checkbox", {
      name: "Select Proposal 1",
    }),
  ).toBeChecked();
  expect(
    within(batchRow(panel, ids[1]!)).getByRole("checkbox", {
      name: "Select Proposal 2",
    }),
  ).toBeChecked();
  click(await findBatchSendButton(panel, "Send 2 emails"));
  const dialog = await screen.findByRole("dialog", { name: "Send 2 emails?" });
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Cancel", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });

  click(await findMailButton("Sent", panel));

  await within(panel).findByText("Proposal 7");
  expect(renderedIds(panel)).toStrictEqual([ids[6]]);
  expectSelectionBlocked(batchRow(panel, ids[6]!), "Proposal 7");
  // Filtering does not drop the two globally-selected ready members.
  const filteredSend = await findBatchSendButton(panel, "Send 2 emails");
  expect(filteredSend).toBeEnabled();
  click(filteredSend);
  const filteredDialog = await screen.findByRole("dialog", {
    name: "Send 2 emails?",
  });
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Cancel", filteredDialog));
  await waitFor(() => {
    expect(filteredDialog).not.toBeInTheDocument();
  });
  click(await findMailButton("All", panel));

  await within(panel).findByText("Proposal 1");
  expect(renderedIds(panel)).toStrictEqual(ids);
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
});

test("Expand all opens ready emails independently and a pending row can be collapsed before its body arrives", async () => {
  const { ids, mailbox } = installReadyBatch(2);
  const slow = ids[0]!;
  const release = context.mocks.deferred<void>();
  context.mocks.api(mailContract.getDraft, async ({ params, respond }) => {
    const id = params.mailDraftId;
    if (id === slow) {
      await release.promise;
    }
    return respond(200, mailResponse(id, mailbox.drafts.get(id)!));
  });
  const panel = await openPage(batchMailPath(context, ids), true);
  await within(panel).findByText("Proposal 2");
  const first = batchRow(panel, slow);
  const second = batchRow(panel, ids[1]!);
  const user = userEvent.setup();
  try {
    click(await findMailButton("Expand all", panel));
    await within(second).findByText("Message contents 2");
    const pending = await findMailButton(/^Collapse /u, first);
    expect(pending).toHaveAttribute("aria-busy", "true");
    expect(pending).toHaveAttribute("aria-expanded", "false");
    pending.focus();
    await user.keyboard("{Enter}");
    const collapsed = await findMailButton(/^Expand /u, first);
    expect(collapsed).toHaveFocus();
    expect(collapsed).not.toHaveAttribute("aria-busy");
  } finally {
    release.resolve();
  }
  click(await findMailButton(/^Collapse /u, second));
  await waitFor(() => {
    expect(within(second).queryByText("Message contents 2")).toBeNull();
  });
  expect(mailButton(/^Expand /u, first)).toHaveAttribute(
    "aria-expanded",
    "false",
  );
  click(await findMailButton("Expand all", panel));
  await within(first).findByText("Message contents 1");
  await within(second).findByText("Message contents 2");
  expect(mailButton(/^Collapse /u, second)).toHaveAttribute(
    "aria-expanded",
    "true",
  );
});

test("A failed read and a Gmail access prompt both open in a batch", async () => {
  const { ids } = installReadyBatch(2);
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    if (params.mailDraftId === ids[0]) {
      return respond(409, {
        error: {
          code: "GMAIL_DRAFT_READ_TIMEOUT",
          message: "Gmail took too long to respond.",
        },
      });
    }
    return respond(
      200,
      mailResponse(
        params.mailDraftId,
        batchGmailDraft(2, {
          gmailReview: "approval",
          detailAvailable: false,
          body: "",
        }),
      ),
    );
  });
  const panel = await openPage(batchMailPath(context, ids), true);
  click(await findMailButton("Expand all", panel));
  await within(panel).findByText("Unable to load emails");
  await expect(findMailButton("Review access", panel)).resolves.toBeEnabled();
});

test("Per-row Send and Discard both require human confirmation; opening and cancelling do not mutate mail", async () => {
  const id = batchMailId(1);
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  const panel = await openPage(
    batchMailPath(context, [id], "Individual review"),
  );
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  const row = batchRow(panel, id);

  click(await findMailButton("Expand reviewer@example.com · Proposal 1", row));

  await within(row).findByText("Message contents 1");
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
  click(await findMailButton("Send", row));
  const send = await screen.findByRole("dialog", { name: "Send 1 email?" });
  expect(
    within(send).getByText("To: reviewer@example.com"),
  ).toBeInTheDocument();
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Cancel", send));
  await waitFor(() => {
    expect(send).not.toBeInTheDocument();
  });

  click(await findMailButton("Discard", row));

  const discard = await screen.findByRole("dialog");
  expect(mailbox.discards).toStrictEqual([]);
  click(await findMailButton("Cancel", discard));
  await waitFor(() => {
    expect(discard).not.toBeInTheDocument();
  });
  expect(within(row).getByText("Message contents 1")).toBeInTheDocument();
  expect(mailbox.sends).toStrictEqual([]);
  expect(mailbox.discards).toStrictEqual([]);
});

test("a blocked Trash review locks only that batch row until a fresh read", async () => {
  const id = batchMailId(1);
  const other = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [id, batchGmailDraft(1, { gmailReview: "ready" })],
    [other, batchGmailDraft(2)],
  ]);
  context.mocks.api(mailContract.trashReviewedDraft, ({ respond }) => {
    return respond(400, {
      error: { code: "GMAIL_REVIEW_STALE", message: "Review expired" },
    });
  });
  const panel = await openPage(batchMailPath(context, [id, other]));
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  const row = batchRow(panel, id);
  click(await findMailButton("Expand reviewer@example.com · Proposal 1", row));
  click(await findMailButton("Move to Trash", row));
  click(
    await findMailButton("Move to Trash", await screen.findByRole("dialog")),
  );

  const refresh = await findMailButton("Refresh draft", row);
  expectSelectionBlocked(row, "Proposal 1");
  expect(
    within(batchRow(panel, other)).getByRole("checkbox"),
  ).not.toHaveAttribute("aria-disabled", "true");
  mailbox.drafts.set(
    id,
    batchGmailDraft(1, {
      gmailReview: "ready",
      gmailMessageId: "new-revision",
      body: "Revised proposal",
    }),
  );
  click(refresh);
  await within(row).findByText("Revised proposal");
  expect(within(row).getByRole("checkbox")).not.toHaveAttribute(
    "aria-disabled",
    "true",
  );
});

test("A confirmed per-row Discard keeps naming the email it removed", async () => {
  const discardedId = batchMailId(1);
  const keptId = batchMailId(2);
  const mailbox = installBatchMailApi(context, [
    [discardedId, batchGmailDraft(1, { to: ["ana@example.com"] })],
    [keptId, batchGmailDraft(2)],
  ]);
  const panel = await openPage(
    batchMailPath(context, [discardedId, keptId], "Discard review"),
  );
  await within(panel).findByRole("checkbox", { name: "Select Proposal 1" });
  const row = batchRow(panel, discardedId);
  click(await findMailButton("Expand ana@example.com · Proposal 1", row));
  click(await findMailButton("Discard", row));
  const confirmation = await screen.findByRole("dialog", {
    name: "Discard this draft?",
  });
  expect(mailbox.discards).toStrictEqual([]);
  click(await findMailButton("Discard", confirmation));

  await findBatchStatus(panel, discardedId, "Discarded");
  expect(mailbox.discards).toStrictEqual([discardedId]);
  const discarded = batchRow(panel, discardedId);
  expect(
    mailButton("Expand ana@example.com · Proposal 1", discarded),
  ).toBeDisabled();
  expect(within(discarded).queryByText("(No subject)")).not.toBeInTheDocument();
  expect(mailbox.sends).toStrictEqual([]);
});

test("A known 400 failure can be retried only after another human confirmation while a 200 sending result remains blocked", async () => {
  const sentId = batchMailId(1);
  const failedId = batchMailId(2);
  const unknownId = batchMailId(3);
  const mailbox = installBatchMailApi(context, [
    [sentId, batchGmailDraft(1)],
    [failedId, batchGmailDraft(2)],
    [unknownId, batchOutlookDraft(3)],
  ]);
  let rejectFailed = true;
  context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
    const results = body.mailDraftIds.map((id) => {
      mailbox.sends.push(id);
      if (id === failedId && rejectFailed) {
        return {
          mailDraftId: id,
          outcome: "failed" as const,
          message: "Provider rejected this send",
        };
      }
      const current = mailbox.drafts.get(id);
      if (!current) {
        throw new Error("Expected a reviewed draft");
      }
      const draft: MailDraft = {
        ...current,
        status: id === unknownId ? "sending" : "sent",
        ...(id === unknownId ? {} : { sentAt: MAIL_BATCH_TIMESTAMP }),
      };
      mailbox.drafts.set(id, draft);
      return {
        mailDraftId: id,
        outcome: id === unknownId ? ("sending" as const) : ("sent" as const),
        mailDraft: draft,
      };
    });
    return respond(200, { results });
  });
  const panel = await openPage(
    batchMailPath(context, [sentId, failedId, unknownId], "Partial outcomes"),
  );
  await within(panel).findByRole("checkbox", { name: "Select Proposal 3" });

  click(await findBatchSendButton(panel, "Send 3 emails"));
  const firstConfirmation = await screen.findByRole("dialog", {
    name: "Send 3 emails?",
  });
  expect(mailbox.sends).toStrictEqual([]);
  click(await findMailButton("Send", firstConfirmation));

  await findBatchStatus(panel, unknownId, "Outcome unknown");
  await waitFor(() => {
    expect(firstConfirmation).not.toBeInTheDocument();
  });
  let failed = batchRow(panel, failedId);
  let unknown = batchRow(panel, unknownId);
  expect(within(batchRow(panel, sentId)).getByRole("status")).toHaveTextContent(
    "Sent",
  );
  expect(within(failed).getByRole("status")).toHaveTextContent("Failed");
  expect(
    within(failed).getByRole("checkbox", { name: "Select Proposal 2" }),
  ).toBeEnabled();
  expectSelectionBlocked(unknown, "Proposal 3");
  expect(mailbox.sends).toStrictEqual([sentId, failedId, unknownId]);

  // The first body read now happens on expansion.
  expect(mailbox.reads).toStrictEqual([]);
  click(
    await findMailButton("Expand partner@example.com · Proposal 3", unknown),
  );
  await within(panel).findByText("Message contents 3");
  expect(mailbox.reads).toStrictEqual([unknownId]);

  // Even readback saying draft is not proof that Outlook did not send it.
  mailbox.drafts.set(
    unknownId,
    batchOutlookDraft(3, { body: "Readback still reports a draft" }),
  );
  click(await findMailButton("Refresh status", unknown));
  await within(panel).findByText("Readback still reports a draft");
  expect(mailbox.reads).toStrictEqual([unknownId, unknownId]);
  unknown = batchRow(panel, unknownId);
  failed = batchRow(panel, failedId);
  expect(within(unknown).getByRole("status")).toHaveTextContent(
    "Outcome unknown",
  );
  expectSelectionBlocked(unknown, "Proposal 3");
  expectMailActionBlocked("Send", unknown);
  expect(mailbox.sends).toStrictEqual([sentId, failedId, unknownId]);

  rejectFailed = false;
  const failedSelection = within(failed).getByRole("checkbox", {
    name: "Select Proposal 2",
  });
  if (
    failedSelection.getAttribute("aria-checked") !== "true" &&
    !(failedSelection instanceof HTMLInputElement && failedSelection.checked)
  ) {
    click(failedSelection);
  }
  click(await findBatchSendButton(panel, "Send 1 email"));

  const retry = await screen.findByRole("dialog", { name: "Send 1 email?" });
  expect(mailbox.sends).toStrictEqual([sentId, failedId, unknownId]);
  click(await findMailButton("Send", retry));

  await findBatchStatus(panel, failedId, "Sent");
  expect(
    within(batchRow(panel, unknownId)).getByRole("status"),
  ).toHaveTextContent("Outcome unknown");
  expect(mailbox.sends).toStrictEqual([sentId, failedId, unknownId, failedId]);
});
