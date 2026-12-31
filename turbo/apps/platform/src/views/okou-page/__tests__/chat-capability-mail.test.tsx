import {
  confirmMailAction,
  action,
  closeMail,
  createChatCapabilityMailHelpers,
  gmailDraft,
  labelledButton,
  mailCard,
  mailUrl,
  openMail,
  TIMESTAMP,
} from "./chat-capability-mail-test-helpers.ts";
import { serveArtifactDirectory } from "../../../mocks/artifact-snapshot.ts";
import { artifactSummary } from "./chat-navigation-artifact-test-helpers.ts";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { mockOAuthCompletions } from "./connector-page-test-helpers.ts";
import {
  browserAuthMethod,
  catalogConnector,
} from "./chat-capability-connector-test-helpers.ts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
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
  SECOND_CAPABILITY_RUN_ID,
} from "./chat-capability-test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  promptEvent,
  queryButton,
} from "./chat-run-test-fixtures.ts";
import { findNamedMenuItem } from "./chat-attachment-test-helpers.ts";
import { batchOutlookDraft, mailResponse } from "./mail-batch-test-helpers.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const { mockMailDrafts } = createChatCapabilityMailHelpers(context);

const PRIVATE_TOKEN = "private-token-5f2a91";

/** Attachment bytes as the API streams them for each Gmail part. */
function mockAttachments(parts: Record<string, BlobPart>): void {
  context.mocks.http.get(
    /\/api\/mail\/drafts\/[^/]+\/attachments\/[^/]+$/u,
    ({ request }) => {
      const partId = new URL(request.url).pathname.split("/").at(-1) ?? "";
      return new HttpResponse(new Blob([parts[partId] ?? ""]), {
        headers: { "Content-Type": "application/octet-stream" },
      });
    },
  );
}

test("A delivery failure updates the single email chat card and its details", async () => {
  const id = "a0000000-0000-4000-a000-000000000720";
  const draft = gmailDraft({
    status: "sent",
    subject: "Delivery review",
    bounces: [],
  });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const card = await screen.findByTestId("mail-draft-card-shell");
  await within(card).findByText("Sent");

  drafts.set(id, {
    ...draft,
    bounces: [
      {
        recipient: "reviewer@example.com",
        reason: "address_not_found",
        bouncedAt: TIMESTAMP,
      },
    ],
  });
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );

  await expect(within(card).findByText("Bounced")).resolves.toBeInTheDocument();
  const details = await openMail("Open sent email: Delivery review");
  await within(details).findByText("Bounced");
  expect(
    within(details).getByText("reviewer@example.com · Address not found"),
  ).toBeInTheDocument();
});

test("the Gmail sidebar keeps files on the original when a reply is sent and reopened", async () => {
  const originalId = crypto.randomUUID();
  const replyId = crypto.randomUUID();
  const original = gmailDraft({
    gmailReview: "ready",
    gmailAttachmentMetadata: [
      { filename: "plan.pdf" },
      { filename: "budget.csv" },
    ],
    subject: "Budget",
    body: "Please review the attached files.",
    status: "sent",
    sentGmailMessageId: "sent-original",
  });
  const reply = {
    gmailDraftId: "draft-reply",
    gmailMessageId: "message-reply",
    gmailReview: "ready" as const,
    gmailAttachmentMetadata: [],
    subject: "Re: Budget",
    body: "Approved, thank you.",
  };
  const drafts = new Map([
    [originalId, original],
    [replyId, gmailDraft(reply)],
  ]);
  mockMailDrafts(drafts);
  context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
    const sent = gmailDraft({
      ...reply,
      status: "sent",
      sentGmailMessageId: "sent-reply",
      sentAt: TIMESTAMP,
    });
    drafts.set(replyId, sent);
    return respond(200, {
      mailDraftId: replyId,
      mailDraftUrl: mailUrl(context, replyId),
      mailDraft: sent,
    });
  });
  installCapabilityChat({
    events: completedConversation(
      mailUrl(context, originalId) + "\n\n" + mailUrl(context, replyId),
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const panel = await openMail("Open draft email: Re: Budget");
  await within(panel).findByText("Approved, thank you.");
  click(action("Send", panel));
  await confirmMailAction();
  await within(panel).findByText("Sent");
  expect(within(panel).queryByText("Load attachments")).not.toBeInTheDocument();
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${replyId}`,
  );
  await closeMail(panel);

  const source = await openMail("Open sent email: Budget");
  await within(source).findByText("plan.pdf");
  expect(action("budget.csv", source)).toBeEnabled();
  await closeMail(source);
  const reopened = await openMail("Open sent email: Re: Budget");
  await within(reopened).findByText("Approved, thank you.");
  expect(
    within(reopened).queryByText("Load attachments"),
  ).not.toBeInTheDocument();
  expect(within(reopened).queryByText("plan.pdf")).not.toBeInTheDocument();
});

test("closing the mail sidebar cancels a pending Gmail attachment connection", async () => {
  const id = crypto.randomUUID();
  const draft = gmailDraft({ gmailReview: "ready", subject: "Budget" });
  mockMailDrafts(new Map([[id, draft]]));
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  context.mocks.browser.open(popup);
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, {
      connector: catalogConnector({
        slug: "gmail",
        label: "Gmail",
        method: browserAuthMethod(),
      }),
    });
  });
  const authorizationUrl = "https://provider.example.org/oauth/gmail";
  const oauthAttemptId = crypto.randomUUID();
  const completions = mockOAuthCompletions(context);
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    return respond(200, { authorizationUrl, oauthAttemptId });
  });
  const requests: unknown[] = [];
  context.mocks.api(
    mailContract.listReviewedGmailAttachments,
    ({ respond, body }) => {
      requests.push(body);
      return respond(409, {
        error: { code: "CONFLICT", message: "Connect Gmail" },
        connection: { account: { intent: "add" }, email: "sender@example.com" },
      });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const details = await openMail("Open draft email: Budget");
  click(await findButton("Load attachments"));
  const authorize = await findButton("Allow and continue");
  expect(
    within(details).getByText(
      "I can’t see which files are attached to this email yet. Can I check Gmail for you?",
    ),
  ).toBeInTheDocument();
  expect(
    within(details).getByText(
      "sender@example.com will stay connected to Okou after you allow access.",
    ),
  ).toBeInTheDocument();
  click(authorize);
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(action("Allow and continue", details)).toHaveAttribute(
    "aria-busy",
    "true",
  );
  expect(
    within(details).getByText(/sender@example\.com will stay connected/u),
  ).toBeInTheDocument();
  await closeMail(details);
  expect(popup.closed).toBeTruthy();
  completions.set(oauthAttemptId, crypto.randomUUID());
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "gmail" });
  const panel = await openMail("Open draft email: Budget");
  await within(panel).findByText("Load attachments");
  expect(requests).toStrictEqual([{ messageId: "message-1" }]);
});

test("Switching drafts ignores a late attachment read and opens the new draft’s same-named file", async () => {
  const first = crypto.randomUUID();
  const second = crypto.randomUUID();
  const file = { filename: "notes.txt", partId: "2" };
  const drafts = new Map<string, MailDraft>();
  for (const [id, subject] of [
    [first, "Planning"],
    [second, "Results"],
  ] as const) {
    drafts.set(
      id,
      gmailDraft({
        subject,
        gmailDraftId: id,
        gmailMessageId: "message-" + subject,
        gmailReview: "ready",
        gmailAttachmentMetadata: [file],
      }),
    );
  }
  mockMailDrafts(drafts);
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.http.post(
    /\/gmail-attachments\/content$/u,
    async ({ request }) => {
      const old = new URL(request.url).pathname.includes(first);
      if (old) {
        started.resolve();
        await release.promise;
      }
      return new HttpResponse(
        new Blob([old ? "Old project notes" : "Final results"]),
        { headers: { "Content-Type": "application/octet-stream" } },
      );
    },
  );
  installCapabilityChat({
    events: completedConversation(
      `${mailUrl(context, first)}\n\n${mailUrl(context, second)}`,
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const planning = await openMail("Open draft email: Planning");
  click(await within(planning).findByText(file.filename));
  await started.promise;
  try {
    expect(action(file.filename, planning)).toHaveAttribute(
      "aria-busy",
      "true",
    );
    await openMail("Open draft email: Results");
    await screen.findByRole("heading", { name: "Results" });
    const results = screen.getByTestId("mail-draft-sidebar");
    click(await within(results).findByText(file.filename));
    click(await findPreview(results, "Open text preview for notes.txt"));
  } finally {
    release.resolve();
  }
  const dialog = await screen.findByRole("dialog", {
    name: "notes.txt preview",
  });
  await expect(
    within(dialog).findByText("Final results"),
  ).resolves.toBeInTheDocument();
  expect(within(dialog).queryByText("Old project notes")).toBeNull();
});

test("Closing a mail detail discards its late MIME preview while the chat card remains", async () => {
  const id = crypto.randomUUID();
  const draft = gmailDraft({
    subject: "Statement",
    attachments: [
      {
        filename: "statement.pdf",
        contentType: "application/pdf",
        size: 12,
        partId: "3",
      },
    ],
  });
  mockMailDrafts(new Map([[id, draft]]));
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
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const details = await openMail("Open draft email: Statement");
  await started.promise;
  await closeMail(details);
  expect(mailCard("Open draft email: Statement")).toBeInTheDocument();
  const reopened = await openMail("Open draft email: Statement");
  await findPreview(reopened, "Open pdf preview for statement.pdf");
});

test("Open a trusted email card with safe, complete details", async () => {
  const id = "a0000000-0000-4000-a000-000000000721";
  mockMailDrafts(
    new Map([
      [
        id,
        gmailDraft({
          status: "sent",
          gmailThreadId: "thread-quarterly",
          sentGmailMessageId: "sent-quarterly",
          sentAt: TIMESTAMP,
          fromName: "Sam Sender",
          to: ["reviewer@example.com"],
          cc: ["finance@example.com"],
          bcc: ["audit@example.com"],
          subject: "Quarterly launch",
          body: "Hello team",
          bodyHtml: [
            "<p>Hello <strong>team</strong></p>",
            '<img src="cid:logo@okou" alt="Okou logo">',
            '<img src="https://images.example.com/chart.png" alt="Launch chart">',
            `<script>window.__mailScriptRan = "${PRIVATE_TOKEN}"</script>`,
            `<iframe srcdoc="${PRIVATE_TOKEN}"></iframe>`,
            `<input value="${PRIVATE_TOKEN}">`,
            '<a href="javascript:alert(1)">Run setup</a>',
            `<img src="x" alt="Tracker" onerror="window.__mailScriptRan='${PRIVATE_TOKEN}'">`,
          ].join(""),
          inlineImages: [
            { contentId: "logo@okou", partId: "4", alt: "Okou logo" },
          ],
          attachments: [
            {
              filename: "plan.pdf",
              contentType: "application/pdf",
              size: 1200,
              partId: "2",
            },
            {
              filename: "notes.txt",
              contentType: "text/plain",
              size: 21,
              partId: "3",
            },
          ],
        }),
      ],
    ]),
  );
  mockAttachments({
    "2": "%PDF-1.4 launch plan",
    "3": "Launch notes for Q3",
    "4": new Uint8Array([137, 80, 78, 71]),
  });
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();

  const details = await openMail("Open sent email: Quarterly launch");

  await expect(
    within(details).findByRole("heading", { name: "Quarterly launch" }),
  ).resolves.toBeInTheDocument();
  for (const text of [
    "Sam Sender",
    "sender@example.com",
    "to reviewer@example.com",
    "cc finance@example.com",
    "bcc audit@example.com",
  ]) {
    expect(within(details).getByText(text)).toBeInTheDocument();
  }
  expect(within(details).getByText("team").closest("strong")).not.toBeNull();
  const logo = await within(details).findByRole("img", { name: "Okou logo" });
  const logoUrl = logo.getAttribute("src");
  expect(logoUrl).toMatch(/^blob:/u);
  expect(
    within(details).getByRole("img", { name: "Launch chart" }),
  ).toHaveAttribute("referrerpolicy", "no-referrer");
  expect(
    queryAllByRoleFast("link", details).find((link) => {
      return link.textContent?.trim() === "Open in Gmail";
    }),
  ).toHaveAttribute("href", expect.stringContaining("#all/thread-quarterly"));
  expect(within(details).getByText("Run setup")).not.toHaveAttribute("href");
  expect(within(details).queryByRole("img", { name: "Tracker" })).toBeNull();
  expect(details.querySelector("script, iframe, input")).toBeNull();
  expect(document.body).not.toHaveTextContent(PRIVATE_TOKEN);
  expect(Reflect.get(window, "__mailScriptRan")).toBeUndefined();

  click(await findPreview(details, "Open pdf preview for plan.pdf"));

  const pdf = await screen.findByRole("dialog", { name: "plan.pdf preview" });
  // The document frame loads the downloaded attachment, not a remote URL.
  expect(within(pdf).getByTitle("plan.pdf preview")).toHaveAttribute(
    "src",
    expect.stringMatching(/^blob:/u),
  );
  click(labelledButton("Close", pdf));
  await waitFor(() => {
    expect(pdf).not.toBeInTheDocument();
  });

  click(await findPreview(details, "Open text preview for notes.txt"));

  const text = await screen.findByRole("dialog", { name: "notes.txt preview" });
  await expect(
    within(text).findByText("Launch notes for Q3"),
  ).resolves.toBeInTheDocument();
  click(labelledButton("Close", text));
  await waitFor(() => {
    expect(text).not.toBeInTheDocument();
  });
  const revoke = vi.spyOn(URL, "revokeObjectURL");
  await closeMail(details);
  expect(revoke).toHaveBeenCalledWith(logoUrl);
});

async function findPreview(
  details: HTMLElement,
  label: string,
): Promise<HTMLElement> {
  return await waitFor(() => {
    const preview = queryAllByRoleFast("button", details).find((button) => {
      return button.getAttribute("aria-label") === label;
    });
    if (!preview) {
      throw new Error(`Expected ${label}`);
    }
    return preview;
  });
}

test("A draft opens over Artifacts without loading its source chat and closes in place", async () => {
  const id = "a0000000-0000-4000-a000-000000000741";
  const draft = gmailDraft({
    subject: "Status",
    body: "Ready for a final read",
  });
  mockMailDrafts(new Map([[id, draft]]));
  serveArtifactDirectory(context, [
    artifactSummary(crypto.randomUUID(), "file", "Keep this row"),
  ]);
  await setupPage({
    context,
    path: "/artifacts?pnl_type=mail&pnl_mailId=" + id,
    host: "app.okou.ai",
  });
  const panel = await screen.findByTestId("mail-draft-sidebar");
  await within(panel).findByText(draft.body);
  const row = await screen.findByText("Keep this row");
  await closeMail(panel);
  expect(row).toBeInTheDocument();
  expect(location.pathname + location.search).toBe("/artifacts");
  window.history.back();
  await within(await screen.findByTestId("mail-draft-sidebar")).findByText(
    draft.body,
  );
  expect(row).toBeInTheDocument();
});

test("A mail detail deep link opens without the source card or a second chat", async () => {
  const id = "a0000000-0000-4000-a000-000000000741";
  const draft = gmailDraft({
    subject: "Independent review",
    body: "Ready for a final read",
  });
  mockMailDrafts(new Map([[id, draft]]));
  installCapabilityChat({
    events: completedConversation("Keep this chat open"),
  });
  const query = new URLSearchParams({
    pnl_type: "mail",
    pnl_mailId: id,
  });
  await setupPage({
    context,
    path: RUN_PATH + "?" + query.toString(),
    host: "app.okou.ai",
  });
  const panel = await screen.findByTestId("mail-draft-sidebar");
  await within(panel).findByText(draft.body);
  const message = await screen.findByText("Keep this chat open");
  await closeMail(panel);
  expect(message).toBeInTheDocument();
  expect(location.search).toBe("");
});

test("The card and the mail panel read independently and both receive credential notices", async () => {
  const id = "a0000000-0000-4000-a000-000000000741";
  let reads = 0;
  let draft = gmailDraft({
    subject: "Before opening",
    body: "Earlier version",
  });
  context.mocks.api(mailContract.getDraft, ({ respond }) => {
    reads++;
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: mailUrl(context, id),
      mailDraft: draft,
    });
  });
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  await waitFor(() => {
    expect(mailCard("Open draft email: Before opening")).toBeDefined();
  });
  draft = { ...draft, body: "Read on open" };
  const panel = await openMail("Open draft email: Before opening");
  await within(panel).findByText("Read on open");
  expect(reads).toBe(2);
  draft = { ...draft, subject: "After update", body: "Updated text" };
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  await within(panel).findByText("Updated text");
  await waitFor(() => {
    expect(mailCard("Open draft email: After update")).toBeDefined();
  });
  expect(reads).toBe(4);
  await closeMail(panel);
  draft = { ...draft, subject: "Card only", body: "Reopened text" };
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  await waitFor(() => {
    expect(mailCard("Open draft email: Card only")).toBeDefined();
  });
  expect(reads).toBe(5);
  const reopened = await openMail("Open draft email: Card only");
  await within(reopened).findByText("Reopened text");
  expect(reads).toBe(6);
});

test("A Gmail preview opened from an uppercase UUID link shows a confirmed revision during its run", async () => {
  const id = "a0000000-0000-4000-a000-000000000741";
  const otherId = "a0000000-0000-4000-a000-000000000742";
  const original = gmailDraft({
    subject: "Launch review",
    body: "Original proposal",
  });
  const other = gmailDraft({ subject: "Travel review" });
  const drafts = new Map([
    [id, original],
    [otherId, other],
  ]);
  mockMailDrafts(drafts);
  createChatRunFixtures(context).installRunChat({
    activeRunIds: [SECOND_CAPABILITY_RUN_ID],
    chatEvents: [
      ...completedConversation(
        `${mailUrl(context, id.toUpperCase())}\n\n${mailUrl(context, otherId)}`,
      ),
      promptEvent({
        id: "revise-launch",
        runId: SECOND_CAPABILITY_RUN_ID,
        seqId: 3,
        text: "Revise the launch proposal and keep researching.",
      }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const panel = await openMail("Open draft email: Launch review");
  await within(panel).findByText("Original proposal");
  expect(mailCard("Open draft email: Travel review")).toBeDefined();

  drafts.set(
    id,
    gmailDraft({
      subject: original.subject,
      gmailMessageId: "message-revised",
      body: "Revised proposal",
    }),
  );
  drafts.set(otherId, { ...other, subject: "Separate edit" });
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );

  await expect(
    within(panel).findByText("Revised proposal"),
  ).resolves.toBeInTheDocument();
  expect(mailCard("Open draft email: Travel review")).toBeDefined();
});

test("A Gmail draft opened from Manage emails refreshes before the next chat event", async () => {
  const id = "a0000000-0000-4000-a000-000000000743";
  const draft = gmailDraft({
    subject: "Shipping plan",
    body: "Deliver on Monday",
  });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  context.mocks.browser.matchMedia((query) => {
    return query.startsWith("(min-width:");
  });
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: [
        {
          mailDraftId: id,
          status: "draft",
          subject: draft.subject,
          from: draft.from,
          createdAt: draft.createdAt,
        },
      ],
    });
  });
  createChatRunFixtures(context).installRunChat({
    activeRunIds: [SECOND_CAPABILITY_RUN_ID],
    chatEvents: [
      promptEvent({
        id: "shipping-update",
        runId: SECOND_CAPABILITY_RUN_ID,
        seqId: 1,
        text: "Revise the shipping dates.",
      }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText("Revise the shipping dates.");
  click(await findButton("More actions"));
  const menu = await screen.findByRole("menu");
  click(await findNamedMenuItem("Manage emails", menu));
  const list = await screen.findByRole("complementary", { name: "Emails" });
  click(await within(list).findByText(draft.subject));
  const panel = await screen.findByTestId("mail-draft-sidebar");
  await within(panel).findByText(draft.body);

  drafts.set(id, { ...draft, body: "Deliver on Tuesday" });
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  await expect(
    within(panel).findByText("Deliver on Tuesday"),
  ).resolves.toBeInTheDocument();
});

test("a confirmed draft stays locked when history reopens the panel before the provider replies", async () => {
  const id = "a0000000-0000-4000-a000-000000000733";
  const draft = gmailDraft({ subject: "Reopen before sending completes" });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  let sends = 0;
  context.mocks.api(mailContract.sendDraft, async ({ request, respond }) => {
    sends++;
    if (!started.settled()) {
      started.resolve(request.signal);
    }
    await release.promise;
    const sent = {
      ...draft,
      status: "sent",
      sentGmailMessageId: "sent-reopened",
      sentAt: TIMESTAMP,
    } as MailDraft;
    drafts.set(id, sent);
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: mailUrl(context, id),
      mailDraft: sent,
    });
  });
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const details = await openMail("Open draft email: " + draft.subject);
  await waitFor(() => {
    expect(action("Send", details)).toBeEnabled();
  });
  click(action("Send", details));
  await confirmMailAction();
  const request = await started.promise;
  try {
    window.history.back();
    await waitFor(() => {
      expect(details).not.toBeInTheDocument();
    });
    expect(request.aborted).toBeFalsy();
    window.history.forward();
    const reopened = await screen.findByTestId("mail-draft-sidebar");
    await waitFor(() => {
      expect(action("Delete", reopened)).toBeDisabled();
      expect(action("Send", reopened)).toBeDisabled();
    });
  } finally {
    release.resolve();
  }
  await screen.findByText("Email sent");
  expect(sends).toBe(1);
});

test("switching Outlook drafts hides the previous message and its actions until the new draft loads", async () => {
  const firstId = crypto.randomUUID();
  const secondId = crypto.randomUUID();
  const first = batchOutlookDraft(1);
  const second = batchOutlookDraft(2);
  const release = context.mocks.deferred<void>();
  let delayDetails = false;
  context.mocks.api(mailContract.getDraft, async ({ params, respond }) => {
    const id = params.mailDraftId;
    if (id === secondId && delayDetails) {
      await release.promise;
    }
    return respond(200, mailResponse(id, id === firstId ? first : second));
  });
  installCapabilityChat({
    events: completedConversation(
      `${mailUrl(context, firstId)}\n\n${mailUrl(context, secondId)}`,
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const panel = await openMail("Open draft email: " + first.subject);
  await within(panel).findByText(first.body);
  expect(action("Delete", panel)).toBeEnabled();

  const next = await findButton("Open draft email: " + second.subject);
  delayDetails = true;
  click(next);
  try {
    const loading = await screen.findByRole("complementary", {
      name: "Loading email details",
    });
    expect(screen.queryByText(first.body)).toBeNull();
    expect(within(loading).queryByText("Delete")).toBeNull();
    expect(within(loading).queryByText("Send")).toBeNull();
  } finally {
    release.resolve();
  }
  const updated = await screen.findByTestId("mail-draft-sidebar");
  await within(updated).findByText(second.body);
  expect(action("Delete", updated)).toBeEnabled();
  expect(action("Send", updated)).toBeEnabled();
});

test("Send, revisit, and delete mail drafts from chat", async () => {
  const launchId = "a0000000-0000-4000-a000-000000000731";
  const vendorId = "a0000000-0000-4000-a000-000000000732";
  const drafts = new Map([
    [
      launchId,
      gmailDraft({
        gmailThreadId: "thread-launch",
        subject: "Launch approval",
        body: "Please approve the launch.",
      }),
    ],
    [
      vendorId,
      gmailDraft({
        gmailDraftId: "draft-2",
        gmailThreadId: "thread-vendor",
        gmailMessageId: "message-2",
        subject: "Vendor follow-up",
        body: "Checking in on the contract.",
      }),
    ],
  ]);
  mockMailDrafts(drafts);
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    const sent = {
      ...drafts.get(params.mailDraftId),
      status: "sent",
      sentGmailMessageId: "sent-launch",
      sentAt: TIMESTAMP,
    } as MailDraft;
    drafts.set(params.mailDraftId, sent);
    return respond(200, {
      mailDraftId: params.mailDraftId,
      mailDraftUrl: mailUrl(context, params.mailDraftId),
      mailDraft: sent,
    });
  });
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    drafts.delete(params.mailDraftId);
    return respond(204);
  });
  installCapabilityChat({
    events: completedConversation(
      `${mailUrl(context, launchId)}\n\n${mailUrl(context, vendorId)}`,
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const launch = await openMail("Open draft email: Launch approval");

  click(action("Send", launch));
  await confirmMailAction();

  await expect(screen.findByText("Email sent")).resolves.toBeInTheDocument();
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${launchId}`,
  );
  await waitFor(() => {
    expect(mailCard("Open sent email: Launch approval")).toBeDefined();
  });
  await closeMail(launch);

  const vendor = await openMail("Open draft email: Vendor follow-up");
  expect(within(vendor).getByText("Draft")).toBeInTheDocument();
  await closeMail(vendor);
  const revisited = await openMail("Open sent email: Launch approval");
  expect(within(revisited).getByText("Sent")).toBeInTheDocument();
  expect(
    queryAllByRoleFast("link", revisited).find((link) => {
      return link.textContent?.trim() === "Open in Gmail";
    }),
  ).toHaveAttribute("href", expect.stringContaining("#all/thread-launch"));
  await closeMail(revisited);
  const vendorAgain = await openMail("Open draft email: Vendor follow-up");

  click(action("Delete", vendorAgain));
  await confirmMailAction(false);

  await waitFor(() => {
    expect(vendorAgain).not.toBeInTheDocument();
  });
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${vendorId}`,
  );
  await waitFor(() => {
    expect(mailCard("Open draft email: Vendor follow-up")).toBeUndefined();
  });
  expect(mailCard("Open sent email: Launch approval")).toBeDefined();
});

test.each(["cc", "bcc"] as const)(
  "A %s-only single draft remains sendable",
  async (recipientType) => {
    const id = "a0000000-0000-4000-a000-000000000751";
    const draft = gmailDraft({
      to: [],
      cc: recipientType === "cc" ? ["reviewer@example.com"] : [],
      bcc: recipientType === "bcc" ? ["reviewer@example.com"] : [],
      subject: "Recipient-only review",
      body: "Please review this draft.",
    });
    const drafts = new Map([[id, draft]]);
    mockMailDrafts(drafts);
    context.mocks.api(mailContract.sendDraft, ({ respond }) => {
      const sent: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: TIMESTAMP,
      };
      drafts.set(id, sent);
      return respond(200, {
        mailDraftId: id,
        mailDraftUrl: mailUrl(context, id),
        mailDraft: sent,
      });
    });
    installCapabilityChat({
      events: completedConversation(mailUrl(context, id)),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
    });
    await readyChat();
    const panel = await openMail("Open draft email: Recipient-only review");
    const send = action("Send", panel);
    expect(send).toBeEnabled();
    click(send);
    await confirmMailAction();
    await expect(screen.findByText("Email sent")).resolves.toBeInTheDocument();
    context.mocks.ably.triggerOnChannel(
      "user-org:test-user-123:org_default",
      `mailDraftChanged:${id}`,
    );
    await waitFor(() => {
      expect(mailCard("Open sent email: Recipient-only review")).toBeDefined();
    });
  },
);

test("Inline, table, and nested mail links keep their labels and open email details", async () => {
  const id = (suffix: number): string => {
    return `a0000000-0000-4000-a000-0000000007${suffix}`;
  };
  const subjects = new Map([
    [id(41), "Launch approval"],
    [id(42), "Launch draft"],
    [id(43), "Vendor note"],
    [id(44), "Budget review"],
    [id(45), "List follow-up"],
    [id(46), "Quoted reply"],
    [id(47), "Bare link mail"],
    [id(48), "Chinese sentence mail"],
  ]);
  mockMailDrafts(
    new Map(
      [...subjects].map(([draftId, subject]) => {
        return [draftId, gmailDraft({ subject, body: `${subject} body` })];
      }),
    ),
  );
  installCapabilityChat({
    events: completedConversation(
      [
        mailUrl(context, id(41)),
        `Please review [the launch draft](${mailUrl(context, id(42))}) and **[the vendor note](${mailUrl(context, id(43))})**.`,
        "| Mail | Owner |\n| --- | --- |",
        `| [Budget mail](${mailUrl(context, id(44))}) | Finance |`,
        `- Follow up with [the list mail](${mailUrl(context, id(45))})`,
        `> Quoted: ${mailUrl(context, id(46))}`,
        `Bare: ${mailUrl(context, id(47))} done`,
        `请查看 ${mailUrl(context, id(48))}。然后确认内容。`,
        `\`${mailUrl(context, id(49))}\``,
        `[Untrusted mail](https://mail.example.org/mail/drafts/${id(50)})`,
      ]
        .join("\n\n")
        .replace("|\n\n|", "|\n|"),
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const transcript = await readyChat();
  await waitFor(() => {
    expect(mailCard("Open draft email: Launch approval")).toBeDefined();
  });
  const chatPath = location.pathname;
  // Table cells keep ordinary action links. Elsewhere the user's label
  // precedes a dedicated review and bare addresses are suppressed.
  expect(
    within(transcript).getByText("Budget mail").closest("a"),
  ).toHaveAttribute("href", mailUrl(context, id(44)));
  expect(
    within(transcript).getByText("the vendor note", { selector: "strong" }),
  ).toBeInTheDocument();
  expect(transcript).toHaveTextContent("the launch draft");
  expect(transcript).toHaveTextContent("the list mail");
  expect(transcript).toHaveTextContent("。然后确认内容。");
  for (const n of [46, 47, 48]) {
    expect(transcript).not.toHaveTextContent(mailUrl(context, id(n)));
  }
  for (const subject of [
    "Launch approval",
    "Launch draft",
    "Vendor note",
    "List follow-up",
    "Quoted reply",
    "Bare link mail",
    "Chinese sentence mail",
  ]) {
    const details = await openMail("Open draft email: " + subject);
    await expect(
      within(details).findByRole("heading", { name: subject }),
    ).resolves.toBeInTheDocument();
    expect(location.pathname).toBe(chatPath);
    await closeMail(details);
  }

  const untrusted = queryAllByRoleFast("link", transcript).find((link) => {
    return link.textContent?.trim() === "Untrusted mail";
  });
  if (!untrusted) {
    throw new Error("Expected the untrusted link");
  }
  // The page leaves an untrusted link to the browser's own navigation.
  const navigation: { defaultPrevented?: boolean } = {};
  window.addEventListener(
    "click",
    (event) => {
      if (event.target instanceof Node && untrusted.contains(event.target)) {
        navigation.defaultPrevented = event.defaultPrevented;
      }
    },
    { signal: context.signal },
  );

  click(untrusted);

  expect(navigation).toStrictEqual({ defaultPrevented: false });
  expect(untrusted).toHaveAttribute(
    "href",
    `https://mail.example.org/mail/drafts/${id(50)}`,
  );
  expect(screen.queryByTestId("mail-draft-sidebar")).toBeNull();
  expect(location.pathname).toBe(chatPath);
});

async function visitOtherChatMail(
  panel: HTMLElement,
  otherId: string,
  message: string,
) {
  await closeMail(panel);
  const otherMail = new URLSearchParams({
    pnl_type: "mail",
    pnl_threadId: crypto.randomUUID(),
    pnl_mailId: otherId,
  });
  window.history.pushState(null, "", RUN_PATH + "?" + otherMail.toString());
  window.dispatchEvent(new PopStateEvent("popstate"));
  const other = await screen.findByTestId("mail-draft-sidebar");
  await within(other).findByText("Other chat content");
  expect(within(other).queryByText(message)).toBeNull();
  await closeMail(other);
}

test.each([
  ["DENY_ONCE", "in place", "Send to reviewer@example.com?"],
  ["DENY_ONCE", "after visiting another chat", "Send to reviewer@example.com?"],
  [
    "ALLOW_ONCE",
    "in place",
    "To: reviewer@example.com\n\nSubject: Release review\n\nBody:\nPlease check the dates.",
  ],
] as const)(
  "the Gmail panel requires a fresh send action after %s ends a review %s",
  async (choice, route, message) => {
    const id = crypto.randomUUID();
    const draft = gmailDraft({
      subject: "Release review",
      body: "Please check the dates.",
    });
    const otherId = crypto.randomUUID();
    const drafts = new Map([
      [id, draft],
      [
        otherId,
        gmailDraft({ subject: "Other draft", body: "Other chat content" }),
      ],
    ]);
    mockMailDrafts(drafts);
    const requestId = crypto.randomUUID();
    const calls: unknown[] = [];
    context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
      calls.push(body);
      if (body.answer) {
        return choice === "DENY_ONCE"
          ? respond(204)
          : respond(400, {
              error: {
                code: "BAD_REQUEST",
                message: "Gmail rejected this send",
              },
            });
      }
      if (calls.length === 1) {
        return respond(202, {
          requestId,
          payload: {
            v: 1,
            source: "gmail",
            message,
            requestedSchema: {
              type: "object",
              properties: {
                approval_choice: {
                  type: "string",
                  title: "Send email?",
                  enum: ["DENY_ONCE", "ALLOW_ONCE"],
                  enumNames: ["Deny", "Allow once"],
                },
              },
              required: ["approval_choice"],
            },
          },
        });
      }
      const sent: MailDraft = { ...draft, status: "sent", sentAt: TIMESTAMP };
      drafts.set(id, sent);
      return respond(200, {
        mailDraftId: id,
        mailDraftUrl: mailUrl(context, id),
        mailDraft: sent,
      });
    });
    installCapabilityChat({
      events: completedConversation(mailUrl(context, id)),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    await readyChat();
    let panel = await openMail("Open draft email: Release review");
    click(action("Send", panel));
    await confirmMailAction();
    await within(panel).findByText(
      choice === "DENY_ONCE" ? message : "Send email?",
    );
    expect(
      within(panel).getByText(/Please check the dates\./u),
    ).toBeInTheDocument();
    if (route === "after visiting another chat") {
      await visitOtherChatMail(panel, otherId, message);
      panel = await openMail("Open draft email: Release review");
      await within(panel).findByText(message);
    }
    expect(calls).toHaveLength(1);
    click(action(choice === "DENY_ONCE" ? "Deny" : "Allow once", panel));
    await waitFor(() => {
      expect(action("Send", panel)).toBeEnabled();
    });
    expect(calls).toStrictEqual([
      { messageId: "message-1" },
      { messageId: "message-1", answer: { requestId, choice } },
    ]);
    expect(within(panel).getByText("Draft")).toBeInTheDocument();
    click(action("Send", panel));
    await confirmMailAction();
    await within(panel).findByText("Sent");
    expect(calls).toHaveLength(3);
  },
);

test.each([
  {
    variant: "matching",
    bodyHtml: "<p>Please check<br>the dates. Do you want to allow this?</p>",
    expected: [/Please check/u],
  },
  {
    variant: "different",
    bodyHtml: "<p>Please review the attachment.</p>",
    expected: [
      /Please review the attachment\./u,
      /Body: Please check the dates\. Do you want to allow this\?/u,
    ],
  },
  {
    variant: "filtered",
    bodyHtml:
      "<button>Please check the dates. Do you want to allow this?</button>",
    expected: [/Body: Please check the dates\. Do you want to allow this\?/u],
  },
])(
  "Gmail shows the plain text once with $variant HTML",
  async ({ bodyHtml, expected }) => {
    const id = crypto.randomUUID();
    const draft = gmailDraft({
      subject: "Release review",
      body: "Please check the dates. Do you want to allow this?",
      bodyHtml,
    });
    mockMailDrafts(new Map([[id, draft]]));
    context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
      return respond(202, {
        requestId: crypto.randomUUID(),
        payload: {
          v: 1,
          source: "gmail",
          message: `To: reviewer@example.com\n\nSubject: Release review\n\nBody:\n${draft.body}`,
          requestedSchema: {
            type: "object",
            properties: {
              approval_choice: {
                type: "string",
                title: "Allow Okou to use send_message?",
                enum: ["ALLOW_ONCE", "DENY_ONCE"],
                enumNames: ["Allow once", "Don't allow"],
              },
            },
            required: ["approval_choice"],
          },
        },
      });
    });
    installCapabilityChat({
      events: completedConversation(mailUrl(context, id)),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    await readyChat();
    const panel = await openMail("Open draft email: Release review");
    click(action("Send", panel));
    await confirmMailAction();
    await within(panel).findByText("Allow Okou to send this email via Gmail?");
    for (const text of expected) {
      expect(within(panel).getByText(text)).toBeInTheDocument();
    }
  },
);

test.each([
  [
    "this recipient",
    "Always allow for this recipient only",
    "ALLOW_AUDIENCE_ALWAYS",
  ],
  ["these recipients", "Always allow for any recipient", "ALLOW_TOOL_ALWAYS"],
] as const)(
  "Gmail distinguishes the send permission for %s from sending to anyone",
  async (audience, label, choice) => {
    const id = crypto.randomUUID();
    const requestId = crypto.randomUUID();
    const draft = gmailDraft({
      subject: "Release notes",
      body: "Please check the release dates.",
      cc: audience === "these recipients" ? ["editor@example.com"] : [],
    });
    const drafts = new Map([[id, draft]]);
    mockMailDrafts(drafts);
    context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
      if (!body.answer) {
        return respond(202, {
          requestId,
          payload: {
            v: 1,
            source: "gmail",
            message:
              "Your organization requires approval for external mail. Do you want to allow this?",
            requestedSchema: {
              type: "object",
              properties: {
                approval_choice: {
                  type: "string",
                  title: `Allow Okou to use send_message for ${audience}?`,
                  enum: [
                    "ALLOW_ONCE",
                    "ALLOW_AUDIENCE_ALWAYS",
                    "ALLOW_TOOL_ALWAYS",
                    "DENY_ONCE",
                  ],
                  enumNames: [
                    "Allow once",
                    `Always allow for ${audience}`,
                    "Always allow this tool",
                    "Don't allow",
                  ],
                },
              },
              required: ["approval_choice"],
            },
          },
        });
      }
      expect(body.answer).toStrictEqual({ requestId, choice });
      const sent: MailDraft = { ...draft, status: "sent", sentAt: TIMESTAMP };
      drafts.set(id, sent);
      return respond(200, {
        mailDraftId: id,
        mailDraftUrl: mailUrl(context, id),
        mailDraft: sent,
      });
    });
    installCapabilityChat({
      events: completedConversation(mailUrl(context, id)),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    await readyChat();
    const panel = await openMail("Open draft email: Release notes");
    click(action("Send", panel));
    await confirmMailAction();
    await within(panel).findByText("Allow Okou to send this email via Gmail?");
    expect(
      within(panel).getByText(
        "Your organization requires approval for external mail.",
      ),
    ).toBeInTheDocument();
    click(labelledButton("More options", panel));
    const options = within(await screen.findByRole("menu"));
    expect(
      options.getByText(`Always allow for ${audience} only`),
    ).toBeInTheDocument();
    expect(
      options.getByText("Always allow for any recipient"),
    ).toBeInTheDocument();
    click(options.getByText(label));
    await within(panel).findByText("Sent");
  },
);

test("Gmail can ask for draft read access before any send approval", async () => {
  const id = crypto.randomUUID();
  mockMailDrafts(new Map([[id, gmailDraft({ subject: "Release notes" })]]));
  context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
    return respond(202, {
      requestId: crypto.randomUUID(),
      payload: {
        v: 1,
        source: "gmail",
        message: "Check this draft first.",
        requestedSchema: {
          type: "object",
          properties: {
            approval_choice: {
              type: "string",
              title: "Allow Okou to use get_draft?",
              enum: ["ALLOW_ONCE", "ALLOW_TOOL_ALWAYS", "DENY_ONCE"],
              enumNames: [
                "Allow once",
                "Always allow this tool",
                "Don't allow",
              ],
            },
          },
          required: ["approval_choice"],
        },
      },
    });
  });
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const panel = await openMail("Open draft email: Release notes");
  click(action("Send", panel));
  await confirmMailAction();
  await within(panel).findByText("Read an email draft");
  click(labelledButton("More options", panel));
  const list = within(await screen.findByRole("menu"));
  expect(
    list.getByText("Always allow Okou to read email drafts"),
  ).toBeInTheDocument();
  expect(list.queryByText("Always allow for any recipient")).toBeNull();
});

test.each([true, false])(
  "chat keeps repeated mail preview failures on the card with Gmail remediation %s",
  async (enabled) => {
    const id = crypto.randomUUID();
    const message =
      "Gmail could not provide this email. Check access in Gmail.";
    let preview = Promise.resolve<MailDraft | null>(null);
    context.mocks.api(mailContract.getDraft, async ({ respond }) => {
      const draft = await preview;
      return draft
        ? respond(200, mailResponse(id, draft))
        : respond(409, { error: { code: "CONFLICT", message } });
    });
    installCapabilityChat({
      events: completedConversation(mailUrl(context, id)),
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: enabled },
    });
    await readyChat();
    const card = await screen.findByTestId("mail-draft-card-shell");
    await within(card).findByText("Couldn’t load email");
    expect(screen.queryByText(message)).not.toBeInTheDocument();

    const refresh = context.mocks.deferred<MailDraft | null>();
    preview = refresh.promise;
    context.mocks.ably.triggerOnChannel(
      "user-org:test-user-123:org_default",
      `mailDraftChanged:${id}`,
    );
    try {
      await within(card).findByText("Loading email details");
      expect(within(card).queryByText("Couldn’t load email")).toBeNull();
      expect(action("Try again", card)).toHaveAttribute("aria-busy", "true");
      expect(screen.queryByText(message)).not.toBeInTheDocument();
    } finally {
      refresh.resolve(null);
    }
    await within(card).findByText("Couldn’t load email");
    expect(screen.queryByText(message)).not.toBeInTheDocument();

    preview = Promise.resolve(gmailDraft({ subject: "Budget" }));
    const retry = await findEnabledButton("Try again", card);
    retry.focus();
    await userEvent.keyboard("{Enter}");
    await expect(
      within(card).findByText("Budget"),
    ).resolves.toBeInTheDocument();
    expect(screen.queryByText(message)).not.toBeInTheDocument();
  },
);

test("an open chat mail panel offers retry for a failed refresh but not a denial", async () => {
  const id = crypto.randomUUID();
  const draft = gmailDraft({ body: "Original review" });
  let status: 200 | 409 | 403 = 200;
  context.mocks.api(mailContract.getDraft, ({ respond }) => {
    if (status === 409) {
      return respond(409, {
        error: { code: "CONFLICT", message: "Preview failed" },
      });
    }
    if (status === 403) {
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Review denied" },
      });
    }
    return respond(200, mailResponse(id, draft));
  });
  installCapabilityChat({ events: completedConversation("Mail review") });
  await setupPage({
    context,
    path: RUN_PATH + "?pnl_type=mail&pnl_mailId=" + id,
    host: "app.okou.ai",
  });
  await screen.findByText(draft.body);
  status = 409;
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  const retry = await findEnabledButton("Try again");
  expect(screen.queryByText(draft.body)).not.toBeInTheDocument();
  expect(screen.queryByText("Preview failed")).not.toBeInTheDocument();
  status = 403;
  click(retry);
  await screen.findByText("This email is no longer available.");
  expect(queryButton("Try again")).toBeNull();
  expect(screen.queryByText("Review denied")).not.toBeInTheDocument();
});

test("A Gmail connection timeout lets the user retry the read in place", async () => {
  const id = "a0000000-0000-4000-a000-000000000720";
  let reads = 0;
  context.mocks.api(mailContract.getDraft, ({ respond }) => {
    reads++;
    if (reads < 3) {
      return respond(409, {
        error: {
          code: "GMAIL_DRAFT_READ_TIMEOUT",
          message: "Gmail took too long to respond.",
        },
      });
    }
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: mailUrl(context, id),
      mailDraft: gmailDraft({ subject: "Recovered draft" }),
    });
  });
  installCapabilityChat({
    events: completedConversation(mailUrl(context, id)),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  for (const expected of [1, 2]) {
    await screen.findByText("Gmail took too long to respond.");
    expect(reads).toBe(expected);
    click(await findButton("Try again"));
  }
  await screen.findByText("Recovered draft");
  expect(reads).toBe(3);
});
