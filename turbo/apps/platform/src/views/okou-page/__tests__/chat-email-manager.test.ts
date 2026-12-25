import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactSummary } from "./chat-navigation-artifact-test-helpers.ts";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import {
  screen,
  within,
  waitFor,
  fireEvent,
  act,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  mockSplitAttachmentChats,
  mockAttachmentChat,
  artifactFile,
  ATTACHMENT_THREAD_ID,
  SECOND_ATTACHMENT_THREAD_ID,
  privateAttachmentUrl,
} from "./chat-attachment-test-helpers.ts";
const context = testContext(),
  left = ATTACHMENT_THREAD_ID,
  right = SECOND_ATTACHMENT_THREAD_ID,
  stamp = "2026-08-15T12:00:00.000Z";
function id(n: number) {
  return "c0920000-0000-4000-8000-" + String(n).padStart(12, "0");
}
function mailbox() {
  const drafts = new Set([id(1), id(2)]);
  const removed = new Set<string>();
  function envelope(n: number) {
    const mailDraftId = id(n);
    return {
      mailDraftId,
      provider: "gmail" as const,
      subject: "Proposal " + n,
      from: "studio@example.invalid",
      createdAt: stamp,
      status: drafts.has(mailDraftId) ? ("draft" as const) : ("sent" as const),
    };
  }
  function detail(n: number) {
    const e = envelope(n);
    return {
      mailDraftId: e.mailDraftId,
      mailDraftUrl: "https://app.okou.ai/mail/drafts/" + e.mailDraftId,
      mailDraft: {
        provider: "gmail" as const,
        version: 3 as const,
        gmailDraftId: "draft-" + n,
        gmailThreadId: "topic-" + n,
        gmailMessageId: "message-" + n,
        from: e.from,
        subject: e.subject,
        body: "Message contents " + n,
        cc: [],
        bcc: [],
        to: ["operator@example.invalid"],
        references: [],
        status: e.status,
        detailAvailable: true,
        createdAt: stamp,
        updatedAt: stamp,
        attachments: [],
      },
    };
  }
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    return respond(200, detail(Number(params.mailDraftId.slice(-4))));
  });
  context.mocks.api(mailContract.listThreadMail, ({ params, respond }) => {
    return respond(200, {
      mails: Array.from(
        { length: params.threadId === left ? 13 : 12 },
        (_, i) => {
          return envelope(i + 1);
        },
      ).filter((mail) => {
        return !removed.has(mail.mailDraftId);
      }),
    });
  });
  return { drafts, removed, detail };
}
async function mount({
  app = context,
  split = false,
  mobile = false,
  review = false,
  keepPanel = false,
} = {}) {
  if (mobile) {
    context.mocks.browser.matchMedia(false);
  }
  const mail = mailbox();
  const file = artifactSummary(id(77), "file", "missing-plan.md");
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: query.chatThreadId === left ? [file] : [],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(404, {
      error: {
        code: "ARTIFACT_NOT_FOUND",
        message: "Archived file unavailable",
      },
    });
  });
  const url = "https://app.okou.ai/mail/drafts/" + id(1);
  const move = {
    id: id(61),
    role: "assistant" as const,
    content: "Review [email proposal](" + url + ")",
    createdAt: stamp,
  };
  const missing = artifactFile("missing-plan.md", {
    id: id(77),
    url: privateAttachmentUrl(id(77)),
  });
  if (split) {
    mockSplitAttachmentChats(
      context,
      {
        threadId: left,
        title: "Planning conversation",
        events: [move],
        artifacts: [missing],
      },
      { threadId: right, title: "Review conversation", events: [] },
    );
  } else {
    mockAttachmentChat(context, {
      threadId: left,
      threadTitle: "Planning conversation",
      chatEvents: [move],
    });
  }
  await setupPage({
    context: app,
    path:
      "/chats/" + left + (split ? "?pnl_type=chat&pnl_threadId=" + right : ""),
    featureSwitches: {
      [FeatureSwitchKey.GoogleOAuthRemediation]: review,
      [FeatureSwitchKey.KeepPanelOnNavigation]: keepPanel,
    },
  });
  return mail;
}
const press = async (name: string | RegExp, box?: HTMLElement) => {
  return click(await findFastControl("button", name, box));
};
function list() {
  return screen.getByRole("complementary", { name: "Emails" });
}
async function manage(pane: "left" | "right" = "left") {
  const actions = await waitFor(() => {
    const buttons = queryAllByRoleFast("button").filter((b) => {
      return b.getAttribute("aria-label") === "More actions";
    });
    const match = pane === "left" ? buttons[0] : buttons[1];
    if (!match) {
      throw new Error("Missing " + pane + " chat actions");
    }
    return match;
  });
  await userEvent.setup({ delay: null }).click(actions);
  const menu = await screen.findByRole("menu");
  await userEvent
    .setup({ delay: null })
    .click(await within(menu).findByText("Manage emails"));
  await screen.findByRole("complementary", { name: "Emails" });
}
async function openMail(n: number) {
  const link = await findFastControl(
    "link",
    "Open email: Proposal " + n,
    list(),
  );
  click(link);
  await screen.findByText("Message contents " + n);
  return link;
}
const query = () => {
  return within(list()).getByRole("textbox", {
    name: "Search by subject or sender",
  });
};
function params() {
  return new URLSearchParams(location.search);
}
test("thread-mail-009 The left chat opens its own unfiltered email manager after navigating the right chat's filtered list", async () => {
  await mount({ split: true });
  await manage("right");
  const selected = await within(list()).findByRole("checkbox", {
    name: "Select email: Proposal 1",
  });
  click(selected);
  expect(selected).toBeChecked();
  await fill(query(), "Proposal 12");
  await press("Sent", list());
  await openMail(12);
  click(await findFastControl("link", "Back to emails"));
  await screen.findByRole("complementary", { name: "Emails" });
  expect(query()).toHaveValue("Proposal 12");
  await manage("left");
  await waitFor(() => {
    return expect(params().get("pnl_threadId")).toBe(left);
  });
  expect(query()).toHaveValue("");
  await expect(
    findFastControl("button", "All", list()),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  await expect(
    within(list()).findByRole("checkbox", { name: "Select email: Proposal 1" }),
  ).resolves.not.toBeChecked();
  expect(params().get("pnl_type")).toBe("mails");
  expect(params().get("pnl_mailFilter")).toBeNull();
  expect(params().get("pnl_mailQuery")).toBeNull();
});
test("A transcript link opens a standalone email over a filtered mail list", async () => {
  await mount();
  await manage();
  await fill(query(), "Proposal 12");
  await press("Sent", list());
  await findFastControl("link", "Open email: Proposal 12", list());

  click(await findFastControl("link", "email proposal"));
  await screen.findByText("Message contents 1");
  expect(Object.fromEntries(params())).toStrictEqual({
    pnl_type: "mail",
    pnl_threadId: left,
    pnl_mailId: id(1),
  });

  window.history.back();
  await screen.findByRole("complementary", { name: "Emails" });
  expect(query()).toHaveValue("Proposal 12");
  await expect(
    findFastControl("button", "Sent", list()),
  ).resolves.toHaveAttribute("aria-pressed", "true");
});
test("thread-mail-004 Opening a sent proposal keeps the list scroll and search, while returning to a transcript email has no list backlink", async () => {
  await mount();
  const transcript = await findFastControl(
    "link",
    /email proposal|Proposal 1|Open.*email/i,
  );
  click(transcript);
  await screen.findByText("Message contents 1");
  expect(queryFastControl("link", "Back to emails")).toBeNull();
  await press(/Close/);
  await manage();
  await fill(query(), "Proposal");
  const first = await within(list()).findByRole("checkbox", {
    name: "Select email: Proposal 1",
  });
  await userEvent.setup({ delay: null }).click(first);
  await press("Sent", list());
  const link = await findFastControl("link", "Open email: Proposal 12", list());
  const area = link.closest<HTMLElement>(".overflow-y-auto")!;
  area.scrollTop = 180;
  fireEvent.scroll(area);
  const url = new URL(link.getAttribute("href")!, location.href);
  expect(url.pathname).toBe("/chats/" + left);
  expect(Object.fromEntries(url.searchParams)).toMatchObject({
    pnl_threadId: left,
    pnl_type: "mail",
    pnl_mailId: id(12),
    pnl_mailFilter: "sent",
    pnl_mailQuery: "Proposal",
    pnl_mailFrom: "list",
  });
  click(link);
  await screen.findByText("Message contents 12");
  click(await findFastControl("link", "Back to emails"));
  await screen.findByRole("complementary", { name: "Emails" });
  expect(query()).toHaveValue("Proposal");
  await expect(
    findFastControl("button", "Sent", list()),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  const restored = await findFastControl(
    "link",
    "Open email: Proposal 12",
    list(),
  );
  expect(restored.closest(".overflow-y-auto")?.scrollTop).toBe(180);
  await press("All", list());
  await expect(
    within(list()).findByRole("checkbox", { name: "Select email: Proposal 1" }),
  ).resolves.toBeChecked();
  await press(/Close/);
  await expect(
    findFastControl("link", /email proposal|Proposal 1|Open.*email/i),
  ).resolves.toBeVisible();
});
test("a dismissed Gmail review in Manage emails can be reopened without another send", async () => {
  await mount({ review: true });
  const requests: unknown[] = [];
  context.mocks.api(mailContract.sendReviewedDraft, ({ body, respond }) => {
    requests.push(body);
    return body.answer
      ? respond(204)
      : respond(202, {
          requestId: id(72),
          payload: {
            v: 1,
            source: "gmail",
            message: "Send to operator@example.invalid?",
            requestedSchema: {
              type: "object",
              properties: {
                approval_choice: {
                  type: "string",
                  title: "Send this email?",
                  enum: ["ALLOW_ONCE", "DENY_ONCE"],
                  enumNames: ["Allow once", "Deny"],
                },
              },
              required: ["approval_choice"],
            },
          },
        });
  });
  await manage();
  await userEvent.setup({ delay: null }).click(
    await within(list()).findByRole("checkbox", {
      name: "Select email: Proposal 1",
    }),
  );
  await press("Send", list());
  const parent = await screen.findByRole("dialog", {
    name: "Send selected drafts?",
  });
  await press("Send", parent);
  const first = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await within(first).findByText("Send to operator@example.invalid?");
  await press("Close", first);
  expect(queryFastControl("button", "Send", parent)).toBeNull();
  await press("Review permissions", parent);
  const second = await screen.findByRole("dialog", {
    name: "Review permissions",
  });
  await press("Deny", second);
  await within(
    await screen.findByRole("complementary", { name: "Emails" }),
  ).findByText("0 selected");
  expect(requests).toStrictEqual([
    { messageId: "message-1" },
    {
      messageId: "message-1",
      answer: { requestId: id(72), choice: "DENY_ONCE" },
    },
  ]);
});

test("an unfinished mail list read belongs to the panel across page navigation and ends on close", async () => {
  await mount({ keepPanel: true });
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  let reads = 0;
  context.mocks.api(
    mailContract.listThreadMail,
    async ({ request, respond }) => {
      reads++;
      if (!started.settled()) {
        started.resolve(request.signal);
      }
      await release.promise;
      return respond(200, { mails: [] });
    },
  );
  try {
    await manage();
    const signal = await started.promise;
    const emails = list();
    click(await findFastControl("link", "Workflows"));
    await screen.findByRole("heading", { name: "Workflows" });
    expect(emails).toBeInTheDocument();
    expect(reads).toBe(1);
    expect(signal.aborted).toBeFalsy();
    click(await findFastControl("button", "Close emails", emails));
    await waitFor(() => {
      expect(signal.aborted).toBeTruthy();
    });
    expect(location.pathname).toBe("/workflows");
    expect(location.search).toBe("");
  } finally {
    release.resolve();
  }
});

test("changing workspace retires a pending panel read before the new document loads", async () => {
  const sdk = context.mocks.clerk();
  await mount();
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    mailContract.listThreadMail,
    async ({ request, respond }) => {
      if (!started.settled()) {
        started.resolve(request.signal);
      }
      await release.promise;
      return respond(200, { mails: [] });
    },
  );
  try {
    await manage();
    const signal = await started.promise;
    const emails = list();
    sdk.organization({
      activeOrg: { id: "org_next", name: "Next" },
      memberships: [{ id: "org_next" }],
    });
    sdk.stateChanged();
    await waitFor(() => {
      expect(signal.aborted).toBeTruthy();
      expect(emails).not.toBeInTheDocument();
    });
  } finally {
    release.resolve();
  }
});

test("a confirmed multi-draft deletion finishes in order after closing the list", async () => {
  const mail = await mount();
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<AbortSignal>();
  const deleted: string[] = [];
  context.mocks.api(
    mailContract.deleteDraft,
    async ({ request, params, respond }) => {
      if (!started.settled()) {
        started.resolve(request.signal);
        await release.promise;
      }
      deleted.push(params.mailDraftId);
      mail.drafts.delete(params.mailDraftId);
      mail.removed.add(params.mailDraftId);
      return respond(204);
    },
  );
  await manage();
  for (const n of [1, 2]) {
    click(
      await within(list()).findByRole("checkbox", {
        name: "Select email: Proposal " + n,
      }),
    );
  }
  await press("Delete", list());
  const dialog = await screen.findByRole("dialog", {
    name: "Delete selected drafts?",
  });
  await press("Delete", dialog);
  const signal = await started.promise;
  try {
    window.history.back();
    await waitFor(() => {
      expect(params().get("pnl_type")).toBeNull();
      expect(dialog).not.toBeInTheDocument();
    });
    expect(signal.aborted).toBeFalsy();
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(deleted).toStrictEqual([id(1), id(2)]);
  });
  window.history.forward();
  await screen.findByRole("complementary", { name: "Emails" });
  await within(list()).findByText("Proposal 3");
  expect(within(list()).queryByText("Proposal 2")).toBeNull();
});

test("A confirmed send survives leaving the chat but stops when the app closes", async () => {
  const app = createTestRuntime(context);
  const started = context.mocks.deferred<AbortSignal>();
  context.mocks.api(mailContract.sendDrafts, ({ request, never }) => {
    started.resolve(request.signal);
    return never();
  });
  await mount({ app });
  await manage();
  for (const n of [1, 2]) {
    click(
      await within(list()).findByRole("checkbox", {
        name: "Select email: Proposal " + n,
      }),
    );
  }
  await press("Send", list());
  const dialog = await screen.findByRole("dialog", {
    name: "Send selected drafts?",
  });
  await press("Send", dialog);
  const send = await started.promise;

  window.history.back();
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findFastControl("link", "Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  expect(location.pathname).toBe("/workflows");
  expect(send.aborted).toBeFalsy();
  app.dispose();
  expect(send.aborted).toBeTruthy();
});

test("thread-mail-013 A pending send survives navigation and retry sends only the previously rejected proposal", async () => {
  const mail = await mount();
  const gate = context.mocks.deferred<void>(),
    received = context.mocks.deferred<void>(),
    sent = new Set<string>(),
    duplicate = context.mocks.deferred<string>();
  let retry = false;
  context.mocks.api(mailContract.sendDrafts, async ({ body, respond }) => {
    if (body.mailDraftIds.includes(id(1))) {
      received.resolve();
      await gate.promise;
    }
    const results = body.mailDraftIds.map((target) => {
      if (target === id(2) && !retry) {
        return {
          mailDraftId: target,
          outcome: "failed" as const,
          message: "Provider rejected proposal",
        };
      }
      if (sent.has(target)) {
        duplicate.resolve(target);
      }
      sent.add(target);
      mail.drafts.delete(target);
      return {
        mailDraftId: target,
        outcome: "sent" as const,
        mailDraft: mail.detail(Number(target.slice(-4))).mailDraft,
      };
    });
    return respond(200, { results });
  });
  try {
    await manage();
    const user = userEvent.setup({ delay: null });
    for (const n of [1, 2]) {
      await user.click(
        await within(list()).findByRole("checkbox", {
          name: "Select email: Proposal " + n,
        }),
      );
    }
    await press("Send", list());
    let dialog = await screen.findByRole("dialog", {
      name: "Send selected drafts?",
    });
    await press("Send", dialog);
    await received.promise;
    await expect(
      findFastControl("button", "Cancel", dialog),
    ).resolves.toBeDisabled();
    await expect(
      findFastControl("button", /Send/, dialog),
    ).resolves.toBeDisabled();
    await user.keyboard("{Escape}");
    expect(dialog).toBeVisible();
    window.history.back();
    await waitFor(() => {
      return expect(params().get("pnl_type")).toBeNull();
    });
    window.history.forward();
    // The in-flight confirmation is modal and hides the panel behind it.
    dialog = await screen.findByRole("dialog", {
      name: "Send selected drafts?",
    });
    await expect(
      findFastControl("button", /Send/, dialog),
    ).resolves.toBeDisabled();
    gate.resolve();
    await screen.findByText("1 completed · 1 failed");
    expect([...sent]).toStrictEqual([id(1)]);
    retry = true;
    await press("Send", list());
    dialog = await screen.findByRole("dialog", {
      name: "Send selected drafts?",
    });
    await press("Send", dialog);
    await waitFor(() => {
      return expect(within(list()).queryAllByRole("checkbox")).toHaveLength(0);
    });
    expect(queryFastControl("button", "Send", list())).toBeNull();
    expect(sent).toStrictEqual(new Set([id(1), id(2)]));
    expect(duplicate.settled()).toBeFalsy();
  } finally {
    if (!gate.settled()) {
      gate.resolve();
    }
  }
});
test("an unconfirmed Gmail trash stays visible without being selectable for a new write", async () => {
  await mount();
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: [1, 2].map((n) => {
        return {
          mailDraftId: id(n),
          subject: "Proposal " + n,
          from: "studio@example.invalid",
          createdAt: stamp,
          status: "draft" as const,
          gmailMessageId: "message-" + n,
          gmailReview: n === 1 ? ("trashing" as const) : undefined,
        };
      }),
    });
  });
  await manage();
  await within(list()).findByText("Outcome unknown");
  expect(
    within(list()).queryByRole("checkbox", {
      name: "Select email: Proposal 1",
    }),
  ).toBeNull();
  expect(
    within(list()).getByRole("checkbox", { name: "Select email: Proposal 2" }),
  ).toBeEnabled();
});

test("a Gmail trash selection cannot become a direct delete when review mode changes", async () => {
  await mount();
  const deleted: string[] = [];
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: [
        {
          mailDraftId: id(1),
          subject: "Proposal 1",
          from: "studio@example.invalid",
          createdAt: stamp,
          status: "draft",
          gmailMessageId: "message-1",
        },
      ],
    });
  });
  // The detail read has the same revision, but no longer advertises MCP review.
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    deleted.push(params.mailDraftId);
    return respond(204);
  });
  await manage();
  const select = await within(list()).findByRole("checkbox", {
    name: "Select email: Proposal 1",
  });
  click(select);
  await press("Move to Trash", list());
  const dialog = await screen.findByRole("dialog", { name: "Move to Trash" });
  await press("Move to Trash", dialog);
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  await expect(
    within(list()).findByText("Proposal 1"),
  ).resolves.toBeInTheDocument();
  expect(deleted).toStrictEqual([]);
});

test("Recipient-less registered drafts remain deletable in Manage emails", async () => {
  const mail = mailbox();
  const deleted: string[] = [];
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    const detail = mail.detail(Number(params.mailDraftId.slice(-4)));
    return respond(200, {
      ...detail,
      mailDraft: { ...detail.mailDraft, to: [] },
    });
  });
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    deleted.push(params.mailDraftId);
    mail.drafts.delete(params.mailDraftId);
    mail.removed.add(params.mailDraftId);
    return respond(204);
  });
  mockAttachmentChat(context, {
    threadId: left,
    chatEvents: [
      {
        id: id(61),
        role: "assistant",
        content: "https://app.okou.ai/mail/drafts/" + id(1),
        createdAt: stamp,
      },
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + left,
  });
  await findFastControl("button", "Open draft email: Proposal 1");
  await manage();
  click(
    await within(list()).findByRole("checkbox", {
      name: "Select email: Proposal 1",
    }),
  );
  await press("Delete", list());
  const dialog = await screen.findByRole("dialog", {
    name: "Delete selected drafts?",
  });
  expect(dialog).toHaveTextContent("1");
  expect(deleted).toStrictEqual([]);
  await press("Delete", dialog);
  await waitFor(() => {
    expect(within(list()).queryByText("Proposal 1")).toBeNull();
  });
  expect(within(list()).getByText("Proposal 2")).toBeInTheDocument();
  expect(deleted).toStrictEqual([id(1)]);
});

test("Opening Manage emails with a batch card lists thread mails without fetching individual draft details", async () => {
  const batchId = "b0000000-0000-4000-a000-000000000099";
  const batchIds = [id(1), id(2), id(3), id(4), id(5)];
  const draftReads: string[] = [];
  context.mocks.api(mailContract.getBatch, ({ respond }) => {
    return respond(200, {
      title: "Outreach batch",
      drafts: batchIds.map((mailDraftId) => {
        return {
          mailDraftId,
          provider: "gmail" as const,
          status: "draft" as const,
        };
      }),
    });
  });
  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    draftReads.push(params.mailDraftId);
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unexpected per-draft read" },
    });
  });
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, {
      mails: batchIds.map((mailDraftId, index) => {
        return {
          mailDraftId,
          subject: `Batch Proposal ${String(index + 1)}`,
          from: "studio@example.invalid",
          status: "draft" as const,
          createdAt: stamp,
        };
      }),
    });
  });
  mockAttachmentChat(context, {
    threadId: left,
    chatEvents: [
      {
        id: id(61),
        role: "assistant",
        content: `https://app.okou.ai/mail/drafts/batch?batch=${batchId}`,
        createdAt: stamp,
      },
    ],
  });
  await setupPage({
    context,
    path: "/chats/" + left,
  });
  await screen.findByTestId("mail-draft-batch-card-shell");
  await manage();
  await within(list()).findByText("Batch Proposal 5");
  expect(draftReads).toStrictEqual([]);
});

test("thread-mail-010 Two browser Back operations restore right email detail then list after opening an unavailable left artifact", async () => {
  await mount({ split: true });
  await manage("right");
  await openMail(12);
  await press("Artifacts and chats");
  const link = await screen.findByText("missing-plan.md");
  click(link);
  await screen.findByTestId("thread-sidebar-artifact-unavailable");
  window.history.back();
  await screen.findByText("Message contents 12");
  expect(params().get("pnl_threadId")).toBe(right);
  window.history.back();
  await screen.findByRole("complementary", { name: "Emails" });
  await findFastControl("link", "Open email: Proposal 12", list());
  expect(
    screen.queryByTestId("thread-sidebar-artifact-unavailable"),
  ).toBeNull();
  expect(params().get("pnl_threadId")).toBe(right);
});

test("thread-mail-007 Back through narrow detail and list restores the visible message at the second paint on both trips", async () => {
  await mount({ mobile: true });
  await findFastControl("link", /email proposal/i);
  const anchor = document.querySelector<HTMLElement>(
    "[data-chat-scroll-anchor-event-id]",
  )!;
  const viewport = anchor.closest<HTMLElement>("[data-scroll-container]")!;
  expect(viewport).toBeInTheDocument();
  const rect = (top: number, height: number) => {
    return new DOMRect(0, top, 390, height);
  };
  const covered = () => {
    return viewport.closest("[class~='hidden'][class~='xl:flex']") !== null;
  };
  let top = 0;
  const writes: number[] = [];
  Object.defineProperties(viewport, {
    scrollTop: {
      configurable: true,
      get: () => {
        return top;
      },
      set: (y: number) => {
        top = y;
        writes.push(y);
      },
    },
    clientWidth: {
      configurable: true,
      get: () => {
        return covered() ? 0 : 390;
      },
    },
    clientHeight: {
      configurable: true,
      get: () => {
        return covered() ? 0 : 600;
      },
    },
    scrollHeight: {
      configurable: true,
      get: () => {
        return 1700;
      },
    },
  });
  vi.spyOn(viewport, "getBoundingClientRect").mockImplementation(() => {
    return rect(0, 600);
  });
  vi.spyOn(anchor, "getBoundingClientRect").mockImplementation(() => {
    return rect(525 - top, 30);
  });
  const place = (y: number) => {
    fireEvent.wheel(viewport, { deltaY: y - top });
    top = y;
    fireEvent.scroll(viewport);
  };
  place(275);
  await press("Manage emails");
  await screen.findByRole("complementary", { name: "Emails" });
  await openMail(2);
  let frames = new Map<number, FrameRequestCallback>();
  let seq = 0;
  const request = vi
    .spyOn(window, "requestAnimationFrame")
    .mockImplementation((fn) => {
      frames.set(++seq, fn);
      return seq;
    });
  const cancel = vi
    .spyOn(window, "cancelAnimationFrame")
    .mockImplementation((n) => {
      frames.delete(n);
    });
  async function paint() {
    const batch = [...frames.values()];
    frames = new Map();
    await act(() => {
      for (const fn of batch) {
        fn(performance.now());
      }
    });
  }
  try {
    for (const y of [275, 475]) {
      expect(viewport.clientWidth).toBe(0);
      top = 0;
      writes.length = 0;
      window.history.back();
      await screen.findByRole("complementary", { name: "Emails" });
      expect(viewport.clientWidth).toBe(0);
      window.history.back();
      await waitFor(() => {
        expect(viewport.clientWidth).toBe(390);
      });
      expect(viewport.scrollTop).toBe(0);
      await paint();
      expect(viewport.scrollTop).toBe(0);
      await paint();
      expect(viewport.scrollTop).toBe(y);
      expect(anchor.getBoundingClientRect().top).toBe(525 - y);
      expect(writes).toStrictEqual([y]);
      await paint();
      expect(writes).toStrictEqual([y]);
      if (y === 275) {
        place(475);
        window.history.forward();
        await screen.findByRole("complementary", { name: "Emails" });
        window.history.forward();
        await screen.findByText("Message contents 2");
      }
    }
  } finally {
    request.mockRestore();
    cancel.mockRestore();
  }
});

const threadPath = "/chats/" + ATTACHMENT_THREAD_ID;
function mailId(n: number) {
  return "88999999-0000-4000-8000-" + String(n).padStart(12, "0");
}
async function launch(forbidden = false) {
  mockAttachmentChat(context);
  context.mocks.api(mailContract.listThreadMail, ({ params, respond }) => {
    if (forbidden || params.threadId !== ATTACHMENT_THREAD_ID) {
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Mail access denied" },
      });
    }
    return respond(200, {
      mails: [1, 2, 3, 4].map((n) => {
        return {
          mailDraftId: mailId(n),
          subject: "Proposal " + n,
          status: n <= 2 ? ("draft" as const) : ("sent" as const),
          from: "studio@example.invalid",
          createdAt: "2026-10-19T12:30:00Z",
        };
      }),
    });
  });
  await setupPage({ context, path: threadPath });
  const user = userEvent.setup({ delay: null });
  await user.click(await findFastControl("button", "More actions"));
  const item = await waitFor(() => {
    const found = queryAllByRoleFast("menuitem").find((el) => {
      return el.textContent?.includes("Manage emails");
    });
    expect(found).toBeDefined();
    return found!;
  });
  await user.click(item);
  return screen.findByRole("complementary", { name: "Emails" });
}
test("thread-mail-003 Draft selection shows mixed and complete bulk actions, clears on a second selection and excludes sent mail", async () => {
  const box = await launch(),
    view = within(box),
    user = userEvent.setup({ delay: null });
  const one = await view.findByRole("checkbox", {
    name: "Select email: Proposal 1",
  });
  expect(view.getAllByRole("checkbox")).toHaveLength(3);
  expect(queryFastControl("button", "Send", box)).toBeNull();
  await user.click(one);
  const all = view.getByRole("checkbox", { name: "Select all" });
  expect(all).toHaveAttribute("aria-checked", "mixed");
  await expect(
    view.findByText("Actions apply to selected drafts"),
  ).resolves.toBeVisible();
  await user.click(view.getByText("Select all"));
  await expect(view.findByText("2 selected")).resolves.toBeVisible();
  expect(all).toBeChecked();
  await expect(findFastControl("button", "Send", box)).resolves.toBeEnabled();
  await expect(findFastControl("button", "Delete", box)).resolves.toBeEnabled();
  await user.click(view.getByText("Select all"));
  await expect(view.findByText("0 selected")).resolves.toBeVisible();
  expect(queryFastControl("button", "Send", box)).toBeNull();
  click(await findFastControl("button", "Sent", box));
  await expect(view.findByText("Proposal 3")).resolves.toBeVisible();
  expect(view.queryAllByRole("checkbox")).toHaveLength(0);
  expect(queryFastControl("button", "Send", box)).toBeNull();
  expect(queryFastControl("button", "Delete", box)).toBeNull();
});
test("thread-mail-008 Ctrl activation leaves the thread email list open and preserves the browser's original detail destination", async () => {
  const box = await launch(),
    link = await findFastControl("link", "Open email: Proposal 2", box);
  const dest = new URL(link.getAttribute("href")!, location.origin);
  expect(dest.pathname).toBe(threadPath);
  expect(Object.fromEntries(dest.searchParams)).toMatchObject({
    pnl_threadId: ATTACHMENT_THREAD_ID,
    pnl_type: "mail",
    pnl_mailFrom: "list",
    pnl_mailId: mailId(2),
  });
  const activation = new MouseEvent("click", {
    bubbles: true,
    cancelable: true,
    ctrlKey: true,
  });
  let intercepted: boolean | undefined;
  document.addEventListener(
    "click",
    (event) => {
      intercepted = event.defaultPrevented;
      event.preventDefault();
    },
    { once: true },
  );
  link.dispatchEvent(activation);
  expect(intercepted).toBeFalsy();
  expect(box).toBeVisible();
  expect(new URL(location.href).searchParams.get("pnl_type")).toBe("mails");
  expect(link).toHaveAttribute("href", dest.pathname + dest.search);
});
test("thread-mail-011 A forbidden conversation email list stays open and announces the load failure", async () => {
  const box = await launch(true);
  const alert = await within(box).findByRole("alert");
  expect(alert).toHaveTextContent("Unable to load emails");
  expect(box).toBeVisible();
  await expect(
    findFastControl("button", "Close emails", box),
  ).resolves.toBeEnabled();
});
