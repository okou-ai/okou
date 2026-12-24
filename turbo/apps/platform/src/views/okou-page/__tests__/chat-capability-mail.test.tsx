import { now } from "../../../lib/time.ts";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactSummary } from "./chat-navigation-artifact-test-helpers.ts";
import {
  gmailTriggerUrl,
  gmailTriggerId,
} from "@okouai/api-contracts/validators/gmail-trigger";
import {
  workflowAutomationsContract,
  type GmailAutomationEventConfig,
} from "@okouai/api-contracts/contracts/workflows";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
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
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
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
  createChatRunFixtures,
  findButton,
  promptEvent,
  publishRunUpdate,
} from "./chat-run-test-fixtures.ts";
import { findNamedMenuItem } from "./chat-attachment-test-helpers.ts";
import { batchOutlookDraft, mailResponse } from "./mail-batch-test-helpers.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const TIMESTAMP = "2026-08-01T10:00:00.000Z";
const PRIVATE_TOKEN = "private-token-5f2a91";

function mailUrl(id: string): string {
  return `https://app.okou.ai/mail/drafts/${id}`;
}

function gmailDraft(overrides: Partial<MailDraft> = {}): MailDraft {
  return {
    provider: "gmail",
    version: 3,
    gmailDraftId: "draft-1",
    gmailThreadId: "thread-1",
    gmailMessageId: "message-1",
    status: "draft",
    detailAvailable: true,
    from: "sender@example.com",
    to: ["reviewer@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: "Untitled",
    body: "",
    createdAt: TIMESTAMP,
    updatedAt: TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

/** The Gmail drafts the API stores, by mail draft ID. */
function mockMailDrafts(drafts: Map<string, MailDraft>): void {
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    const id = params.mailDraftId.toLowerCase();
    const draft = drafts.get(id);
    if (!draft) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft not found" },
      });
    }
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: mailUrl(id),
      mailDraft: draft,
    });
  });
}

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

function mailCard(label: string): HTMLElement | undefined {
  return queryAllByRoleFast("button").find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
}

async function openMail(label: string): Promise<HTMLElement> {
  const card = await waitFor(() => {
    const found = mailCard(label);
    if (!found) {
      throw new Error(`Expected the mail card ${label}`);
    }
    return found;
  });
  click(card);
  return await screen.findByTestId("mail-draft-sidebar");
}

async function closeMail(details: HTMLElement): Promise<void> {
  click(labelledButton("Close email details", details));
  await waitFor(() => {
    expect(details).not.toBeInTheDocument();
  });
}

function labelledButton(label: string, container: ParentNode): HTMLElement {
  const found = queryAllByRoleFast("button", container).find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
  if (!found) {
    throw new Error(`Expected the ${label} button`);
  }
  return found;
}

function action(name: string, container: ParentNode): HTMLElement {
  const found = queryAllByRoleFast("button", container).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!found) {
    throw new Error(`Expected the ${name} action`);
  }
  return found;
}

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
    const sourceId = crypto.randomUUID();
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
          mailboxes: [{ id: sourceId, email: inbox, action: "add" }],
        });
      },
    );
    context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
      return respond(200, {
        connector: catalogConnector({
          slug: "gmail",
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
          { kind: "builtin", connectorSlug: "gmail" },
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
        connectorSlug: "gmail",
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
      gmailSourceId: sourceId,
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

test("leaving a Gmail card cancels its metadata lookup", async () => {
  installCapabilityChat({ events: completedConversation(attachmentRequest) });
  const started = createDeferredPromise<AbortSignal>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  context.mocks.api(
    webFilesContract.gmailAttachmentAccess,
    async ({ request, respond }) => {
      if (!started.settled()) {
        started.resolve(request.signal);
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
  const request = await started.promise;
  expect(request.aborted).toBeFalsy();
  click(screen.getByText("New chat", { selector: "a span" }));
  await waitFor(() => {
    expect(request.aborted).toBeTruthy();
  });
  release.resolve();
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

test.each(["add", "reconnect", "revoked", "cancel"] as const)(
  "Gmail attachment approval opens OAuth for the mailbox and continues only after confirmation (%s)",
  async (scenario) => {
    const events = completedConversation(attachmentRequest);
    const sourceEventId = crypto.randomUUID();
    installCapabilityChat({
      events: [events[0]!, { ...events[1]!, id: sourceEventId }],
    });
    const connectionId = crypto.randomUUID();
    const account =
      scenario === "add" || scenario === "cancel"
        ? { intent: "add" as const }
        : { intent: "reconnect" as const, connectionId };
    const required = {
      kind: "connect" as const,
      email: "alexandra.smith@company.example",
      account,
    };
    const lookup = context.mocks.deferred<void>();
    context.mocks.api(
      webFilesContract.gmailAttachmentAccess,
      async ({ respond }) => {
        await lookup.promise;
        return respond(
          200,
          scenario === "revoked" ? { kind: "ready" } : required,
        );
      },
    );
    const popup = Object.assign(context.mocks.browser.authWindow(), {
      location: { href: "about:blank" },
    });
    const opened = context.mocks.browser.open(popup);
    const auth = "https://accounts.example.org/gmail-oauth";
    const attempt = crypto.randomUUID();
    const completions = mockOAuthCompletions(context);
    context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
      expect(params.connectorSlug).toBe("gmail");
      return respond(200, {
        connector: catalogConnector({
          slug: "gmail",
          label: "Gmail",
          method: browserAuthMethod(),
        }),
      });
    });
    context.mocks.api(
      builtinConnectorOauthStartContract.start,
      ({ params, body, respond }) => {
        expect(params.connectorSlug).toBe("gmail");
        expect(body.authMethod).toBe("oauth");
        expect(body.account).toStrictEqual(account);
        return respond(200, {
          authorizationUrl: auth,
          oauthAttemptId: attempt,
        });
      },
    );
    context.mocks.api(
      connectorAccountsContract.connection,
      ({ params, respond }) => {
        expect(params.connectionId).toBe(connectionId);
        return respond(
          200,
          connectorAccountFixture(
            { kind: "builtin", connectorSlug: "gmail" },
            { id: connectionId },
          ),
        );
      },
    );
    const approved: string[] = [];
    context.mocks.api(
      webFilesContract.continueWithGmailAttachments,
      ({ body, params, respond }) => {
        expect(params.sourceEventId).toBe(sourceEventId);
        expect(body.sourceUrl).toBe(attachmentUrl);
        if (!body.authorizedConnectionId && scenario === "revoked") {
          return respond(200, required);
        }
        expect(body.authorizedConnectionId).toBe(connectionId);
        approved.push(connectionId);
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
    expect(approve).toBeDisabled();
    expect(opened.calls).toHaveLength(0);
    lookup.resolve();
    await waitFor(() => {
      return expect(approve).toBeEnabled();
    });
    if (scenario !== "revoked") {
      await screen.findByText(
        /Connect Gmail for alexandra\.smith@company\.example/u,
      );
    }
    expect(opened.calls).toHaveLength(0);
    if (scenario === "add") {
      approve.focus();
      await userEvent.setup().keyboard("{Enter}");
    } else {
      click(approve);
      fireEvent.click(approve);
    }
    await waitFor(() => {
      return expect(popup.location.href).toBe(auth);
    });
    expect(opened.calls).toHaveLength(1);
    expect(approved).toStrictEqual([]);
    if (scenario === "cancel") {
      popup.close();
    } else {
      completions.set(attempt, connectionId);
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "gmail",
      });
    }
    await waitFor(() => {
      expect(approve).toHaveProperty("disabled", scenario !== "cancel");
      expect(screen.queryByText("Files submitted for one run.") !== null).toBe(
        scenario !== "cancel",
      );
    });
    expect(approved).toStrictEqual(scenario === "cancel" ? [] : [connectionId]);
    expect(
      screen.queryByText(/alexandra\.smith@company\.example/u) !== null,
    ).toBe(scenario === "cancel");
    expect(opened.calls).toHaveLength(1);
  },
);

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

async function sendForBounceCheck(
  scenario: "add" | "reconnect" | "wrong" | "ready",
  bcc: string[] = [],
) {
  const id = crypto.randomUUID();
  const sentMessageId = "sent-review";
  const connectionId = crypto.randomUUID();
  const account =
    scenario === "reconnect"
      ? { intent: "reconnect" as const, connectionId }
      : { intent: "add" as const };
  const draft = gmailDraft({ subject: "After sending", bcc });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  const sends: unknown[] = [];
  const checks: unknown[] = [];
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  const opened = context.mocks.browser.open(popup);
  const auth = "https://accounts.example.org/gmail-oauth";
  const attempt = crypto.randomUUID();
  const completions = mockOAuthCompletions(context);
  context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
    expect(params.connectorSlug).toBe("gmail");
    return respond(200, {
      connector: catalogConnector({
        slug: "gmail",
        label: "Gmail",
        method: browserAuthMethod(),
      }),
    });
  });
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ params, body, respond }) => {
      expect(params.connectorSlug).toBe("gmail");
      expect(body.account).toStrictEqual(account);
      return respond(200, { authorizationUrl: auth, oauthAttemptId: attempt });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(connectionId);
      return respond(
        200,
        connectorAccountFixture(
          { kind: "builtin", connectorSlug: "gmail" },
          { id: connectionId },
        ),
      );
    },
  );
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
  let ready = scenario === "ready";
  context.mocks.api(
    mailContract.gmailBounceAccess,
    ({ params, body, respond }) => {
      expect(params.mailDraftId).toBe(id);
      expect(body.sentMessageId).toBe(sentMessageId);
      checks.push(body);
      if (body.authorizedConnectionId) {
        if (
          scenario === "wrong" ||
          body.authorizedConnectionId !== connectionId
        ) {
          return respond(404, {
            error: { code: "NOT_FOUND", message: "Unavailable" },
          });
        }
        ready = true;
      }
      return ready
        ? respond(200, { kind: "ready" })
        : respond(200, {
            kind: "connect",
            email: "planner@example.com",
            account,
          });
    },
  );
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const panel = await openMail("Open draft email: After sending");
  expect(checks).toStrictEqual([]);
  click(action("Send", panel));
  await within(panel).findByText("Sent");
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${id}`,
  );
  await waitFor(() => {
    expect(mailCard("Open sent email: After sending")).toBeDefined();
    return expect(checks).toContainEqual({ sentMessageId });
  });
  expect(opened.calls).toHaveLength(0);
  return {
    panel,
    sends,
    opened,
    popup,
    auth,
    bounce(recipient: string) {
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
    },
    disconnect() {
      ready = false;
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "gmail",
      });
    },
    complete() {
      completions.set(attempt, connectionId);
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "gmail",
      });
    },
  };
}

const enableBounceChecks = "Enable bounce checks";

test("leaving a sent card cancels its pending bounce lookup even when read approval hides recipients", async () => {
  const id = crypto.randomUUID();
  const draft = gmailDraft({
    status: "sent",
    sentGmailMessageId: "sent-1",
    sentAt: new Date(now()).toISOString(),
    detailAvailable: false,
    gmailReview: "approval",
    to: [],
    bounces: [
      {
        recipient: "reviewer@example.com",
        reason: "address_not_found",
        bouncedAt: new Date(now()).toISOString(),
      },
    ],
  });
  mockMailDrafts(new Map([[id, draft]]));
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    mailContract.gmailBounceAccess,
    async ({ request, respond }) => {
      if (!started.settled()) {
        started.resolve(request.signal);
      }
      await release.promise;
      return respond(200, { kind: "ready" });
    },
  );
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const request = await started.promise;
  try {
    expect(mailCard("Open sent email: " + draft.subject)).toBeDefined();
    expect(request.aborted).toBeFalsy();
    click(screen.getByText("New chat", { selector: "a span" }));
    await waitFor(() => {
      expect(request.aborted).toBeTruthy();
    });
  } finally {
    release.resolve();
  }
});

test.each(["off", "historical", "all bounced", "no sent ID"] as const)(
  "no bounce permission lookup on an ineligible sent card (%s)",
  async (scenario) => {
    const id = crypto.randomUUID();
    const sentAt = new Date(
      now() - (scenario === "historical" ? 24 * 3_600_000 : 0),
    ).toISOString();
    const draft = gmailDraft({
      status: "sent",
      sentGmailMessageId: scenario === "no sent ID" ? undefined : "sent-1",
      sentAt,
      cc: scenario === "all bounced" ? [] : ["remaining@example.com"],
      bounces: [
        {
          recipient: "REVIEWER@example.com",
          reason: "address_not_found",
          bouncedAt: sentAt,
        },
      ],
    });
    mockMailDrafts(new Map([[id, draft]]));
    const requests: unknown[] = [];
    context.mocks.api(mailContract.gmailBounceAccess, ({ body, respond }) => {
      requests.push(body);
      return respond(200, { kind: "ready" });
    });
    installCapabilityChat({ events: completedConversation(mailUrl(id)) });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: {
        [FeatureSwitchKey.GoogleOAuthRemediation]: scenario !== "off",
      },
    });
    await readyChat();
    const panel = await openMail("Open sent email: " + draft.subject);
    await closeMail(panel);
    expect(requests).toStrictEqual([]);
    expect(screen.queryByText(enableBounceChecks)).toBeNull();
  },
);

test("a connected Gmail mailbox needs no bounce prompt after sending", async () => {
  const { panel, sends } = await sendForBounceCheck("ready");
  await closeMail(panel);
  expect(mailCard("Open sent email: After sending")).toBeDefined();
  expect(screen.queryByText(enableBounceChecks)).toBeNull();
  expect(sends).toHaveLength(1);
});

test("a partial bounce keeps one recovery action for the remaining recipient on the card and in details", async () => {
  const { panel, sends, opened, popup, auth, bounce, disconnect } =
    await sendForBounceCheck("ready", ["other@example.com"]);
  await closeMail(panel);
  const card = await screen.findByTestId("mail-draft-card-shell");
  bounce("reviewer@example.com");
  await within(card).findByText("Bounced");
  expect(screen.queryByText(enableBounceChecks)).toBeNull();

  disconnect();
  await within(card).findByText(enableBounceChecks);
  expect(screen.getAllByText(enableBounceChecks)).toHaveLength(1);
  const details = await openMail("Open sent email: After sending");
  const enable = await within(details).findByText(enableBounceChecks);
  expect(screen.getAllByText(enableBounceChecks)).toHaveLength(1);
  expect(
    within(details).getByText("reviewer@example.com · Address not found"),
  ).toBeInTheDocument();
  expect(opened.calls).toHaveLength(0);
  click(enable);
  await waitFor(() => {
    expect(popup.location.href).toBe(auth);
  });
  expect(enable).toHaveAttribute("aria-disabled", "true");
  click(enable);
  popup.close();
  await waitFor(() => {
    expect(enable).not.toHaveAttribute("aria-busy", "true");
  });
  expect(opened.calls).toHaveLength(1);

  bounce("OTHER@example.com");
  await within(details).findByText("OTHER@example.com · Address not found");
  expect(screen.queryByText(enableBounceChecks)).toBeNull();
  await closeMail(details);
  expect(within(card).getByText("Bounced")).toBeInTheDocument();
  expect(screen.queryByText(enableBounceChecks)).toBeNull();
  expect(sends).toHaveLength(1);
});

test("the sent card offers one bounce action and updates it as the Gmail grant changes", async () => {
  const { panel, opened, popup, auth, complete, disconnect, sends } =
    await sendForBounceCheck("add");
  await within(panel).findByText(enableBounceChecks);
  expect(within(panel).queryByLabelText("Not now")).toBeNull();
  expect(screen.getAllByText(enableBounceChecks)).toHaveLength(1);
  await closeMail(panel);
  const card = await screen.findByTestId("mail-draft-card-shell");
  const enable = await within(card).findByText(enableBounceChecks);
  expect(enable).toHaveAccessibleDescription(
    "planner@example.com will stay connected to Okou.",
  );
  expect(queryAllByRoleFast("button", card)).toHaveLength(2);
  enable.focus();
  await userEvent.setup().keyboard("{Enter}");
  await waitFor(() => {
    return expect(popup.location.href).toBe(auth);
  });
  expect(enable).toHaveAttribute("aria-busy", "true");
  expect(enable).toHaveAttribute("aria-disabled", "true");
  expect(screen.queryByTestId("mail-draft-sidebar")).toBeNull();
  complete();
  await screen.findByText(
    "I’ll check for delivery failures at the next scheduled check.",
  );
  expect(screen.queryByText(enableBounceChecks)).toBeNull();
  disconnect();
  await within(card).findByText(enableBounceChecks);
  expect(opened.calls).toHaveLength(1);
  expect(sends).toHaveLength(1);
  expect(mailCard("Open sent email: After sending")).toBeDefined();
});

test("closing Google leaves the bounce option available without another send", async () => {
  const { panel, popup, auth, sends } = await sendForBounceCheck("add");
  const enable = await within(panel).findByText(enableBounceChecks);
  click(enable);
  await waitFor(() => {
    return expect(popup.location.href).toBe(auth);
  });
  popup.close();
  await waitFor(() => {
    expect(enable).not.toHaveAttribute("aria-busy", "true");
    expect(enable).not.toHaveAttribute("aria-disabled", "true");
  });
  expect(sends).toHaveLength(1);
  expect(within(panel).getByText("Sent")).toBeInTheDocument();
});

test.each(["add", "reconnect", "wrong"] as const)(
  "bounce checks require a verified Gmail grant after sending (%s)",
  async (scenario) => {
    const { panel, opened, popup, auth, complete, sends } =
      await sendForBounceCheck(scenario);
    const enable = await within(panel).findByText(enableBounceChecks);
    expect(
      within(panel).getByText(
        "planner@example.com will stay connected to Okou.",
      ),
    ).toBeInTheDocument();
    click(enable);
    await waitFor(() => {
      return expect(popup.location.href).toBe(auth);
    });
    complete();
    await screen.findByText(
      scenario === "wrong"
        ? "I couldn’t confirm access to planner@example.com. Your email has already been sent."
        : "I’ll check for delivery failures at the next scheduled check.",
    );
    expect(screen.queryAllByText(enableBounceChecks)).toHaveLength(
      scenario === "wrong" ? 1 : 0,
    );
    expect(opened.calls).toHaveLength(1);
    expect(sends).toHaveLength(1);
  },
);

test("A delivery failure updates the single email chat card and its details", async () => {
  const id = "a0000000-0000-4000-a000-000000000720";
  const draft = gmailDraft({
    status: "sent",
    subject: "Delivery review",
    bounces: [],
  });
  const drafts = new Map([[id, draft]]);
  mockMailDrafts(drafts);
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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
      mailDraftUrl: mailUrl(replyId),
      mailDraft: sent,
    });
  });
  installCapabilityChat({
    events: completedConversation(
      mailUrl(originalId) + "\n\n" + mailUrl(replyId),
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
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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

test("Switching drafts cancels a late attachment read and opens the new draft’s same-named file", async () => {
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
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.http.post(
    /\/gmail-attachments\/content$/u,
    async ({ request }) => {
      const old = new URL(request.url).pathname.includes(first);
      if (old) {
        started.resolve(request.signal);
        await release.promise;
      }
      return new HttpResponse(
        new Blob([old ? "Old project notes" : "Final results"]),
        { headers: { "Content-Type": "application/octet-stream" } },
      );
    },
  );
  installCapabilityChat({
    events: completedConversation(`${mailUrl(first)}\n\n${mailUrl(second)}`),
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
  const request = await started.promise;
  try {
    expect(request.aborted).toBeFalsy();
    await openMail("Open draft email: Results");
    await screen.findByRole("heading", { name: "Results" });
    const results = screen.getByTestId("mail-draft-sidebar");
    expect(request.aborted).toBeTruthy();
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
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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
  await expect(
    within(details).findByRole("img", { name: "Okou logo" }),
  ).resolves.toHaveAttribute("src", expect.stringMatching(/^blob:/u));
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
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [
        artifactSummary(crypto.randomUUID(), "file", "Keep this row"),
      ],
      nextCursor: null,
    });
  });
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
      mailDraftUrl: mailUrl(id),
      mailDraft: draft,
    });
  });
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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
        `${mailUrl(id.toUpperCase())}\n\n${mailUrl(otherId)}`,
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
      mailDraftUrl: mailUrl(id),
      mailDraft: sent,
    });
  });
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const details = await openMail("Open draft email: " + draft.subject);
  await waitFor(() => {
    expect(action("Send", details)).toBeEnabled();
  });
  click(action("Send", details));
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
      `${mailUrl(firstId)}\n\n${mailUrl(secondId)}`,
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
      mailDraftUrl: mailUrl(params.mailDraftId),
      mailDraft: sent,
    });
  });
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    drafts.delete(params.mailDraftId);
    return respond(204);
  });
  installCapabilityChat({
    events: completedConversation(
      `${mailUrl(launchId)}\n\n${mailUrl(vendorId)}`,
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  const launch = await openMail("Open draft email: Launch approval");

  click(action("Send", launch));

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
        mailDraftUrl: mailUrl(id),
        mailDraft: sent,
      });
    });
    installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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
        mailUrl(id(41)),
        `Please review [the launch draft](${mailUrl(id(42))}) and **[the vendor note](${mailUrl(id(43))})**.`,
        "| Mail | Owner |\n| --- | --- |",
        `| [Budget mail](${mailUrl(id(44))}) | Finance |`,
        `- Follow up with [the list mail](/mail/drafts/${id(45)})`,
        `> Quoted: ${mailUrl(id(46))}`,
        `Bare: ${mailUrl(id(47))} done`,
        `请查看 ${mailUrl(id(48))}。然后确认内容。`,
        `\`${mailUrl(id(49))}\``,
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
  // Only the standalone URL becomes a card; inline links stay links.
  expect(
    queryAllByRoleFast("button").filter((button) => {
      return button.getAttribute("aria-label")?.startsWith("Open draft email:");
    }),
  ).toHaveLength(1);
  const chatPath = location.pathname;

  for (const [label, subject] of [
    ["the launch draft", "Launch draft"],
    ["the vendor note", "Vendor note"],
    ["Budget mail", "Budget review"],
    ["the list mail", "List follow-up"],
    [mailUrl(id(46)), "Quoted reply"],
    [mailUrl(id(47)), "Bare link mail"],
    [mailUrl(id(48)), "Chinese sentence mail"],
  ] as const) {
    const link = queryAllByRoleFast("link", transcript).find((candidate) => {
      return candidate.textContent?.trim() === label;
    });
    if (!link) {
      throw new Error(`Expected the mail link ${label}`);
    }
    click(link);
    const details = await screen.findByTestId("mail-draft-sidebar");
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

test.each([
  ["DENY_ONCE", "Send to reviewer@example.com?"],
  [
    "ALLOW_ONCE",
    "To: reviewer@example.com\n\nSubject: Release review\n\nBody:\nPlease check the dates.",
  ],
] as const)(
  "the Gmail panel requires a fresh send action after %s ends a review",
  async (choice, message) => {
    const id = crypto.randomUUID();
    const draft = gmailDraft({
      subject: "Release review",
      body: "Please check the dates.",
    });
    const drafts = new Map([[id, draft]]);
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
    const panel = await openMail("Open draft email: Release review");
    click(action("Send", panel));
    await within(panel).findByText(
      choice === "DENY_ONCE" ? message : "Send email?",
    );
    expect(
      within(panel).getByText(/Please check the dates\./u),
    ).toBeInTheDocument();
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
    installCapabilityChat({ events: completedConversation(mailUrl(id)) });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
    });
    await readyChat();
    const panel = await openMail("Open draft email: Release review");
    click(action("Send", panel));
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
    const panel = await openMail("Open draft email: Release notes");
    click(action("Send", panel));
    await within(panel).findByText("Allow Okou to send this email via Gmail?");
    expect(
      within(panel).getByText(
        "Your organization requires approval for external mail.",
      ),
    ).toBeInTheDocument();
    const scope = within(panel).getByLabelText("Permission scope");
    expect(scope).toHaveTextContent("Just once");
    click(scope);
    const options = within(await screen.findByRole("listbox"));
    expect(
      options.getByText(`Always allow for ${audience} only`),
    ).toBeInTheDocument();
    expect(
      options.getByText("Always allow for any recipient"),
    ).toBeInTheDocument();
    click(options.getByText(label));
    expect(scope).toHaveTextContent(label);
    click(labelledButton("Allow and continue", panel));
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
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
  await readyChat();
  const panel = await openMail("Open draft email: Release notes");
  click(action("Send", panel));
  await within(panel).findByText("Read an email draft");
  click(within(panel).getByLabelText("Permission scope"));
  const list = within(await screen.findByRole("listbox"));
  expect(
    list.getByText("Always allow Okou to read email drafts"),
  ).toBeInTheDocument();
  expect(list.queryByText("Always allow for any recipient")).toBeNull();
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
      mailDraftUrl: mailUrl(id),
      mailDraft: gmailDraft({ subject: "Recovered draft" }),
    });
  });
  installCapabilityChat({ events: completedConversation(mailUrl(id)) });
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
