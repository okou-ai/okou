import { confirmMailAction } from "../../okou-page/__tests__/chat-capability-mail-test-helpers.ts";
import {
  mockReview,
  reviewId,
} from "../../okou-page/__tests__/chat-action-fixture.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { HttpResponse } from "msw";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { cleanup, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, test, vi } from "vitest";
import { desktop } from "../../okou-page/__tests__/desktop-chat-test-helpers.ts";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { browserAuthMethod } from "../../okou-page/__tests__/chat-capability-connector-test-helpers.ts";
import {
  publicStatusItem,
  mockOAuthCompletions,
} from "../../okou-page/__tests__/connector-page-test-helpers.ts";

const context = testContext();
const DRAFT_ID = "a0000000-0000-4000-a000-000000000f01";
const DRAFT_PATH = "/actions/" + reviewId;
beforeEach(() => {
  mockReview(context, {
    actionType: "email.review",
    arguments: { draftId: DRAFT_ID },
  });
});
const TIMESTAMP = "2026-11-20T08:00:00.000Z";
const UNAVAILABLE = "This email is no longer available.";

function gmailDraft(overrides: Partial<MailDraft> = {}): MailDraft {
  return {
    provider: "gmail",
    version: 3,
    gmailDraftId: "draft-budget",
    gmailThreadId: "thread-budget",
    gmailMessageId: "message-budget",
    status: "draft",
    detailAvailable: true,
    from: "planner@example.com",
    to: ["finance@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: "Budget review",
    body: "The revised budget is attached.",
    createdAt: TIMESTAMP,
    updatedAt: TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

function outlookDraft(overrides: Partial<MailDraft> = {}): MailDraft {
  return {
    provider: "outlook",
    version: 3,
    outlookMessageId: "outlook-message-budget",
    outlookConversationId: "outlook-conversation-budget",
    outlookWebLink: "https://outlook.office.test/mail/budget",
    status: "draft",
    detailAvailable: true,
    from: "planner@example.com",
    to: ["finance@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: "Budget review",
    body: "The revised budget is attached.",
    createdAt: TIMESTAMP,
    updatedAt: TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

/** The API's copy of the standalone draft; null once it is gone. */
function mockDraft(initial: MailDraft): { draft: MailDraft | null } {
  const server: { draft: MailDraft | null } = { draft: initial };
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    if (!server.draft || params.mailDraftId !== DRAFT_ID) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft not found" },
      });
    }
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: `http://localhost${DRAFT_PATH}`,
      mailDraft: server.draft,
    });
  });
  return server;
}

function button(name: string): HTMLElement | undefined {
  return queryAllByRoleFast("button").find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
}

async function findEnabledButton(name: string): Promise<HTMLElement> {
  return await waitFor(() => {
    const found = button(name);
    expect(found).toBeEnabled();
    expect(found).not.toHaveAttribute("aria-disabled", "true");
    expect(found).not.toHaveAttribute("aria-busy", "true");
    return found as HTMLElement;
  });
}

async function pdfButton(filename: string) {
  return await waitFor(() => {
    const button = queryAllByRoleFast("button").find((candidate) => {
      return (
        candidate.getAttribute("aria-label") ===
        `Open pdf preview for ${filename}`
      );
    });
    if (!button) {
      throw new Error(`Expected a PDF preview for ${filename}`);
    }
    return button;
  });
}

function providerLink(provider: string): HTMLElement | undefined {
  return queryAllByRoleFast("link").find((candidate) => {
    return candidate.textContent?.trim() === `Open in ${provider}`;
  });
}

async function openDraftPage(): Promise<void> {
  await setupPage({ context, path: DRAFT_PATH });
}

test("Sending from the standalone page shows the sent email on the same URL", async () => {
  const server = mockDraft(gmailDraft());
  context.mocks.api(mailContract.sendDraft, ({ respond }) => {
    server.draft = gmailDraft({
      status: "sent",
      sentGmailMessageId: "sent-budget",
      sentAt: TIMESTAMP,
    });
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: `http://localhost${DRAFT_PATH}`,
      mailDraft: server.draft,
    });
  });
  await openDraftPage();
  await expect(screen.findByText("Budget review")).resolves.toBeInTheDocument();

  click(await findEnabledButton("Send"));
  await confirmMailAction();

  await waitFor(() => {
    expect(button("Send")).toBeUndefined();
  });
  expect(screen.getByText("Sent")).toBeInTheDocument();
  expect(queryAllByRoleFast("button")).toStrictEqual([]);
  expect(window.location.pathname).toBe(DRAFT_PATH);
  expect(providerLink("Gmail")).toHaveAttribute(
    "href",
    "https://mail.google.com/mail/?authuser=planner%40example.com#all/thread-budget",
  );
});

test("A sent email shows its bounce status when a recipient fails delivery", async () => {
  const server = mockDraft(
    gmailDraft({
      status: "sent",
      sentGmailMessageId: "sent-budget",
      sentAt: TIMESTAMP,
      to: ["finance@example.com", "invalid@example.com"],
      bounces: [],
    }),
  );
  await openDraftPage();
  await expect(screen.findByText("Sent")).resolves.toBeInTheDocument();

  server.draft = gmailDraft({
    ...server.draft,
    bounces: [
      {
        recipient: "invalid@example.com",
        reason: "address_not_found",
        bouncedAt: TIMESTAMP,
      },
    ],
  });
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `mailDraftChanged:${DRAFT_ID}`,
  );

  await expect(screen.findByText("Bounced")).resolves.toBeInTheDocument();
  expect(screen.queryByText("Sent")).not.toBeInTheDocument();
  // Only the failed recipient is named, with its reason.
  expect(
    screen.getByText("invalid@example.com · Address not found"),
  ).toBeInTheDocument();
  expect(screen.queryByText(/finance@example\.com · /)).not.toBeInTheDocument();
  expect(providerLink("Gmail")).toBeInTheDocument();
});

function bounce(
  recipient: string,
  reason: "address_not_found" | "mailbox_full",
) {
  return { recipient, reason, bouncedAt: TIMESTAMP } as const;
}

test("A long bounce list keeps two lines and folds the rest", async () => {
  mockDraft(
    gmailDraft({
      status: "sent",
      sentGmailMessageId: "sent-budget",
      sentAt: TIMESTAMP,
      to: ["a@example.com", "b@example.com", "c@example.com"],
      cc: ["d@example.com", "e@example.com"],
      bounces: [
        bounce("a@example.com", "address_not_found"),
        bounce("b@example.com", "mailbox_full"),
        bounce("c@example.com", "address_not_found"),
        bounce("d@example.com", "address_not_found"),
      ],
    }),
  );
  await openDraftPage();

  await expect(
    screen.findByText("a@example.com · Address not found"),
  ).resolves.toBeVisible();
  expect(screen.getByText("b@example.com · Mailbox full")).toBeVisible();
  expect(screen.getByText("2 more bounced addresses")).toBeVisible();
  expect(
    screen.getByText("c@example.com · Address not found"),
  ).not.toBeVisible();
  expect(
    screen.getByText("d@example.com · Address not found"),
  ).not.toBeVisible();
});

test("An email every recipient of which bounced shows one summary line", async () => {
  mockDraft(
    gmailDraft({
      status: "sent",
      sentGmailMessageId: "sent-budget",
      sentAt: TIMESTAMP,
      to: ["a@example.com", "b@example.com"],
      cc: ["c@example.com"],
      bcc: ["d@example.com"],
      bounces: [
        bounce("a@example.com", "address_not_found"),
        bounce("B@example.com", "address_not_found"),
        bounce("c@example.com", "address_not_found"),
        bounce("d@example.com", "address_not_found"),
      ],
    }),
  );
  await openDraftPage();

  await expect(
    screen.findByText("All 4 recipients bounced · Address not found"),
  ).resolves.toBeVisible();
  expect(screen.getByText("Show addresses")).toBeVisible();
  expect(
    screen.getByText("a@example.com · Address not found"),
  ).not.toBeVisible();
});

test("Deleting from the standalone page removes the email without opening a chat", async () => {
  const server = mockDraft(gmailDraft());
  context.mocks.api(mailContract.deleteDraft, ({ respond }) => {
    server.draft = null;
    return respond(204);
  });
  await openDraftPage();
  await expect(screen.findByText("Budget review")).resolves.toBeInTheDocument();

  click(await findEnabledButton("Delete"));
  await confirmMailAction(false);

  await expect(screen.findByText(UNAVAILABLE)).resolves.toBeInTheDocument();
  expect(screen.queryByText("Budget review")).not.toBeInTheDocument();
  expect(window.location.pathname).toBe(DRAFT_PATH);
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
});

test("An uncertain Outlook send offers a status check without resending", async () => {
  const server = mockDraft(outlookDraft());
  context.mocks.api(mailContract.sendDraft, ({ respond }) => {
    // Outlook accepted the request but has not confirmed delivery.
    server.draft = outlookDraft({ status: "sending" });
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: `http://localhost${DRAFT_PATH}`,
      mailDraft: server.draft,
    });
  });
  await openDraftPage();
  await expect(screen.findByText("Budget review")).resolves.toBeInTheDocument();

  click(await findEnabledButton("Send"));
  await confirmMailAction();

  await expect(
    screen.findByText(
      "Sending could not be confirmed. Check Outlook before trying again.",
    ),
  ).resolves.toBeInTheDocument();
  const refresh = await findEnabledButton("Refresh status");
  expect(button("Send")).toBeUndefined();

  server.draft = outlookDraft({ status: "sent", sentAt: TIMESTAMP });
  click(refresh);

  await waitFor(() => {
    expect(button("Refresh status")).toBeUndefined();
  });
  expect(screen.getByText("Sent")).toBeInTheDocument();
  expect(button("Send")).toBeUndefined();
  expect(
    screen.queryByText(
      "Sending could not be confirmed. Check Outlook before trying again.",
    ),
  ).not.toBeInTheDocument();
});

test("An inaccessible mail link cannot expose email actions", async () => {
  mockDraft(gmailDraft());

  await setupPage({
    context,
    path: mockReview(context, {
      actionType: "email.review",
      arguments: { draftId: "a0000000-0000-4000-a000-000000000f07" },
    }),
  });

  await expect(screen.findByText(UNAVAILABLE)).resolves.toBeInTheDocument();
  expect(queryAllByRoleFast("button")).toStrictEqual([]);
});

test("A draft whose Gmail access expired reopens once Gmail is reconnected", async () => {
  const server = mockDraft(
    gmailDraft({
      accessStatus: "reconnect",
      reconnectConnectionId: "e0000000-0000-4000-a000-000000000f09",
    }),
  );
  await openDraftPage();

  await expect(
    screen.findByText(
      "You no longer have permission to access this email. Reconnect Gmail to continue.",
    ),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Budget review")).not.toBeInTheDocument();

  // Gmail is reconnected elsewhere and the API announces the change.
  server.draft = gmailDraft({ accessStatus: "ready" });
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "gmail" });

  await expect(screen.findByText("Budget review")).resolves.toBeInTheDocument();
  expect(
    screen.queryByText(
      "You no longer have permission to access this email. Reconnect Gmail to continue.",
    ),
  ).not.toBeInTheDocument();
});

test("Reconnect Gmail opens the linked MCP account and reloads the review on its connection event", async () => {
  const connectorSlug = "google-gmail-mcp";
  const connectionId = crypto.randomUUID();
  const server = mockDraft(
    gmailDraft({
      connectorSlug,
      accessStatus: "reconnect",
      reconnectConnectionId: connectionId,
    }),
  );
  const connector = publicStatusItem({
    connectorSlug,
    label: "Gmail",
    authMethods: [browserAuthMethod()],
    singleAuthCodeAuthMethodId: "oauth",
  });
  context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
    return params.connectorSlug === connectorSlug
      ? respond(200, { connector })
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Connector not found" },
        });
  });
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  context.mocks.browser.open(popup);
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(connectionId);
      return respond(
        200,
        connectorAccountFixture(
          { kind: "builtin", connectorSlug },
          { id: connectionId, connectionStatus: "reconnect-required" },
        ),
      );
    },
  );
  const destination = "https://provider.example.org/oauth/gmail-mcp";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, params, respond }) => {
      expect(params.connectorSlug).toBe(connectorSlug);
      expect(body.account).toStrictEqual({ intent: "reconnect", connectionId });
      return respond(200, {
        authorizationUrl: destination,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await openDraftPage();
  const reconnect = await findEnabledButton("Reconnect Gmail");
  click(reconnect);
  await waitFor(() => {
    expect(popup.location.href).toBe(destination);
  });
  server.draft = gmailDraft({ connectorSlug, accessStatus: "ready" });
  context.mocks.ably.trigger("connector:changed", { connectorSlug });
  await expect(screen.findByText("Budget review")).resolves.toBeInTheDocument();
  popup.close();
});

function mockMailboxScopeChange() {
  const connectorSlug = "google-gmail-mcp";
  const connectionId = crypto.randomUUID();
  mockDraft(
    gmailDraft({
      connectorSlug,
      accessStatus: "reconnect",
      reconnectConnectionId: connectionId,
    }),
  );
  const connector = publicStatusItem({
    connectorSlug,
    label: "Gmail",
    authMethods: [browserAuthMethod()],
    singleAuthCodeAuthMethodId: "oauth",
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector });
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(connectionId);
      return respond(
        200,
        connectorAccountFixture(
          { kind: "builtin", connectorSlug },
          {
            id: connectionId,
            displayName: "Project mail",
            isDefault: false,
            scopeMismatch: true,
          },
        ),
      );
    },
  );
  context.mocks.api(
    connectorAccountsContract.scopeDiff,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(connectionId);
      return respond(200, {
        addedScopes: ["gmail.readonly"],
        removedScopes: [],
        currentScopes: ["gmail.readonly"],
        storedScopes: [],
      });
    },
  );
  return connectionId;
}

test("Mail recovery reviews the selected mailbox scopes before starting authorization", async () => {
  mockMailboxScopeChange();
  let starts = 0;
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    starts++;
    return respond(200, {
      authorizationUrl: "https://example.org/authorize",
      oauthAttemptId: crypto.randomUUID(),
    });
  });
  const placeholder = context.mocks.browser.authWindow();
  context.mocks.browser.open(placeholder);
  await openDraftPage();
  click(await findEnabledButton("Reconnect Gmail"));
  await screen.findByText("gmail.readonly");
  expect(screen.getByText("Project mail")).toBeInTheDocument();
  expect(placeholder.closed).toBeTruthy();
  click(await findEnabledButton("Cancel"));
  expect(starts).toBe(0);
  await expect(findEnabledButton("Reconnect Gmail")).resolves.toBeEnabled();
});

test("Desktop opens the system browser only after reviewing the mailbox permissions", async () => {
  const connectionId = mockMailboxScopeChange();
  const attemptId = crypto.randomUUID();
  const url = "https://example.org/authorize";
  const open = vi
    .fn<(id: string, url: string) => Promise<null>>()
    .mockResolvedValue(null);
  desktop(undefined, undefined, {
    open,
    cancel: vi.fn<(id: string) => void>(),
  });
  const popup = context.mocks.browser.open(null);
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, respond }) => {
      expect(body.account).toStrictEqual({ intent: "reconnect", connectionId });
      return respond(200, { authorizationUrl: url, oauthAttemptId: attemptId });
    },
  );
  await openDraftPage();
  click(await findEnabledButton("Reconnect Gmail"));
  await screen.findByText("gmail.readonly");
  expect(screen.getByText("Project mail")).toBeInTheDocument();
  expect(open).not.toHaveBeenCalled();
  click(await findEnabledButton("Reconnect"));
  await waitFor(() => {
    expect(open).toHaveBeenCalledWith(attemptId, url);
  });
  expect(popup.calls).toStrictEqual([]);
  await expect(findEnabledButton("Reconnect Gmail")).resolves.toBeEnabled();
});

test("A Gmail connection timeout lets the user retry the read in place", async () => {
  const id = DRAFT_ID;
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
      mailDraftUrl: `http://localhost${DRAFT_PATH}`,
      mailDraft: gmailDraft({ subject: "Recovered draft" }),
    });
  });
  await openDraftPage();
  for (const expected of [1, 2]) {
    await screen.findByText("Gmail took too long to respond.");
    expect(reads).toBe(expected);
    click(await findEnabledButton("Try again"));
  }
  await screen.findByText("Recovered draft");
  expect(reads).toBe(3);
});

function googlePrompt(message: string) {
  return {
    requestId: crypto.randomUUID(),
    payload: {
      v: 1 as const,
      source: "gmail",
      message,
      requestedSchema: {
        type: "object" as const,
        required: ["approval_choice"],
        properties: {
          approval_choice: {
            type: "string" as const,
            title: "Allow once?",
            enum: ["ALLOW_ONCE", "DENY_ONCE"],
            enumNames: ["Allow once", "Deny"],
          },
        },
      },
    },
  };
}

function openReviewedPage(runtime = context) {
  return setupPage({
    context: runtime,
    path: DRAFT_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: true },
  });
}

function staleSend() {
  return {
    error: {
      code: "BAD_REQUEST",
      message:
        "This review expired or the message changed. Refresh it before continuing.",
    },
  };
}

test.each(["expired", "edited"])(
  "a stale Gmail send refreshes the %s draft and waits for a new Send",
  async (scenario) => {
    const sentry = context.mocks.sentry();
    initSentry();
    const refresh = context.mocks.deferred<void>();
    const prompt = googlePrompt("Allow this email to be sent?");
    const original = gmailDraft({ gmailReview: "ready" });
    const updated = gmailDraft({
      gmailReview: "ready",
      gmailMessageId: "updated-revision",
      body: "The budget has changed.",
    });
    const writes: unknown[] = [];
    let stale = false;
    context.mocks.api(mailContract.getDraft, async ({ respond }) => {
      if (stale) {
        await refresh.promise;
      }
      return respond(200, {
        mailDraftId: DRAFT_ID,
        mailDraftUrl: "http://localhost" + DRAFT_PATH,
        mailDraft: stale && scenario === "edited" ? updated : original,
      });
    });
    context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
      writes.push(body);
      if (stale) {
        return respond(202, googlePrompt("Approve the new send?"));
      }
      if (scenario === "expired" && !body.answer) {
        return respond(202, prompt);
      }
      stale = true;
      return respond(400, staleSend());
    });
    await openReviewedPage();
    click(await findEnabledButton("Send"));
    await confirmMailAction();
    if (scenario === "expired") {
      click(await findEnabledButton("Allow once"));
    }
    try {
      await screen.findByText("We’re refreshing the draft without sending it.");
      expect(
        screen.getByText("The revised budget is attached."),
      ).toBeInTheDocument();
      expect(button("Send")).toBeDisabled();
      expect(button("Move to Trash")).toBeDisabled();
    } finally {
      refresh.resolve();
    }
    await screen.findByText("We refreshed the draft without sending it.");
    expect(
      screen.getByText("Your approval expired or the draft changed."),
    ).toBeInTheDocument();
    expect(
      screen.getByText(scenario === "edited" ? updated.body : original.body),
    ).toBeInTheDocument();
    const send = await findEnabledButton("Send");
    expect(button("Try again")).toBeUndefined();
    expect(sentry.reports).toStrictEqual([]);
    expect(writes).toStrictEqual(
      scenario === "expired"
        ? [
            { messageId: "message-budget" },
            {
              messageId: "message-budget",
              answer: { requestId: prompt.requestId, choice: "ALLOW_ONCE" },
            },
          ]
        : [{ messageId: "message-budget" }],
    );
    click(send);
    await confirmMailAction();
    await screen.findByText("Approve the new send?");
    expect(writes.at(-1)).toStrictEqual({
      messageId: scenario === "edited" ? "updated-revision" : "message-budget",
    });
  },
);

test("retrying a failed Gmail refresh only reads the draft", async () => {
  let timeout = false;
  const writes: string[] = [];
  context.mocks.api(mailContract.getDraft, ({ respond }) => {
    if (timeout) {
      return respond(409, {
        error: { code: "GMAIL_DRAFT_READ_TIMEOUT", message: "Read timed out" },
      });
    }
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: "http://localhost" + DRAFT_PATH,
      mailDraft: gmailDraft({ gmailReview: "ready" }),
    });
  });
  context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
    writes.push(body.messageId);
    timeout = true;
    return respond(400, staleSend());
  });
  await openReviewedPage();
  click(await findEnabledButton("Send"));
  await confirmMailAction();
  await screen.findByText(
    "The email wasn’t sent and the draft couldn’t be refreshed.",
  );
  expect(
    screen.getByText("The revised budget is attached."),
  ).toBeInTheDocument();
  expect(button("Send")).toBeUndefined();
  expect(button("Move to Trash")).toBeDisabled();
  timeout = false;
  const retry = await findEnabledButton("Try again");
  retry.focus();
  await userEvent.keyboard("{Enter}");
  await screen.findByText("We refreshed the draft without sending it.");
  await findEnabledButton("Send");
  expect(writes).toStrictEqual(["message-budget"]);
});

test("a missing draft replaces the rejected preview instead of offering a retry", async () => {
  const server = mockDraft(gmailDraft({ gmailReview: "ready" }));
  context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
    server.draft = null;
    return respond(400, staleSend());
  });
  await openDraftPage();
  click(await findEnabledButton("Send"));
  await confirmMailAction();
  await screen.findByText(UNAVAILABLE);
  expect(screen.queryByText("Budget review")).not.toBeInTheDocument();
  expect(button("Send")).toBeUndefined();
  expect(button("Try again")).toBeUndefined();
});

test("a stale send cannot reuse read access or turn a fresh read into a send", async () => {
  const server = mockDraft(gmailDraft({ gmailReview: "ready" }));
  const writes: string[] = [];
  context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
    writes.push(body.messageId);
    server.draft = gmailDraft({
      gmailReview: "approval",
      detailAvailable: false,
      body: "",
    });
    return respond(400, staleSend());
  });
  context.mocks.api(mailContract.readReviewedDraft, ({ body, respond }) => {
    if (!body.answer) {
      return respond(202, googlePrompt("Allow access to the revised draft?"));
    }
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: "http://localhost" + DRAFT_PATH,
      mailDraft: gmailDraft({ gmailReview: "ready", body: "New budget." }),
    });
  });
  await openReviewedPage();
  click(await findEnabledButton("Send"));
  await confirmMailAction();
  await screen.findByText(
    "Your email wasn’t sent. Google needs your permission to refresh the draft.",
  );
  expect(
    screen.queryByText("The revised budget is attached."),
  ).not.toBeInTheDocument();
  expect(button("Send")).toBeUndefined();
  click(await findEnabledButton("Review access"));
  click(await findEnabledButton("Allow once"));
  await screen.findByText("New budget.");
  await findEnabledButton("Send");
  expect(writes).toStrictEqual(["message-budget"]);
});

test.each([
  "Gmail could not verify the draft. Review it in Gmail.",
  "Gmail rejected this send. Review the draft in Gmail.",
])("a real Gmail send failure is still reported: %s", async (message) => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockDraft(gmailDraft({ gmailReview: "ready" }));
  context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
    return respond(400, { error: { code: "BAD_REQUEST", message } });
  });
  await openReviewedPage();
  click(await findEnabledButton("Send"));
  await confirmMailAction();
  await waitFor(() => {
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({ message }),
      }),
    );
  });
  expect(
    screen.queryByText("Your approval expired or the draft changed."),
  ).not.toBeInTheDocument();
});

test("a Gmail reply with no files has no attachment section before sending, after sending or on reload", async () => {
  const reply = {
    gmailReview: "ready" as const,
    gmailAttachmentMetadata: [],
    body: "Approved, thank you.",
  };
  const server = mockDraft(gmailDraft(reply));
  context.mocks.api(mailContract.sendReviewedDraft, ({ respond }) => {
    server.draft = gmailDraft({
      ...reply,
      status: "sent",
      sentGmailMessageId: "sent-reply",
      sentAt: TIMESTAMP,
    });
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: "http://localhost" + DRAFT_PATH,
      mailDraft: server.draft,
    });
  });
  const first = createTestRuntime(context);
  installPlatformLifecycle(first.signal);
  await openReviewedPage(first);
  await screen.findByText("Approved, thank you.");
  expect(button("Load attachments")).toBeUndefined();
  click(await findEnabledButton("Send"));
  await confirmMailAction();
  await screen.findByText("Sent");
  expect(button("Load attachments")).toBeUndefined();
  expect(screen.queryByText("No attachments")).not.toBeInTheDocument();

  cleanup();
  first.dispose();
  const reloaded = createTestRuntime(context);
  installPlatformLifecycle(reloaded.signal);
  await openReviewedPage(reloaded);
  await screen.findByText("Sent");
  expect(screen.getByText("Approved, thank you.")).toBeInTheDocument();
  expect(button("Load attachments")).toBeUndefined();
  expect(providerLink("Gmail")).toBeInTheDocument();
});

test("a reviewed message keeps its Gmail guidance with remediation off", async () => {
  mockDraft(
    gmailDraft({
      gmailReview: "ready",
      gmailAttachmentMetadata: [],
      status: "sent",
      sentGmailMessageId: "sent-reply",
    }),
  );
  await openDraftPage();
  await screen.findByText("Open Gmail to check or download attachments.");
  expect(providerLink("Gmail")).toBeInTheDocument();
});

test.each([
  {
    source: "incomplete",
    metadata: [{ filename: "invoice.pdf" }, { id: "other" }],
  },
  {
    source: "duplicate",
    metadata: [{ filename: "plan.pdf" }, { filename: "plan.pdf" }],
  },
])(
  "Gmail offers a lookup for $source names instead of an ambiguous preview",
  async ({ metadata }) => {
    mockDraft(
      gmailDraft({ gmailReview: "ready", gmailAttachmentMetadata: metadata }),
    );
    await openReviewedPage();
    await findEnabledButton("Load attachments");
    expect(button("invoice.pdf")).toBeUndefined();
    expect(button("plan.pdf")).toBeUndefined();
  },
);

test("Gmail draft attachments load only on request and the chosen part opens locally", async () => {
  mockDraft(gmailDraft({ gmailReview: "ready" }));
  const requests: unknown[] = [];
  context.mocks.api(
    mailContract.listReviewedGmailAttachments,
    ({ respond, body }) => {
      requests.push(body);
      return respond(200, {
        attachments: ["1", "2"].map((partId) => {
          return {
            filename: "plan.pdf",
            contentType: "application/pdf",
            partId,
            size: 3,
          };
        }),
      });
    },
  );
  context.mocks.http.post(
    /\/gmail-attachments\/content$/u,
    async ({ request }) => {
      requests.push(await request.json());
      return new HttpResponse(new Blob(["PDF"]), {
        headers: { "Content-Type": "application/pdf" },
      });
    },
  );
  await openReviewedPage();
  const load = await findEnabledButton("Load attachments");
  expect(requests).toStrictEqual([]);
  click(load);
  const parts = await screen.findAllByText("plan.pdf");
  expect(parts).toHaveLength(2);
  expect(requests).toStrictEqual([{ messageId: "message-budget" }]);
  // Both parts should open independently, even in reverse order.
  for (const [index, part] of parts.reverse().entries()) {
    click(part);
    await waitFor(() => {
      expect(
        screen.getAllByLabelText("Open pdf preview for plan.pdf"),
      ).toHaveLength(index + 1);
    });
  }
  click(await pdfButton("plan.pdf"));
  await expect(
    screen.findByRole("dialog", { name: "plan.pdf preview" }),
  ).resolves.toBeInTheDocument();
  expect(requests).toStrictEqual([
    { messageId: "message-budget" },
    {
      messageId: "message-budget",
      file: { partId: "2", filename: "plan.pdf" },
    },
    {
      messageId: "message-budget",
      file: { partId: "1", filename: "plan.pdf" },
    },
  ]);
});

test("Gmail drops the old preview when a connector refresh replaces the message with a matching MIME part", async () => {
  const file = { filename: "plan.pdf", partId: "1" };
  const draft = gmailDraft({
    gmailReview: "ready",
    gmailAttachmentMetadata: [file],
  });
  const server = mockDraft(draft);
  const requests: unknown[] = [];
  context.mocks.api(
    mailContract.getReviewedGmailAttachment,
    ({ params, body, respond }) => {
      if (params.mailDraftId !== DRAFT_ID) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Mail draft not found" },
        });
      }
      requests.push(body);
      return respond(200, new Blob(["PDF"], { type: "application/pdf" }));
    },
  );

  await openReviewedPage();
  click(await findEnabledButton(file.filename));
  await pdfButton(file.filename);
  server.draft = gmailDraft({
    gmailReview: "ready",
    gmailMessageId: "revised-message",
    body: "This version has a different attachment.",
    gmailAttachmentMetadata: [file],
  });
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "gmail" });
  await screen.findByText("This version has a different attachment.");
  expect(screen.queryByLabelText("Open pdf preview for plan.pdf")).toBeNull();
  expect(requests).toStrictEqual([{ messageId: "message-budget", file }]);

  click(await findEnabledButton(file.filename));
  await pdfButton(file.filename);
  expect(requests).toStrictEqual([
    { messageId: "message-budget", file },
    { messageId: "revised-message", file },
  ]);
});

test("a temporary attachment list failure allows retry without asking for OAuth", async () => {
  mockDraft(
    gmailDraft({
      gmailReview: "ready",
      gmailAttachmentMetadata: [{ id: "opaque" }],
    }),
  );
  let calls = 0;
  context.mocks.api(
    mailContract.listReviewedGmailAttachments,
    ({ respond }) => {
      calls++;
      if (calls === 1) {
        return respond(503, {
          error: { code: "PROVIDER_UNAVAILABLE", message: "Try again" },
        });
      }
      return respond(200, { attachments: [] });
    },
  );
  await openReviewedPage();
  click(await findEnabledButton("Load attachments"));
  await screen.findByText(/Couldn’t load the attachments/u);
  expect(button("Allow and continue")).toBeUndefined();
  click(await findEnabledButton("Load attachments"));
  await expect(screen.findByText("No attachments")).resolves.toBeVisible();
  expect(button("Load attachments")).toBeUndefined();
});

test("a revised Gmail message requires a fresh preview even for the same attachment name and part", async () => {
  const browser = context.mocks.browser.blobDownload();
  const file = { filename: "plan.png", partId: "1" };
  const server = mockDraft(gmailDraft({ gmailReview: "ready" }));
  context.mocks.api(
    mailContract.listReviewedGmailAttachments,
    ({ respond }) => {
      return respond(200, {
        attachments: [
          { ...file, contentType: "image/png", size: 3 },
          {
            filename: "removed.pdf",
            partId: "2",
            contentType: "application/pdf",
            size: 3,
          },
        ],
      });
    },
  );
  const requests: unknown[] = [];
  context.mocks.http.post(
    /\/gmail-attachments\/content$/u,
    async ({ request }) => {
      requests.push(await request.json());
      return new HttpResponse(
        new Blob([requests.length === 1 ? "old" : "new"]),
        {
          headers: { "Content-Type": "image/png" },
        },
      );
    },
  );
  await openReviewedPage();
  click(await findEnabledButton("Load attachments"));
  await screen.findByText("removed.pdf");
  click(await findEnabledButton(file.filename));
  const original = await screen.findByAltText<HTMLImageElement>(file.filename);
  const originalUrl = original.src;

  server.draft = gmailDraft({
    gmailReview: "ready",
    gmailMessageId: "revised-budget",
    body: "See the new plan.",
    gmailAttachmentMetadata: [file],
  });
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "gmail" });
  await screen.findByText("See the new plan.");
  expect(screen.queryByText("removed.pdf")).not.toBeInTheDocument();
  expect(screen.queryByAltText(file.filename)).not.toBeInTheDocument();
  expect(browser.revokedUrls).toContain(originalUrl);
  expect(requests).toStrictEqual([{ messageId: "message-budget", file }]);
  click(await findEnabledButton(file.filename));
  const revised = await screen.findByAltText<HTMLImageElement>(file.filename);
  await expect(browser.blobForUrl(revised.src)?.text()).resolves.toBe("new");
  expect(requests.at(-1)).toStrictEqual({ messageId: "revised-budget", file });
});

test.each(["add", "reconnect", "cancel"] as const)(
  "Gmail preview asks before OAuth and resumes only the selected sent attachment (%s)",
  async (scenario) => {
    const file = { filename: "invoice.pdf", partId: "3" };
    mockDraft(
      gmailDraft({
        gmailReview: "ready",
        status: "sent",
        sentGmailMessageId: "sent-version",
        connectorSlug: "google-gmail-mcp",
        gmailAttachmentMetadata: [file, { filename: "notes.txt", partId: "4" }],
      }),
    );
    const connectionId = crypto.randomUUID();
    const account =
      scenario === "reconnect"
        ? { intent: "reconnect", connectionId }
        : { intent: "add" };
    const popup = Object.assign(context.mocks.browser.authWindow(), {
      location: { href: "about:blank" },
    });
    const opened = context.mocks.browser.open(popup);
    const attempt = crypto.randomUUID();
    const completions = mockOAuthCompletions(context);
    const authorizationUrl = "https://provider.example.org/oauth/gmail";
    context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
      return respond(200, {
        connector: publicStatusItem({
          connectorSlug: params.connectorSlug,
          label: "Gmail",
          authMethods: [browserAuthMethod()],
          singleAuthCodeAuthMethodId: "oauth",
        }),
      });
    });
    context.mocks.api(
      builtinConnectorOauthStartContract.start,
      ({ params, body, respond }) => {
        expect(params.connectorSlug).toBe("gmail");
        expect(body.account).toStrictEqual(account);
        return respond(200, { authorizationUrl, oauthAttemptId: attempt });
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
    const requests: unknown[] = [];
    context.mocks.http.post(
      /\/gmail-attachments\/content$/u,
      async ({ request }) => {
        requests.push(await request.json());
        if (requests.length === 1) {
          return HttpResponse.json(
            {
              error: { code: "CONFLICT", message: "Connect Gmail" },
              connection: { account, email: "planner@example.com" },
            },
            { status: 409 },
          );
        }
        return new HttpResponse(new Blob(["PDF"]), {
          headers: { "Content-Type": "application/pdf" },
        });
      },
    );
    await openReviewedPage();
    const item = await findEnabledButton("invoice.pdf");
    expect(requests).toStrictEqual([]);
    click(item);
    const connect = await findEnabledButton("Allow and continue");
    const question =
      "I can’t open “invoice.pdf” yet. Can I access Gmail to load it for you?";
    const notice =
      "planner@example.com will stay connected to Okou after you allow access.";
    expect(screen.getByText(question)).toBeInTheDocument();
    expect(screen.getByText(notice)).toBeInTheDocument();
    expect(opened.calls).toHaveLength(0);
    const user = userEvent.setup();
    connect.focus();
    await user.keyboard("{Enter}");
    await waitFor(() => {
      return expect(popup.location.href).toBe(authorizationUrl);
    });
    expect(button("Allow and continue")).toHaveAttribute("aria-busy", "true");
    expect(screen.getByText(question)).toBeInTheDocument();
    expect(screen.getByText(notice)).toBeInTheDocument();
    expect(connect).toHaveFocus();
    await user.keyboard("{Enter}");
    click(connect);
    const original = { messageId: "sent-version", file };
    expect(requests).toStrictEqual([original]);
    if (scenario === "cancel") {
      popup.close();
      await findEnabledButton("Allow and continue");
    } else {
      completions.set(attempt, connectionId);
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "gmail",
      });
      await pdfButton("invoice.pdf");
    }
    expect(!!button("Allow and continue")).toBe(scenario === "cancel");
    const expected =
      scenario === "cancel"
        ? [original]
        : [original, { ...original, authorizedConnectionId: connectionId }];
    expect(requests).toStrictEqual(expected);
    expect(opened.calls).toHaveLength(1);
  },
);

test("resumes a Gmail preview without a second GET or a MIME part preload", async () => {
  mockDraft(
    gmailDraft({
      gmailReview: "approval",
      status: "sent",
      detailAvailable: false,
      body: "",
    }),
  );
  const prompt = googlePrompt("Allow access to this message?");
  const calls: unknown[] = [];
  context.mocks.api(mailContract.getAttachment, ({ respond }) => {
    calls.push("attachment");
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unavailable" },
    });
  });
  context.mocks.api(mailContract.readReviewedDraft, ({ body, respond }) => {
    calls.push(body);
    if (!body.answer) {
      return respond(202, prompt);
    }
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: "http://localhost" + DRAFT_PATH,
      mailDraft: gmailDraft({
        gmailReview: "ready",
        status: "sent",
        sentGmailMessageId: "sent",
        gmailAttachmentMetadata: [
          {
            id: "invoice",
            filename: "invoice.pdf",
            mimeType: "application/pdf",
            partId: "1",
          },
        ],
      }),
    });
  });
  await openDraftPage();
  click(await findEnabledButton("Review access"));
  click(await findEnabledButton("Allow once"));
  await expect(screen.findByText("invoice.pdf")).resolves.toBeVisible();
  expect(
    screen.getByText("Open Gmail to check or download attachments."),
  ).toBeVisible();
  expect(calls).toStrictEqual([
    { messageId: "message-budget" },
    {
      messageId: "message-budget",
      answer: { requestId: prompt.requestId, choice: "ALLOW_ONCE" },
    },
  ]);
});

test.each(["revision", "mode", "outlook"] as const)(
  "a retained draft stays readable without acting on a replacement during a refresh (%s)",
  async (change) => {
    const refresh = context.mocks.deferred<void>();
    const started = context.mocks.deferred<void>();
    const writes: string[] = [];
    let current =
      change === "outlook"
        ? outlookDraft()
        : gmailDraft({ gmailReview: "ready" });
    context.mocks.api(mailContract.getDraft, async ({ respond }) => {
      if (current.subject === "Replacement") {
        started.resolve();
        await refresh.promise;
      }
      return respond(200, {
        mailDraftId: DRAFT_ID,
        mailDraftUrl: "http://localhost" + DRAFT_PATH,
        mailDraft: current,
      });
    });
    context.mocks.api(mailContract.trashReviewedDraft, ({ body, respond }) => {
      writes.push(body.messageId);
      return body.answer
        ? respond(204)
        : respond(202, googlePrompt("Move this revision to Trash?"));
    });
    context.mocks.api(mailContract.deleteDraft, ({ respond }) => {
      writes.push("delete");
      current = gmailDraft({ status: "deleted", detailAvailable: false });
      return respond(204);
    });
    await openDraftPage();
    const move = await findEnabledButton(
      change === "outlook" ? "Delete" : "Move to Trash",
    );
    current =
      change === "outlook"
        ? outlookDraft({ subject: "Replacement", to: [] })
        : gmailDraft({
            subject: "Replacement",
            ...(change === "revision"
              ? {
                  gmailMessageId: "replacement-id",
                  gmailReview: "ready" as const,
                }
              : {}),
          });
    context.mocks.ably.triggerOnChannel(
      "user-org:test-user-123:org_default",
      `mailDraftChanged:${DRAFT_ID}`,
    );
    await started.promise;
    try {
      expect(screen.getByText("Budget review")).toBeInTheDocument();
      expect(move).toBeDisabled();
      expect(button("Send")).toBeDisabled();
      click(move);
    } finally {
      refresh.resolve();
    }
    await screen.findByText("Replacement");
    await findEnabledButton(change === "revision" ? "Move to Trash" : "Delete");
    expect(writes).toStrictEqual([]);
    if (change !== "revision") {
      return;
    }
    click(await findEnabledButton("Move to Trash"));
    await confirmMailAction(false);
    click(await findEnabledButton("Deny"));
    await findEnabledButton("Move to Trash");
    expect(writes).toStrictEqual(["replacement-id", "replacement-id"]);
  },
);

test.each([
  {
    code: "GMAIL_DRAFT_UNVERIFIED",
    notice:
      "Gmail couldn’t verify this draft. Check it in Gmail or refresh the draft.",
  },
  {
    code: "GMAIL_REVIEW_STALE",
    notice:
      "This review expired or the draft changed. Refresh and review it again.",
  },
])(
  "a blocked move shows how to review the draft without retrying Trash ($code)",
  async ({ code, notice }) => {
    const server = mockDraft(gmailDraft({ gmailReview: "ready" }));
    const writes: string[] = [];
    context.mocks.api(mailContract.trashReviewedDraft, ({ body, respond }) => {
      writes.push(body.messageId);
      if (code === "GMAIL_REVIEW_STALE" && !body.answer) {
        return respond(202, googlePrompt("Confirm moving this draft to Trash"));
      }
      return respond(400, { error: { code, message: "Blocked by Gmail" } });
    });
    await openDraftPage();
    click(await findEnabledButton("Move to Trash"));
    await confirmMailAction(false);
    if (code === "GMAIL_REVIEW_STALE") {
      click(await findEnabledButton("Allow once"));
    }
    await screen.findByText(notice);
    expect(
      screen.getByText("The revised budget is attached."),
    ).toBeInTheDocument();
    expect(button("Move to Trash")).toBeDisabled();
    expect(button("Send")).toBeDisabled();
    expect(providerLink("Gmail")).toHaveAttribute(
      "href",
      "https://mail.google.com/mail/?authuser=planner%40example.com#drafts?compose=message-budget",
    );
    server.draft = gmailDraft({
      gmailReview: "ready",
      gmailMessageId: "updated-revision",
      body: "Here is the updated budget.",
    });
    click(await findEnabledButton("Refresh draft"));
    await screen.findByText("Here is the updated budget.");
    await findEnabledButton("Move to Trash");
    expect(writes).toStrictEqual(
      code === "GMAIL_REVIEW_STALE"
        ? ["message-budget", "message-budget"]
        : ["message-budget"],
    );
  },
);

test("a declined Gmail move stays editable and only a confirmed move shows Trash", async () => {
  const server = mockDraft(gmailDraft({ gmailReview: "ready" }));
  const calls: unknown[] = [];
  context.mocks.api(mailContract.trashReviewedDraft, ({ body, respond }) => {
    calls.push(body);
    if (!body.answer) {
      return respond(202, googlePrompt("Confirm moving this draft to Trash"));
    }
    if (body.answer.choice === "DENY_ONCE") {
      return respond(204);
    }
    server.draft = gmailDraft({
      status: "deleted",
      detailAvailable: false,
      gmailReview: "trashed",
    });
    return respond(200, {
      mailDraftId: DRAFT_ID,
      mailDraftUrl: "http://localhost" + DRAFT_PATH,
      mailDraft: server.draft,
    });
  });
  await openDraftPage();
  click(await findEnabledButton("Move to Trash"));
  await confirmMailAction(false);
  click(await findEnabledButton("Deny"));
  click(await findEnabledButton("Move to Trash"));
  await confirmMailAction(false);
  click(await findEnabledButton("Allow once"));
  await expect(screen.findByText("Moved to Trash")).resolves.toBeVisible();
  expect(calls).toHaveLength(4);
});
