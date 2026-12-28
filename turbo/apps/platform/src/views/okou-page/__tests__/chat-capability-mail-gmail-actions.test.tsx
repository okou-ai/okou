import { now } from "../../../lib/time.ts";
import {
  gmailTriggerUrl,
  gmailTriggerId,
} from "@okouai/api-contracts/validators/gmail-trigger";
import {
  workflowAutomationsContract,
  type GmailAutomationEventConfig,
} from "@okouai/api-contracts/contracts/workflows";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { mockOAuthCompletions } from "./connector-page-test-helpers.ts";
import {
  browserAuthMethod,
  catalogConnector,
} from "./chat-capability-connector-test-helpers.ts";
import { gmailAttachmentInputId } from "@okouai/api-contracts/validators/gmail-attachments";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  FIRST_CAPABILITY_RUN_ID,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  SECOND_CAPABILITY_RUN_ID,
} from "./chat-capability-test-helpers.ts";
import {
  completedEvent,
  findButton,
  promptEvent,
  publishRunUpdate,
} from "./chat-run-test-fixtures.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  action,
  closeMail,
  createChatCapabilityMailHelpers,
  gmailDraft,
  mailCard,
  mailUrl,
  openMail,
} from "./chat-capability-mail-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const { mockMailDrafts } = createChatCapabilityMailHelpers(context);

const inbox = "invoices@example.com";

const triggerConfig = {
  provider: "gmail",
  event: "new_message",
  match: { subject: { contains: "Invoice" } },
} as const;

function arrangeTrigger(
  mailbox: string | null = inbox,
  eventConfig: GmailAutomationEventConfig = triggerConfig,
) {
  const sourceEventId = crypto.randomUUID();
  const sourceUrl = gmailTriggerUrl(
    RUN_THREAD_ID,
    crypto.randomUUID(),
    eventConfig,
    mailbox ?? undefined,
  );
  const events = completedConversation(
    `Watch invoices.\n\n[Review Gmail trigger](${sourceUrl})`,
  );
  events[1] = { ...events[1]!, id: sourceEventId };
  events.push(
    completedEvent({
      id: crypto.randomUUID(),
      runId: FIRST_CAPABILITY_RUN_ID,
      seqId: 3,
    }),
  );
  installCapabilityChat({ events });
  const triggerId = gmailTriggerId(RUN_THREAD_ID, sourceEventId);
  const addReceipt = () => {
    events.push(
      promptEvent({
        id: triggerId,
        runId: SECOND_CAPABILITY_RUN_ID,
        seqId: 4,
        text: "The Gmail trigger is set up. Check that it’s enabled and continue.",
      }),
    );
  };
  const card = {
    sourceUrl,
    workflowName: "Invoice summary",
    eventConfig,
    mailbox: mailbox ?? undefined,
    created: false,
  };
  const open = async (enabled = true) => {
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: enabled },
    });
    await readyChat();
    await screen.findByText(/Watch invoices/u);
  };
  return { open, card, triggerId, sourceEventId, addReceipt };
}

test("does not promote Gmail trigger links outside remediation", async () => {
  const { open } = arrangeTrigger();
  await open(false);
  expect(screen.queryByText(/Invoice summary/u)).toBeNull();
  expect(screen.getByText("Review Gmail trigger")).toBeInTheDocument();
});

test("opening a completed Gmail trigger does not request another review", async () => {
  const { open, addReceipt } = arrangeTrigger();
  addReceipt();
  let requests = 0;
  context.mocks.api(
    workflowAutomationsContract.reviewGmailTrigger,
    ({ respond }) => {
      requests++;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Review unavailable" },
      });
    },
  );
  await open();
  await screen.findByText("Inbox watch set up");
  expect(requests).toBe(0);
});

test("a Gmail trigger confirmed in another tab keeps the reviewed rule and inbox in this chat", async () => {
  const { open, card, addReceipt } = arrangeTrigger(inbox, {
    ...triggerConfig,
    match: { ...triggerConfig.match, to: { contains: inbox } },
  });
  const description = "Record each invoice in the expense report.";
  context.mocks.api(
    workflowAutomationsContract.reviewGmailTrigger,
    ({ respond }) => {
      return respond(200, {
        ...card,
        workflowDescription: description,
        mailboxes: [{ id: crypto.randomUUID(), email: inbox, action: "use" }],
      });
    },
  );
  await open();
  const create = await findButton("Watch this inbox");
  expect(screen.getByText(description)).toBeInTheDocument();
  expect(
    screen.getByText(/To contains this inbox address/u),
  ).toBeInTheDocument();
  expect(screen.getAllByText(/invoices@example\.com/u)).toHaveLength(1);
  addReceipt();
  publishRunUpdate();
  await expect(
    screen.findByText("Inbox watch set up"),
  ).resolves.toBeInTheDocument();
  expect(create).not.toBeInTheDocument();
  expect(
    screen.getByText("Run “Invoice summary” for matching mail"),
  ).toBeInTheDocument();
  expect(screen.getByText(/Subject contains.*Invoice/iu)).toBeInTheDocument();
  expect(screen.getByText(description)).toBeInTheDocument();
  expect(screen.getAllByText(/invoices@example\.com/u)).toHaveLength(1);
});

test("a Gmail label watch keeps the named label and the full inbox address", async () => {
  const email =
    "invoice-review-for-international-partners@accounts.example.com";
  const { open, card } = arrangeTrigger(email, {
    provider: "gmail",
    event: "label_applied",
    labelName: "Finance / Factures (請求書)",
  });
  context.mocks.api(
    workflowAutomationsContract.reviewGmailTrigger,
    ({ respond }) => {
      return respond(200, {
        ...card,
        mailboxes: [{ id: crypto.randomUUID(), email, action: "use" }],
      });
    },
  );
  await open();
  await findButton("Watch this inbox");
  expect(screen.getByText(email)).toBeInTheDocument();
  expect(
    screen.getByText("When Gmail label Finance / Factures (請求書) is applied"),
  ).toBeInTheDocument();
  expect(
    screen.getByText("Run “Invoice summary” for matching mail"),
  ).toBeInTheDocument();
});

test.each([inbox, "other@example.com"])(
  "Gmail trigger waits for a choice and displays the confirmed inbox %s",
  async (confirmed) => {
    const { open, card, triggerId } = arrangeTrigger(null);
    const chosen = crypto.randomUUID();
    context.mocks.api(
      workflowAutomationsContract.reviewGmailTrigger,
      ({ respond }) => {
        return respond(200, {
          ...card,
          mailboxes: [
            {
              id: crypto.randomUUID(),
              email: "other@example.com",
              action: "use",
            },
            { id: chosen, email: inbox, action: "use" },
          ],
        });
      },
    );
    const requests: unknown[] = [];
    context.mocks.api(
      workflowAutomationsContract.confirmGmailTrigger,
      ({ body, respond }) => {
        requests.push(body);
        return respond(201, { id: triggerId, mailbox: confirmed });
      },
    );
    context.mocks.api(chatEventsContract.send, ({ respond }) => {
      return respond(201, { threadId: RUN_THREAD_ID });
    });
    await open();
    const approve = await findButton("Watch this inbox");
    expect(approve).toBeDisabled();
    click(
      await screen.findByRole("combobox", {
        name: "Which inbox should I watch?",
      }),
    );
    click(await screen.findByRole("option", { name: inbox }));
    await waitForEnabled(approve);
    expect(requests).toHaveLength(0);
    click(approve);
    await screen.findByText("Inbox watch set up");
    expect(screen.getByText(confirmed)).toBeInTheDocument();
    expect(requests).toStrictEqual([
      {
        sourceUrl: card.sourceUrl,
        gmailConnectionId: chosen,
        gmailSourceId: chosen,
      },
    ]);
  },
);

test.each(["add", "cancel", "wrong", "retry"] as const)(
  "Gmail trigger approval only resumes after creating the reviewed trigger (%s)",
  async (scenario) => {
    const { open, card, triggerId, sourceEventId } = arrangeTrigger();
    const connectionId = crypto.randomUUID();
    const attempt = crypto.randomUUID();
    const popup = Object.assign(context.mocks.browser.authWindow(), {
      location: { href: "about:blank" },
    });
    const opened = context.mocks.browser.open(popup);
    const completions = mockOAuthCompletions(context);
    const authorizationUrl = "https://accounts.example.org/gmail-oauth";
    context.mocks.api(
      workflowAutomationsContract.reviewGmailTrigger,
      ({ params, respond }) => {
        expect(params.sourceEventId).toBe(sourceEventId);
        return respond(200, {
          ...card,
          mailboxes: [],
        });
      },
    );
    context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
      return respond(200, {
        connector: catalogConnector({
          slug: "google-gmail-mcp",
          label: "Gmail",
          method: browserAuthMethod(),
        }),
      });
    });
    context.mocks.api(
      builtinConnectorOauthStartContract.start,
      ({ body, respond }) => {
        expect(body.account).toStrictEqual({ intent: "add" });
        return respond(200, { authorizationUrl, oauthAttemptId: attempt });
      },
    );
    context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
      return respond(
        200,
        connectorAccountFixture(
          { kind: "builtin", connectorSlug: "google-gmail-mcp" },
          { id: connectionId },
        ),
      );
    });
    const requests: unknown[] = [];
    context.mocks.api(
      workflowAutomationsContract.confirmGmailTrigger,
      ({ params, body, respond }) => {
        expect(params.sourceEventId).toBe(sourceEventId);
        requests.push(body);
        if (scenario === "wrong") {
          return respond(400, {
            error: { code: "GMAIL_MAILBOX_REQUIRED", message: "Choose Gmail" },
          });
        }
        return respond(201, { id: triggerId });
      },
    );
    const callbacks: string[] = [];
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      expect(body.threadId).toBe(RUN_THREAD_ID);
      expect(body.clientEventId).toBe(triggerId);
      expect(JSON.stringify(body.userMessage)).toContain(
        "okou workflow automation show " + triggerId,
      );
      callbacks.push(body.clientEventId ?? "");
      if (scenario === "retry" && callbacks.length === 1) {
        return respond(503, {
          error: { code: "SERVICE_UNAVAILABLE", message: "Try later" },
        });
      }
      return respond(201, { threadId: RUN_THREAD_ID });
    });
    await open();
    const approve = await findButton("Connect and watch");
    await screen.findByText(inbox);
    await screen.findByText(/Subject contains.*Invoice/iu);
    expect(opened.calls).toHaveLength(0);
    click(approve);
    fireEvent.click(approve);
    await waitFor(() => {
      expect(popup.location.href).toBe(authorizationUrl);
    });
    expect(opened.calls).toHaveLength(1);
    expect(requests).toHaveLength(0);
    if (scenario === "cancel") {
      popup.close();
      await waitForEnabled(approve);
    } else {
      completions.set(attempt, connectionId);
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "google-gmail-mcp",
      });
      if (scenario === "wrong") {
        await screen.findByText(/Choose the Gmail account shown/u);
      } else {
        if (scenario === "retry") {
          const retry = await findButton("Continue");
          await waitForEnabled(retry);
          click(retry);
        }
        await screen.findByText("Inbox watch set up");
      }
    }
    const callbackCount = { wrong: 0, cancel: 0, add: 1, retry: 2 };
    await waitFor(() => {
      expect(callbacks).toHaveLength(callbackCount[scenario]);
    });
    const expected = {
      sourceUrl: card.sourceUrl,
      gmailConnectionId: connectionId,
    };
    expect(requests).toStrictEqual(scenario === "cancel" ? [] : [expected]);
  },
);

async function waitForEnabled(button: HTMLElement) {
  await waitFor(() => {
    expect(button).toBeEnabled();
  });
}

const attachmentUrl = `${RUN_PATH}#gmail-attachment?connectionId=0bc97d7a-816c-4aab-995b-d3f4894f32b0&messageId=19a0b123abcde456&from=billing%40example.com&file=invoice%20%231.pdf&file=items.csv`;

const attachmentRequest = `Review the invoice.\n\n[Review attachments](${attachmentUrl})`;

test("leaving a Gmail card does not reopen it on a late metadata response", async () => {
  installCapabilityChat({ events: completedConversation(attachmentRequest) });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    webFilesContract.gmailAttachmentAccess,
    async ({ respond }) => {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
      return respond(200, { kind: "ready" });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  await screen.findByText("invoice #1.pdf");
  await started.promise;
  click(screen.getByText("New chat", { selector: "a span" }));
  await waitFor(() => {
    expect(screen.queryByText("invoice #1.pdf")).toBeNull();
  });
  release.resolve();
  await waitFor(() => {
    expect(location.pathname).not.toBe(RUN_PATH);
  });
  expect(screen.queryByText("Allow once and continue")).toBeNull();
});

test("a Gmail account change replaces a pending lookup without leaving the card", async () => {
  installCapabilityChat({ events: completedConversation(attachmentRequest) });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  const submitted = context.mocks.deferred<void>();
  const finish = context.mocks.deferred<void>();
  context.mocks.api(
    webFilesContract.gmailAttachmentAccess,
    async ({ respond }) => {
      if (started.settled()) {
        return respond(200, { kind: "ready" });
      }
      started.resolve();
      await release.promise;
      delivered.resolve();
      return respond(200, { kind: "submitted" });
    },
  );
  context.mocks.api(
    webFilesContract.continueWithGmailAttachments,
    async ({ respond }) => {
      submitted.resolve();
      await finish.promise;
      return respond(201, { threadId: RUN_THREAD_ID });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  await started.promise;
  const approve = await findButton("Allow once and continue");
  try {
    expect(approve).toBeDisabled();
    context.mocks.ably.trigger("connector:changed", {
      connectorSlug: "google-gmail-mcp",
    });
    await waitForEnabled(approve);
  } finally {
    release.resolve();
  }
  await delivered.promise;
  expect(approve).toBeEnabled();
  click(approve);
  try {
    await submitted.promise;
    expect(approve).toHaveAttribute("aria-busy", "true");
    expect(approve).toHaveAttribute("aria-disabled", "true");
  } finally {
    finish.resolve();
  }
  await screen.findByText("Files submitted for one run.");
});

test("a single inline Gmail approval continues without a dialog or upload", async () => {
  const sourceEventId = "a0000000-0000-4000-a000-000000000710";
  const events = completedConversation(attachmentRequest);
  installCapabilityChat({
    events: [events[0]!, { ...events[1]!, id: sourceEventId }],
  });
  const submitted: unknown[] = [];
  context.mocks.api(webFilesContract.gmailAttachmentAccess, ({ respond }) => {
    return respond(200, { kind: "ready" });
  });
  context.mocks.api(
    webFilesContract.continueWithGmailAttachments,
    ({ params, body, respond }) => {
      submitted.push({
        params: {
          threadId: params.threadId,
          sourceEventId: params.sourceEventId,
        },
        body,
      });
      return respond(201, { threadId: RUN_THREAD_ID });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const approve = await findButton("Allow once and continue");
  await waitFor(() => {
    return expect(approve).toBeEnabled();
  });
  expect(approve.closest('[role="dialog"]')).toBeNull();
  await screen.findByText("From: billing@example.com");
  await screen.findByText("invoice #1.pdf");
  await screen.findByText("items.csv");
  await screen.findByText(/only to the next run, for up to 24 hours/u);
  expect(screen.queryByLabelText("Choose file")).toBeNull();
  expect(submitted).toHaveLength(0);
  click(approve);
  fireEvent.click(approve);
  await screen.findByText("Files submitted for one run.");
  expect(submitted).toStrictEqual([
    {
      params: { threadId: RUN_THREAD_ID, sourceEventId },
      body: { decision: "allow_once", sourceUrl: attachmentUrl },
    },
  ]);
  expect(screen.getByText("Allow once and continue")).toBeDisabled();
});

test("Retrying a Gmail attachment rechecks unavailable access before submitting", async () => {
  installCapabilityChat({ events: completedConversation(attachmentRequest) });
  let available = false;
  context.mocks.api(webFilesContract.gmailAttachmentAccess, ({ respond }) => {
    return available
      ? respond(200, { kind: "ready" })
      : respond(409, {
          error: { code: "CONFLICT", message: "Access unavailable" },
        });
  });
  const submitted: string[] = [];
  context.mocks.api(
    webFilesContract.continueWithGmailAttachments,
    ({ body, respond }) => {
      submitted.push(body.sourceUrl);
      return respond(201, { threadId: RUN_THREAD_ID });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  await screen.findByText(/Couldn’t retrieve these files/u);
  expect(submitted).toStrictEqual([]);
  available = true;
  click(await findButton("Allow once and continue"));
  await screen.findByText("Files submitted for one run.");
  expect(submitted).toStrictEqual([attachmentUrl]);
});

test("a Gmail fetch failure stays inline and cancelling makes no further request", async () => {
  const events = completedConversation(attachmentRequest);
  const sourceEventId = "a0000000-0000-4000-a000-000000000711";
  installCapabilityChat({
    events: [events[0]!, { ...events[1]!, id: sourceEventId }],
  });
  let submitted = 0;
  context.mocks.api(webFilesContract.gmailAttachmentAccess, ({ respond }) => {
    return respond(200, { kind: "ready" });
  });
  context.mocks.api(
    webFilesContract.continueWithGmailAttachments,
    ({ respond }) => {
      submitted++;
      return respond(409, {
        error: { code: "CONFLICT", message: "Unavailable" },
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
  const approve = await findButton("Allow once and continue");
  await waitFor(() => {
    return expect(approve).toBeEnabled();
  });
  click(approve);
  await screen.findByText(/Couldn’t retrieve these files/u);
  expect(screen.getByText("invoice #1.pdf")).toBeInTheDocument();
  click(await findButton("Cancel"));
  await screen.findByText("This request is closed.");
  expect(screen.getByText("Allow once and continue")).toBeDisabled();
  expect(submitted).toBe(1);
});

test("a restored approval receipt does not offer another upload or a permanent preview", async () => {
  const sourceEventId = "a0000000-0000-4000-a000-000000000712";
  const events = completedConversation(attachmentRequest);
  const text = "Continue with these Gmail attachments for this run only.";
  installCapabilityChat({
    events: [
      events[0]!,
      { ...events[1]!, id: sourceEventId },
      {
        ...promptEvent({
          id: gmailAttachmentInputId(RUN_THREAD_ID, sourceEventId),
          runId: SECOND_CAPABILITY_RUN_ID,
          seqId: 3,
          text,
        }),
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId: "gmail_run_16a2fec5-67d8-4667-a197-728d12e44ce4",
              filenameSnapshot: "private.pdf",
              contentType: "application/pdf",
            },
            { type: "text", text },
          ],
        },
      },
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  await screen.findByText("Files submitted for one run.");
  expect(screen.queryByLabelText("Choose file")).toBeNull();
  const filename = await screen.findByText(/private.pdf/u);
  expect(filename.closest("a,button")).toBeNull();
});

test("Gmail approval ignores user, external and other chat links", async () => {
  installCapabilityChat({
    events: [
      promptEvent({
        id: "capability-first-user",
        runId: FIRST_CAPABILITY_RUN_ID,
        seqId: 1,
        text: `[User link](${attachmentUrl})`,
      }),
      ...completedConversation(
        `Review the invoice.\n\n[External](https://example.org${attachmentUrl})\n\n[Other](${attachmentUrl.replace(RUN_THREAD_ID, SECOND_CAPABILITY_RUN_ID)})\n\n[Legacy](${RUN_PATH}#gmail-attachment)`,
      ).slice(1),
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  await screen.findByText(/Review the invoice/u);
  expect(screen.queryByText("Read Gmail attachments?")).toBeNull();
});

test("Gmail attachment handoff stays inactive outside remediation", async () => {
  installCapabilityChat({
    events: completedConversation(attachmentRequest),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: false },
  });
  await readyChat();
  await screen.findByText(/Review the invoice/u);
  expect(screen.queryByText("Read Gmail attachments?")).toBeNull();
});

test("a sent card and its details reflect bounce updates without resending", async () => {
  const id = crypto.randomUUID();
  const sentMessageId = "sent-review";
  const bcc = ["other@example.com"];
  const draft = gmailDraft({ subject: "After sending", bcc });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  const sends: unknown[] = [];
  context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
    sends.push(body);
    const sent = gmailDraft({
      subject: draft.subject,
      bcc,
      status: "sent",
      sentGmailMessageId: sentMessageId,
      sentAt: new Date(now()).toISOString(),
    });
    drafts.set(id, sent);
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: mailUrl(id),
      mailDraft: sent,
    });
  });
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const panel = await openMail("Open draft email: After sending");
  click(action("Send", panel));
  await within(panel).findByText("Sent");
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  await waitFor(() => {
    expect(mailCard("Open sent email: After sending")).toBeDefined();
  });
  function bounce(recipient: string) {
    const sent = drafts.get(id)!;
    drafts.set(id, {
      ...sent,
      bounces: [
        ...(sent.bounces ?? []),
        {
          recipient,
          reason: "address_not_found",
          bouncedAt: new Date(now()).toISOString(),
        },
      ],
    });
    context.mocks.ably.triggerOnChannel(
      "user-org:test-user-123:org_default",
      `mailDraftChanged:${id}`,
    );
  }
  await closeMail(panel);
  const card = await screen.findByTestId("mail-draft-card-shell");
  bounce("reviewer@example.com");
  await within(card).findByText("Bounced");
  const details = await openMail("Open sent email: After sending");
  expect(
    within(details).getByText("reviewer@example.com · Address not found"),
  ).toBeInTheDocument();
  bounce("OTHER@example.com");
  await within(details).findByText("OTHER@example.com · Address not found");
  await closeMail(details);
  expect(within(card).getByText("Bounced")).toBeInTheDocument();
  expect(sends).toHaveLength(1);
});
