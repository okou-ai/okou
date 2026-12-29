import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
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
  batchMailPageFixture,
  batchMailPath,
  batchMailRefUrl,
  batchMailUrl,
  batchOutlookDraft,
  batchRow,
  expectSelectionBlocked,
  findBatchSendButton,
  findBatchStatus,
  findMailButton,
  installBatchMailApi,
  installBatchRefApi,
  MAIL_BATCH_OWNER_ID,
  MAIL_BATCH_STAFF_ORG_ID,
  MAIL_BATCH_TIMESTAMP,
  singleMailUrl,
} from "./mail-batch-test-helpers.ts";
import {
  closeBatch,
  notifyDraftChanged,
  openBatch,
} from "./chat-mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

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

test.each([{ status: 200 }, { status: 404 }] as const)(
  "Switching back revalidates the batch card from the loading placeholder ($status)",
  async ({ status }) => {
    const id = batchMailId(1);
    const batchId = "b0000000-0000-4000-a000-000000000001";
    const url = batchMailRefUrl(batchId);
    const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
    installBatchRefApi(context, [
      [batchId, { mailDraftIds: [id], title: "Partner outreach" }],
    ]);
    const refresh = context.mocks.deferred<void>();
    let revisiting = false;
    context.mocks.api(mailContract.getBatch, async ({ respond }) => {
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
        events: completedConversation(url),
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
      expect(card).toBeDisabled();
      expect(
        within(card).getByTestId("mail-draft-batch-card-loading"),
      ).toBeInTheDocument();
      expect(screen.queryByText("Partner outreach")).not.toBeInTheDocument();
      expect(screen.queryByText(url)).not.toBeInTheDocument();
      expect(mailbox.reads).toStrictEqual([]);
      expect(mailbox.reviews).toStrictEqual([]);
      refresh.resolve();
      const result =
        status === 200
          ? within(card).findByText("Sent")
          : screen.findByText(url);
      expect(frame).toContainElement(await result);
      expect(frame).toBeInTheDocument();
      if (status === 200) {
        click(card);
      }
      await waitFor(() => {
        expect(
          screen
            .queryByTestId("mail-draft-batch-panel")
            ?.getAttribute("aria-label"),
        ).toBe(status === 200 ? "Partner outreach" : undefined);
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

test("a draft notice refreshes a batch card after an unsuccessful summary read", async () => {
  const id = batchMailId(1);
  const url = batchMailUrl(context, [id], "Partner outreach");
  const mailbox = installBatchMailApi(context, [[id, batchGmailDraft(1)]]);
  let available = false;
  context.mocks.api(mailContract.getBatch, ({ respond }) => {
    if (!available) {
      return respond(503, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Batch unavailable" },
      });
    }
    return respond(200, {
      title: "Restored review",
      drafts: [{ mailDraftId: id, provider: "gmail", status: "draft" }],
    });
  });
  installCapabilityChat({ events: completedConversation(url) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await readyChat();
  await screen.findByText("Batch unavailable");
  available = true;
  notifyDraftChanged(context, id);
  await expect(
    screen.findByText("Restored review"),
  ).resolves.toBeInTheDocument();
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

test("A late batch preview from a disposed app cannot replace the next session's card", async () => {
  const member = batchMailId(1);
  const url = batchMailUrl(context, [member]);
  const app = createTestRuntime(context);
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  context.mocks.api(mailContract.getBatch, async ({ respond }) => {
    started.resolve();
    await release.promise;
    delivered.resolve();
    return respond(200, {
      title: "Previous account",
      drafts: [{ mailDraftId: member, provider: "gmail", status: "draft" }],
    });
  });
  createChatCapabilityHelpers(app).installCapabilityChat({
    events: completedConversation(url),
  });
  await setupPage({
    context: app,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  await started.promise;
  await expect(findMailButton("Review batch emails")).resolves.toHaveAttribute(
    "aria-busy",
    "true",
  );
  app.dispose();
  cleanup();
  context.mocks.api(mailContract.getBatch, ({ respond }) => {
    return respond(200, {
      title: "Current account",
      drafts: [{ mailDraftId: member, provider: "gmail", status: "sent" }],
    });
  });
  installCapabilityChat({ events: completedConversation(url) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    ...batchMailPageFixture(),
  });
  const current = await screen.findByText("Current account");
  release.resolve();
  await delivered.promise;
  await within(await findMailButton("Review batch emails")).findByText("Sent");
  expect(current).toBeInTheDocument();
  expect(screen.queryByText("Previous account")).toBeNull();
});

test("Switching batches ignores the previous panel read while the chat stays open", async () => {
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
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const returned = context.mocks.deferred<void>();
  const firstBatch = new URL(firstUrl).searchParams.get("batch");
  context.mocks.api(mailContract.getBatch, async ({ params, respond }) => {
    if (params.batchId === firstBatch) {
      started.resolve();
      await release.promise;
      returned.resolve();
      return respond(200, {
        title: "First review",
        drafts: [{ mailDraftId: first, provider: "gmail", status: "draft" }],
      });
    }
    return respond(200, {
      title: "Second review",
      drafts: [{ mailDraftId: second, provider: "gmail", status: "draft" }],
    });
  });
  click(firstCard);
  await started.promise;
  click(secondCard);
  const panel = await screen.findByTestId("mail-draft-batch-panel");
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  release.resolve();
  await returned.promise;
  await within(panel).findByRole("checkbox", { name: "Select Proposal 2" });
  expect(panel).toHaveAccessibleName("Second review");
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
    notifyDraftChanged(context, id);
    await within(card).findByText("Sent");
    await findBatchStatus(
      await screen.findByTestId("mail-draft-batch-panel"),
      id,
      "Sent",
    );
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
