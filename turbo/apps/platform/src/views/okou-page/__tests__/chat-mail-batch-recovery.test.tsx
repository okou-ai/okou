import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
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
  batchGmailDraft,
  batchMailId,
  batchMailPageFixture,
  batchMailPath,
  batchMailUrl,
  batchRow,
  createStoredBatch,
  expectSelectionBlocked,
  findBatchSendButton,
  findBatchStatus,
  findMailButton,
  installBatchMailApi,
  MAIL_BATCH_OWNER_ID,
  MAIL_BATCH_STAFF_ORG_ID,
  MAIL_BATCH_TIMESTAMP,
  mailButton,
  mailResponse,
  mockMailReviews,
} from "./mail-batch-test-helpers.ts";
import {
  gmailApproval,
  openBatch,
  selectMail,
  sendConfirmation,
} from "./chat-mail-batch-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);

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
  // Chat home hosts the same mail panel without reloading the transcript.
  const title = "Review proposals";
  const path =
    route === "sidebar"
      ? `/?${new URLSearchParams({
          pnl_type: "mail-batch",
          pnl_threadId: RUN_THREAD_ID,
          pnl_batchId: createStoredBatch(context, ids, title),
        }).toString()}`
      : batchMailPath(context, ids, title);
  const { auth, featureSwitches } = batchMailPageFixture();
  const page = {
    path,
    host: "app.okou.ai",
    auth,
    featureSwitches: {
      ...featureSwitches,
      [FeatureSwitchKey.GoogleOAuthRemediation]: enabled,
    },
  };
  // A reload disposes the document while keeping the tab and mock mailbox.
  let documentOwner = createTestRuntime(context);
  installPlatformLifecycle(documentOwner.signal);
  await setupPage({ ...page, context });
  const panel = await findPanel();
  await findBatchSendButton(panel, "Send 3 emails");

  async function findPanel() {
    const panel = await screen.findByTestId("mail-draft-batch-panel");
    if (route === "sidebar") {
      expect(mailButton("Close emails", panel)).toBeInTheDocument();
    }
    return panel;
  }

  async function reload(
    overrides: Partial<Parameters<typeof setupPage>[0]> = {},
  ) {
    const currentPath = location.pathname + location.search;
    cleanup();
    documentOwner.dispose();
    documentOwner = createTestRuntime(context);
    installPlatformLifecycle(documentOwner.signal);
    await setupPage({
      ...page,
      path: currentPath,
      ...overrides,
      context: createTestRuntime(context),
    });
    return await findPanel();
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

async function answerReview(number: number, action: "Allow once" | "Deny") {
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

test("a blocked session store still allows review and honors a denied draft", async () => {
  const { panel } = await reviewBatch("standalone");
  const unavailable = vi
    .spyOn(window, "sessionStorage", "get")
    .mockImplementation(() => {
      throw new DOMException("Storage disabled", "SecurityError");
    });
  try {
    await confirmSelection(panel, [1, 2, 3]);
    await answerReview(1, "Allow once");
    await answerReview(2, "Deny");
    await answerReview(3, "Allow once");
    await findBatchStatus(panel, first, "Sent");
    await findBatchStatus(panel, third, "Sent");
    await within(panel).findByText("2 completed · 0 failed · 1 skipped");
    expect(selection(panel, 2)).not.toBeChecked();
  } finally {
    unavailable.mockRestore();
  }
});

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
    await answerReview(1, "Allow once");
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
    await answerReview(3, "Allow once");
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
    await answerReview(1, "Allow once");
    await answerReview(2, "Deny");
    if (includeThird) {
      await answerReview(3, "Allow once");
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
    await answerReview(2, "Allow once");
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
    await answerReview(3, "Allow once");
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
