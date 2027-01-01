import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { readStoredDraftMessage } from "@okouai/api-contracts/validators/chat-threads";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import {
  chatThreadsContract,
  chatEventsContract,
  chatThreadDraftContract,
  chatThreadRenameContract,
  type ChatThreadDraftRequest,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  DEFAULT_DRAFT_SYNC,
  nextDraftReceipt,
} from "../../../mocks/handlers/api-chat-threads.ts";
import {
  startPage,
  click,
  fill,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  continuityAttachment,
  continuityDraft,
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
  textContinuityDraft,
  draftPlainText,
} from "./chat-continuity-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  chatListEvent,
  installChatListStream,
  installChatListRunModels,
} from "./chat-list-test-helpers.ts";
import {
  composerDraftContract,
  type ComposerDraftRequest,
  type ComposerDraftResponse,
} from "@okouai/api-contracts/contracts/composer-draft";
import { findAction } from "./connector-integrations-test-helpers.ts";

import {
  createChatRunFixtures,
  findEnabledButton,
} from "./chat-run-test-fixtures.ts";

const context = testContext();

test("chat-continuity-drafts-004 returning from a neighboring chat restores the unsent checklist", async () => {
  const first = continuityThread(761, 1, "Launch checklist"),
    next = continuityThread(761, 2, "Design notes");
  const workspace = installContinuityWorkspace(context, {
    caseId: 761,
    threads: [first, next],
  });
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  const draft = await findComposerEditor();
  await fill(draft, "Unsent launch checklist");
  click(continuitySidebarLink(next.id));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next.id);
    expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
      "Design notes",
    );
  });
  await expect(findComposerEditor()).resolves.not.toHaveTextContent(
    "Unsent launch checklist",
  );
  click(continuitySidebarLink(first.id));
  await waitFor(() => {
    return expect(
      screen.getByRole("textbox", { name: "Message" }),
    ).toHaveTextContent("Unsent launch checklist");
  });
});

test("Switching chats cancels a pending draft and returning reads a fresh copy", async () => {
  const first = continuityThread(765, 1, "Pending agenda");
  const next = continuityThread(765, 2, "New notes");
  const workspace = installContinuityWorkspace(context, {
    caseId: 765,
    threads: [first, next],
  });
  const started = context.mocks.deferred<AbortSignal>();
  context.mocks.api(
    chatThreadDraftContract.get,
    ({ params, request, respond, never }) => {
      if (params.id === first.id && !started.settled()) {
        started.resolve(request.signal);
        return never();
      }
      return respond(
        200,
        textContinuityDraft(
          params.id === first.id ? "Updated agenda" : "Other notes",
        ),
      );
    },
  );
  const page = await startPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: false },
  });
  await page.content;
  const request = await started.promise;
  expect(request.aborted).toBeFalsy();
  click(continuitySidebarLink(next.id));
  await waitFor(() => {
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Other notes",
    );
  });
  expect(request.aborted).toBeTruthy();
  click(continuitySidebarLink(first.id));
  await waitFor(() => {
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Updated agenda",
    );
  });
});

test("Editing a side chat leaves the main chat's pending draft save intact", async () => {
  const main = continuityThread(766, 1, "Agenda");
  const side = continuityThread(766, 2, "Minutes");
  const workspace = installContinuityWorkspace(context, {
    caseId: 766,
    threads: [main, side],
    drafts: new Map([
      [main.id, textContinuityDraft("Initial agenda")],
      [side.id, textContinuityDraft("Initial minutes")],
    ]),
  });
  const pending = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const committed = new Map<string, string>();
  context.mocks.api(
    chatThreadDraftContract.sync,
    async ({ body, params, request, respond }) => {
      if (params.id === main.id) {
        pending.resolve();
        await release.promise;
      }
      if (!request.signal.aborted) {
        committed.set(params.id, draftPlainText(body.draftUserMessage));
      }
      return respond(200, nextDraftReceipt(body.sync, body.sent));
    },
  );
  await setupPage({
    context,
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
    ...workspace.pageOptions,
  });
  const agenda = await screen.findByText("Initial agenda");
  const minutes = await screen.findByText("Initial minutes");
  try {
    await fill(agenda, "Revised agenda");
    await pending.promise;
    await fill(minutes, "Revised minutes");
    await waitFor(() => {
      expect(committed.get(side.id)).toBe("Revised minutes");
    });
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(committed.get(main.id)).toBe("Revised agenda");
  });
});

test("A side chat syncs its voice clips and files while the main draft is saving", async () => {
  const main = continuityThread(773, 1, "Agenda");
  const side = continuityThread(773, 2, "Minutes");
  const workspace = installContinuityWorkspace(context, {
    caseId: 773,
    threads: [main, side],
  });
  const mainFile = continuityAttachment(773, 1, "agenda.txt");
  const sideFile = continuityAttachment(773, 2, "minutes.txt");
  const mainClips = [{ fileId: crypto.randomUUID() }];
  const sideClips = [
    { fileId: crypto.randomUUID() },
    { fileId: crypto.randomUUID() },
  ];
  function recordedDraft(file: typeof mainFile, clips: typeof mainClips) {
    return continuityDraft(
      [
        { type: "voice", clips },
        {
          type: "file",
          fileId: file.id,
          filenameSnapshot: file.filename,
          contentType: file.contentType,
        },
      ],
      [file],
    );
  }
  const initial = {
    epoch: 0,
    revision: 1,
    ydoc: "initial",
    signature: "1".repeat(64),
  };
  const remote = {
    epoch: 0,
    revision: 2,
    ydoc: "phone",
    signature: "2".repeat(64),
  };
  let sideDraft = { ...textContinuityDraft("Initial minutes"), sync: initial };
  const saving = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const saved = new Map<string, ChatThreadDraftRequest>();
  context.mocks.api(chatThreadDraftContract.get, ({ params, respond }) => {
    return respond(
      200,
      params.id === main.id
        ? { ...recordedDraft(mainFile, mainClips), sync: initial }
        : sideDraft,
    );
  });
  context.mocks.api(
    chatThreadDraftContract.sync,
    async ({ params, body, respond, withSignal }) => {
      if (params.id === main.id) {
        saving.resolve();
        await withSignal(release.promise);
      }
      saved.set(params.id, body);
      return respond(200, {
        sync: { ...remote, revision: 3, ydoc: "saved" },
        refresh: false,
      });
    },
  );
  await setupPage({
    context,
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  await screen.findByText("Initial minutes");
  try {
    click(await findAction("button", "Remove voice draft"));
    await saving.promise;
    sideDraft = { ...recordedDraft(sideFile, sideClips), sync: remote };
    context.mocks.ably.trigger("draftChanged:" + side.id, remote);
    click(await findAction("button", "Remove minutes.txt"));
    await waitFor(() => {
      expect(saved.get(side.id)).toMatchObject({
        ...continuityDraft([{ type: "voice", clips: sideClips }]),
        sync: remote,
      });
    });
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(saved.get(main.id)).toMatchObject({
      ...textContinuityDraft("", [mainFile]),
      sync: initial,
    });
  });
  expect(queryFastControl("button", "Remove agenda.txt")).toBeInTheDocument();
  expect(queryFastControl("button", "Play voice message")).toBeInTheDocument();
});

test("chat-continuity-drafts-003 removing one restored attachment preserves the ordered draft and reference", async () => {
  const first = continuityThread(763, 1, "Release planning"),
    reference = continuityThread(763, 2, "Research notes");
  const file = continuityAttachment(763, 1, "launch-research.txt");
  const parts: Parameters<typeof continuityDraft>[0] = [
    {
      type: "text",
      text: "Opening paragraph\n# Presentation Output Preference\nKeep this heading in the brief.",
    },
    {
      type: "chat_thread",
      threadId: reference.id,
      titleSnapshot: reference.title!,
    },
    {
      type: "template",
      titleSnapshot: "Deck style",
      template: {
        type: "presentation",
        selection: { templateId: "planning", outputFormat: "html" },
      },
    },
    {
      type: "feedback",
      quote: "The opportunity",
      note: [
        { type: "text", text: "Keep this context" },
        {
          type: "template",
          titleSnapshot: "Review style",
          template: {
            type: "presentation",
            selection: { templateId: "planning", outputFormat: "pptx" },
          },
        },
      ],
    },
    {
      type: "file",
      fileId: file.id,
      filenameSnapshot: file.filename,
      contentType: file.contentType,
    },
  ];
  const workspace = installContinuityWorkspace(context, {
    caseId: 763,
    threads: [first, reference],
    drafts: new Map([
      [
        first.id,
        continuityDraft(
          [
            presentationPreferenceContextPart({ format: "pptx" }),
            {
              type: "additional_info",
              text: "# Presentation Output Preference\nSaved default from the copied input.",
            },
            ...parts,
          ],
          [file],
        ),
      ],
    ]),
  });
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  click(await findFastControl("button", "Remove launch-research.txt"));
  const editor = await findComposerEditor();
  expect(editor.textContent).toMatch(
    /Opening paragraph.*Presentation Output Preference.*Keep this heading in the brief.*Research notes.*Deck style.*The opportunity.*Keep this context.*Review style/s,
  );
  await waitFor(() => {
    return expect(
      workspace.draftPatches.at(-1)?.draftUserMessage?.parts,
    ).toStrictEqual([parts[0], parts[1], parts[2], parts[3]]);
  });
  expect(queryFastControl("button", "Remove launch-research.txt")).toBeNull();
});
test("chat-continuity-drafts-007 sending the revised brief clears the saved draft and uses only its new attachment", async () => {
  const first = continuityThread(764, 1, "Release brief"),
    old = continuityAttachment(764, 1, "outdated-brief.txt"),
    fresh = continuityAttachment(764, 2, "latest-brief.txt");
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    threadId: first.id,
    onSendRequest: (b) => {
      return sent.resolve(b);
    },
  });
  const workspace = installContinuityWorkspace(context, {
    caseId: 764,
    threads: [first],
    drafts: new Map([
      [first.id, textContinuityDraft("Original release brief", [old])],
    ]),
  });
  context.mocks.upload.success(fresh);
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  click(await findFastControl("button", "Remove outdated-brief.txt"));
  await fill(await findComposerEditor(), "Revised release brief");
  const input = document.querySelector<HTMLInputElement>(
    "input[type=file][multiple]",
  )!;
  await userEvent.upload(
    input,
    new File(["release"], fresh.filename, { type: "text/plain" }),
  );
  await findFastControl("button", "Remove latest-brief.txt");
  click(await findFastControl("button", "Send"));
  const body = await sent.promise;
  expect(body).toMatchObject({
    prompt: "Revised release brief",
    userMessage: {
      parts: expect.arrayContaining([
        expect.objectContaining({
          type: "text",
          text: "Revised release brief",
        }),
        expect.objectContaining({ type: "file", fileId: fresh.id }),
      ]),
    },
  });
  expect(JSON.stringify(body)).not.toContain(old.id);
  const message = await screen.findByText("Revised release brief", {
    selector: "[data-role=user] *",
  });
  expect(message.closest("[data-role=user]")).toHaveTextContent(fresh.filename);
  expect(screen.queryByText(old.filename)).toBeNull();
  await waitFor(() => {
    return expect(workspace.draftPatches.at(-1)).toMatchObject({
      threadId: first.id,
      draftUserMessage: null,
      draftAttachments: null,
    });
  });
  expect((await findComposerEditor()).textContent).toBe("");
});

async function openDelayedDraft() {
  const thread = continuityThread(883, 1, "Two versions of a draft");
  const attachment = continuityAttachment(883, 1, "older-notes.txt");
  const saved = textContinuityDraft("Older server draft", [attachment]);
  const receive = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const answered = context.mocks.deferred<void>();
  const workspace = installContinuityWorkspace(context, {
    caseId: 883,
    threads: [thread],
  });
  context.mocks.api(
    chatThreadDraftContract.get,
    async ({ params, respond }) => {
      expect(params.id).toBe(thread.id);
      if (!receive.settled()) {
        receive.resolve();
      }
      await release.promise;
      if (!answered.settled()) {
        answered.resolve();
      }
      return respond(200, saved);
    },
  );
  const page = await startPage({
    context,
    path: "/chats/" + thread.id,
    ...workspace.pageOptions,
  });
  await page.content;
  const editor = await findComposerEditor();
  await receive.promise;
  return { editor, workspace, release, answered };
}
test("chat-continuity-drafts-002 an untouched composer restores both the delayed server text and file", async () => {
  const { editor, release } = await openDelayedDraft();
  release.resolve();
  await findFastControl("button", "Remove older-notes.txt");
  expect(editor).toHaveTextContent("Older server draft");
});
test("chat-continuity-drafts-002 local edits survive a late server draft with text and a file", async () => {
  const { editor, workspace, release, answered } = await openDelayedDraft();
  const fresh = "Fresh work typed locally";
  const expectSaved = async (text: string) => {
    await waitFor(() => {
      expect(
        workspace.draftPatches.at(-1)?.draftUserMessage?.parts,
      ).toStrictEqual([{ type: "text", text }]);
    });
  };
  await fill(editor, fresh);
  release.resolve();
  await answered.promise;
  await expectSaved(fresh);
  expect(editor.textContent).toBe(fresh);
  await userEvent.setup({ delay: null }).paste("!");
  await expectSaved(fresh + "!");
  expect(editor.textContent).toBe(fresh + "!");
  expect(queryFastControl("button", "Remove older-notes.txt")).toBeNull();
  expect(screen.queryByText("Older server draft")).toBeNull();
});

async function splitWorkspace() {
  const main = continuityThread(310, 2, "Project plan");
  const side = continuityThread(310, 1, "❓");
  const newer = continuityThread(310, 3, "Release checklist");
  const threads = [newer, main, side];
  const drafts = new Map(
    threads.map((t) => {
      return [t.id, textContinuityDraft("Draft for " + t.title)];
    }),
  );
  const workspace = installContinuityWorkspace(context, {
    caseId: 310,
    threads,
    drafts,
  });
  const renames: ReturnType<typeof chatListEvent>[] = [];
  const stream = installChatListStream(context, {
    caseId: 310,
    snapshot: threads,
    events: renames,
  });
  context.mocks.api(
    chatThreadRenameContract.rename,
    ({ body, params, respond }) => {
      renames.push(
        chatListEvent(310, renames.length + 2, "renamed", params.id, {
          id: body.eventId,
          title: body.title,
        }),
      );
      stream.setEvents(renames);
      return respond(204);
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
    path: `/chats/${main.id}?pnl_type=chat&pnl_threadId=${side.id}&pnl_pinned=1`,
  });
  const sideText = await screen.findByText("Draft for ❓");
  const sidePane = sideText.closest<HTMLElement>(
    "[data-chat-thread-container-id]",
  )!;
  const editor = (
    await screen.findByText("Draft for Project plan")
  ).closest<HTMLElement>('[contenteditable="true"]')!;
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  return { main, side, newer, user, sidePane };
}
test("chat-continuity-keyboard-001 moves the focused main conversation to its newer neighbor", async () => {
  const { newer, side, user, sidePane } = await splitWorkspace();
  await user.keyboard("{Control>}{Shift>}{ArrowUp}{/Shift}{/Control}");
  await screen.findByText("Draft for Release checklist");
  expect(location.pathname).toBe("/chats/" + newer.id);
  expect(new URL(location.href).searchParams.get("pnl_threadId")).toBe(side.id);
  expect(within(sidePane).getByText("Draft for ❓")).toBeVisible();
});
test("chat-continuity-keyboard-002 sets and clears the main chat icon from its composer", async () => {
  const { main, user } = await splitWorkspace();
  for (const [key, title] of [
    ["[Digit1]", "✅ Project plan"],
    ["[Digit0]", "Project plan"],
  ] as const) {
    await user.keyboard("{Control>}{Shift>}" + key + "{/Shift}{/Control}");
    await waitFor(() => {
      expect(
        continuitySidebarLink(main.id)
          .querySelector('[data-slot="sidebar-thread-title"]')
          ?.textContent?.trim(),
      ).toBe(title);
    });
    expect(screen.queryByLabelText("Search emoji")).toBeNull();
  }
});

async function newChat() {
  let server: ComposerDraftResponse = {
    draftUserMessage: null,
    draftAttachments: null,
    sync: DEFAULT_DRAFT_SYNC,
  };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, server);
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    const receipt = nextDraftReceipt(body.sync, body.sent);
    server = {
      ...readStoredDraftMessage(body.draftUserMessage),
      draftAttachments: body.draftAttachments ?? null,
      sync: receipt.sync,
    };
    return respond(200, receipt);
  });
  await setupPage({ context, path: "/" });
  return {
    editor: await findComposerEditor(),
    saved: () => {
      return server;
    },
  };
}
test("chat-whitespace-drafts-003 meaningful whitespace is preserved until the member clears the draft", async () => {
  const { editor, saved } = await newChat();
  const text = "  Harbor briefing\n\n    Third line";
  await fill(editor, text);
  await waitFor(() => {
    expect(draftPlainText(saved().draftUserMessage)).toBe(text);
  });
  await fill(editor, "  \t");
  await userEvent.keyboard("{Shift>}{Enter}{Enter}{/Shift}");
  await waitFor(() => {
    expect(saved()).toMatchObject({
      draftUserMessage: null,
      draftAttachments: null,
    });
  });
  expect(editor).not.toHaveTextContent("Harbor briefing");
});
test("chat-whitespace-drafts-005 a pasted space retains the attached file and the link to the other chat", async () => {
  const one = continuityThread(508, 1, "Port decisions"),
    other = continuityThread(508, 2, "Shipping notes"),
    file = continuityAttachment(508, 1, "manifest.txt");
  const reference = {
    type: "chat_thread" as const,
    threadId: other.id,
    titleSnapshot: "Shipping notes",
  };
  const item = {
    type: "file" as const,
    fileId: file.id,
    filenameSnapshot: file.filename,
    contentType: file.contentType,
  };
  const draft = continuityDraft(
    [{ type: "text", text: " " }, reference, item],
    [file],
  );
  const api = installContinuityWorkspace(context, {
    caseId: 508,
    threads: [one, other],
    drafts: new Map([[one.id, draft]]),
  });
  await setupPage({ context, path: "/chats/" + one.id, ...api.pageOptions });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Shipping notes");
  });
  await screen.findByText("manifest.txt");
  const user = userEvent.setup();
  await user.click(editor);
  await user.paste(" ");
  await waitFor(() => {
    const update = api.draftPatches
      .filter((p) => {
        return p.threadId === one.id;
      })
      .at(-1);
    expect(update?.draftUserMessage?.parts).toStrictEqual(
      expect.arrayContaining([reference, item]),
    );
    expect(update?.draftAttachments).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ id: file.id, filename: "manifest.txt" }),
      ]),
    );
  });
  expect(editor).toHaveTextContent("Shipping notes");
  expect(screen.getByText("manifest.txt")).toBeInTheDocument();
});

test("A missing workspace attachment is skipped locally until the user edits the restored draft", async () => {
  const missing = continuityAttachment(765, 1, "obsolete.txt");
  const workspace = installContinuityWorkspace(context, {
    caseId: 765,
    threads: [],
    resolveAttachment: () => {
      return "missing";
    },
  });
  const firstSave = context.mocks.deferred<ComposerDraftRequest>();
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, textContinuityDraft("Review the brief", [missing]));
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    firstSave.resolve(body);
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  });

  await setupPage({ context, path: "/", ...workspace.pageOptions });
  await screen.findByText(
    "obsolete.txt is no longer available. Upload it again to send.",
  );
  const editor = await findComposerEditor();
  expect(editor).toHaveTextContent("Review the brief");
  expect(queryFastControl("button", "Remove obsolete.txt")).toBeNull();
  await fill(editor, "Review the updated brief");
  const saved = await firstSave.promise;
  expect(draftPlainText(saved.draftUserMessage)).toBe(
    "Review the updated brief",
  );
  expect(saved.draftAttachments ?? []).toHaveLength(0);
});

test("Adding text to a file-only workspace draft keeps the referenced files in message order", async () => {
  const brief = continuityAttachment(765, 1, "brief.txt");
  const notes = continuityAttachment(765, 2, "notes.txt");
  const workspace = installContinuityWorkspace(context, {
    caseId: 765,
    threads: [],
  });
  const saved = context.mocks.deferred<ComposerDraftRequest>();
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      ...textContinuityDraft("", [brief, notes]),
      draftAttachments: [notes, continuityAttachment(765, 3, "old.txt"), brief],
    });
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    saved.resolve(body);
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  });

  await setupPage({ context, path: "/", ...workspace.pageOptions });
  await findFastControl("button", "Remove brief.txt");
  await findFastControl("button", "Remove notes.txt");
  const editor = await findComposerEditor();
  expect(editor.textContent).toBe("");
  await fill(editor, "Compare");
  await expect(saved.promise).resolves.toMatchObject({
    draftUserMessage: {
      parts: [
        { type: "file", fileId: brief.id },
        { type: "file", fileId: notes.id },
        { type: "text", text: "Compare" },
      ],
    },
    draftAttachments: [brief, notes],
  });
});

test("The member workspace saves a blank draft after whitespace-only input", async () => {
  const saved = context.mocks.deferred<ComposerDraftResponse>();
  const blank = { draftUserMessage: null, draftAttachments: null };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, { ...blank, sync: DEFAULT_DRAFT_SYNC });
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    saved.resolve({
      ...readStoredDraftMessage(body.draftUserMessage),
      draftAttachments: body.draftAttachments ?? null,
    });
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  });
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  expect(editor.textContent).toBe("");
  await fill(editor, "  \t ");
  await expect(saved.promise).resolves.toStrictEqual(blank);
  await expect(findAction("button", "Send")).resolves.toBeDisabled();
});

test("The edited draft stays visible when the cancelled save returns late", async () => {
  const prior = context.mocks.deferred<AbortSignal>();
  const finish = context.mocks.deferred<void>();
  const boundary = context.mocks.deferred<void>();
  const saved = context.mocks.deferred<string>();
  context.mocks.api(
    composerDraftContract.patch,
    async ({ body, request, respond }) => {
      const content = draftPlainText(body.draftUserMessage);
      if (content === "old" && !prior.settled()) {
        prior.resolve(request.signal);
        await finish.promise;
        boundary.resolve();
      }
      if (content === "new" && !saved.settled()) {
        saved.resolve(content);
      }
      return respond(204);
    },
  );
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: false },
  });
  const editor = await findComposerEditor();
  await fill(editor, "old");
  const signal = await prior.promise;
  await fill(editor, "new");
  await expect(saved.promise).resolves.toBe("new");
  expect(signal.aborted).toBeTruthy();
  finish.resolve();
  await boundary.promise;
  expect(editor).toHaveTextContent("new");
});

test("realtime new chat applies remote input and saves the next edit against that full snapshot", async () => {
  const sync = {
    epoch: 0,
    revision: 1,
    ydoc: "AAA=",
    signature: "1".repeat(64),
  };
  const remote = {
    ...sync,
    revision: 2,
    ydoc: "second",
    signature: "2".repeat(64),
  };
  const saved = context.mocks.deferred<ComposerDraftRequest>();
  let current = { ...textContinuityDraft("First"), sync };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, current);
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    saved.resolve(body);
    return respond(200, { sync: { ...remote, revision: 3 }, refresh: false });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("First");
  });
  current = { ...textContinuityDraft("From phone"), sync: remote };
  context.mocks.ably.trigger("draftChanged:new", null);
  await waitFor(() => {
    expect(editor).toHaveTextContent("From phone");
  });
  await fill(editor, "From phone and web");
  await expect(saved.promise).resolves.toMatchObject({
    sync: remote,
    sent: false,
    draftUserMessage: { parts: [{ type: "text", text: "From phone and web" }] },
  });
});

test("realtime thread waits for message acceptance before starting the next draft epoch", async () => {
  const first = continuityThread(770, 1, "Deliver report");
  const workspace = installContinuityWorkspace(context, {
    caseId: 770,
    threads: [first],
  });
  const initial = {
    epoch: 2,
    revision: 4,
    ydoc: "full",
    signature: "3".repeat(64),
  };
  const received = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  const resets: number[] = [];
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      ...textContinuityDraft("Ready to send"),
      sync: initial,
    });
  });
  context.mocks.api(chatThreadDraftContract.sync, ({ body, respond }) => {
    if (body.sent && body.sync) {
      resets.push(body.sync.epoch);
    }
    return respond(200, {
      sync: { ...initial, ydoc: "AAA=", revision: 5, epoch: 3 },
      refresh: false,
    });
  });
  context.mocks.api(
    chatEventsContract.send,
    async ({ respond, withSignal }) => {
      received.resolve();
      await withSignal(pending.promise);
      return respond(201, { threadId: first.id });
    },
  );
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Ready to send");
  });
  click(await findFastControl("button", "Send"));
  await received.promise;
  expect(resets).toStrictEqual([]);
  pending.resolve();
  await waitFor(() => {
    expect(resets).toStrictEqual([2]);
  });
});

test.each(["notification", "reopen"])(
  "A failed trailing save protects the next edit after a successful send (%s)",
  async (source) => {
    const thread = continuityThread(775, 1, "Keep both messages");
    const other = continuityThread(775, 2, "Other notes");
    const workspace = installContinuityWorkspace(context, {
      caseId: 775,
      threads: [thread, other],
    });
    const sync = {
      epoch: 3,
      revision: 5,
      ydoc: "full",
      signature: "3".repeat(64),
    };
    const received = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    const next = { ...sync, epoch: 4, revision: 6, ydoc: "cleared" };
    const remote = { ...next, revision: 7, ydoc: "remote" };
    const failed = context.mocks.deferred<void>();
    const refreshed = context.mocks.deferred<void>();
    let updated = false;
    context.mocks.api(chatThreadDraftContract.get, ({ params, respond }) => {
      if (params.id === other.id) {
        return respond(200, { ...textContinuityDraft("Other message"), sync });
      }
      if (updated) {
        if (!refreshed.settled()) {
          refreshed.resolve();
        }
        return respond(200, {
          ...textContinuityDraft("Phone draft"),
          sync: remote,
        });
      }
      return respond(200, { ...textContinuityDraft("First request"), sync });
    });
    context.mocks.api(chatThreadDraftContract.sync, ({ body, respond }) => {
      if (body.sent) {
        return respond(200, { sync: next, refresh: false });
      }
      updated = true;
      failed.resolve();
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Draft could not be saved" },
      });
    });
    context.mocks.api(
      chatEventsContract.send,
      async ({ respond, withSignal }) => {
        received.resolve();
        await withSignal(release.promise);
        return respond(201, { threadId: thread.id });
      },
    );
    await setupPage({
      context,
      path: "/chats/" + thread.id,
      ...workspace.pageOptions,
      featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
    });
    const editor = await findComposerEditor();
    await waitFor(() => {
      expect(editor).toHaveTextContent("First request");
    });
    click(await findFastControl("button", "Send"));
    await received.promise;
    await fill(editor, "Next request");
    await act(async () => {
      release.resolve();
      await failed.promise;
    });
    if (source === "notification") {
      await act(async () => {
        context.mocks.ably.trigger("draftChanged:" + thread.id, remote);
        await refreshed.promise;
      });
    } else {
      click(continuitySidebarLink(other.id));
      await screen.findByText("Other message");
      click(continuitySidebarLink(thread.id));
      await refreshed.promise;
    }
    await expect(findComposerEditor()).resolves.toHaveTextContent(
      "Next request",
    );
  },
);

test("A rejected send saves the next edit without advancing the draft epoch", async () => {
  const thread = continuityThread(774, 1, "Keep both messages");
  const workspace = installContinuityWorkspace(context, {
    caseId: 774,
    threads: [thread],
  });
  const sync = {
    epoch: 3,
    revision: 5,
    ydoc: "full",
    signature: "3".repeat(64),
  };
  const received = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const saved: ChatThreadDraftRequest[] = [];
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, { ...textContinuityDraft("First request"), sync });
  });
  context.mocks.api(chatThreadDraftContract.sync, ({ body, respond }) => {
    saved.push(body);
    return respond(200, { sync: { ...sync, revision: 6 }, refresh: false });
  });
  context.mocks.api(
    chatEventsContract.send,
    async ({ respond, withSignal }) => {
      received.resolve();
      await withSignal(release.promise);
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Request rejected" },
      });
    },
  );
  await setupPage({
    context,
    path: "/chats/" + thread.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("First request");
  });
  click(await findFastControl("button", "Send"));
  await received.promise;
  await fill(editor, "Next request");
  release.resolve();
  await findEnabledButton("Retry sending message");
  await waitFor(() => {
    expect(saved).toMatchObject([
      {
        sync,
        sent: false,
        draftUserMessage: { parts: [{ type: "text", text: "Next request" }] },
      },
    ]);
  });
  expect(editor).toHaveTextContent("Next request");
});

async function leaveCreatingChat() {
  window.history.pushState(null, "", "/works");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await screen.findByRole("heading", { name: "Other channels" });
}

test.each([
  "first send",
  "retry",
  "leave during retry",
  "leave during subscription",
])(
  "a new chat saves the web draft and applies the next phone edit (%s)",
  async (scenario) => {
    const retry = scenario !== "first send";
    const sync = {
      epoch: 0,
      revision: 1,
      ydoc: "initial",
      signature: "1".repeat(64),
    };
    const sent = context.mocks.deferred<void>();
    const receipt = { epoch: 0, revision: 2, signature: "2".repeat(64) };
    const creating = context.mocks.deferred<string>();
    const confirm = context.mocks.deferred<void>();
    createChatRunFixtures(context).installRunChat({
      selectedModel: "claude-sonnet-5",
      onRunCreate() {
        sent.resolve();
      },
    });
    installChatListRunModels(context);
    installChatListStream(context, { caseId: 771, snapshot: [] });
    context.mocks.api(composerDraftContract.get, ({ respond }) => {
      return respond(200, {
        ...textContinuityDraft("Start the conversation"),
        sync,
      });
    });
    context.mocks.api(composerDraftContract.sync, ({ respond }) => {
      return respond(200, {
        sync: { ...sync, epoch: 1, revision: 2, ydoc: "AAA=" },
        refresh: false,
      });
    });
    context.mocks.api(
      chatThreadsContract.create,
      async ({ body, respond, withSignal }) => {
        const id = body.clientThreadId!;
        if (!creating.settled()) {
          creating.resolve(id);
          if (retry) {
            return respond(400, {
              error: { code: "BAD_REQUEST", message: "Creation failed" },
            });
          }
        }
        await withSignal(confirm.promise);
        return respond(201, {
          id,
          title: null,
          createdAt: "2026-11-23T00:00:00Z",
          selectedModel: body.model ?? "claude-sonnet-5",
          serviceTier: null,
        });
      },
    );
    let current = { ...textContinuityDraft(""), sync };
    context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
      return respond(200, current);
    });
    context.mocks.api(
      chatThreadDraftContract.sync,
      ({ body, params, respond }) => {
        current = {
          ...textContinuityDraft(draftPlainText(body.draftUserMessage)),
          sync: { ...receipt, ydoc: "web" },
        };
        context.mocks.ably.trigger("draftChanged:" + params.id, receipt);
        return respond(200, { sync: current.sync, refresh: false });
      },
    );
    await setupPage({
      context,
      path: "/",
      featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
    });
    const editor = await findComposerEditor();
    await waitFor(() => {
      expect(editor).toHaveTextContent("Start the conversation");
    });
    click(await findEnabledButton("Send"));
    const id = await creating.promise;
    await waitFor(() => {
      expect(location.pathname).toBe("/chats/" + id);
    });
    await screen.findByText("Start the conversation");
    const subscription = context.mocks.ably.deferSubscribeOnChannel(
      "user-org:test-user-123:org_default",
      "draftChanged:" + id,
    );
    if (retry) {
      const retryButton = await findEnabledButton("Retry sending message");
      await fill(await findComposerEditor(), "Web edit");
      click(retryButton);
    }
    if (scenario === "leave during retry") {
      await leaveCreatingChat();
    }
    confirm.resolve();
    await sent.promise;
    if (scenario === "leave during subscription") {
      await subscription.started;
      await leaveCreatingChat();
    }
    if (
      scenario === "leave during retry" ||
      scenario === "leave during subscription"
    ) {
      window.history.pushState(null, "", "/chats/" + id);
      window.dispatchEvent(new PopStateEvent("popstate"));
    }
    await subscription.started;
    current = { ...textContinuityDraft("First draft from phone"), sync };
    subscription.attach();
    const next = await findComposerEditor();
    await waitFor(() => {
      expect(next).toHaveTextContent(
        retry ? "Web edit" : "First draft from phone",
      );
    });
    if (!retry) {
      await fill(next, "Web edit");
    }
    await waitFor(() => {
      expect(next).toHaveTextContent("Web edit");
      expect(draftPlainText(current.draftUserMessage)).toBe("Web edit");
    });
    const topic = "draftChanged:" + id;
    context.mocks.ably.trigger(topic, {
      epoch: 0,
      revision: 1,
      signature: sync.signature,
    });
    const update = { epoch: 0, revision: 3, signature: "3".repeat(64) };
    current = {
      ...textContinuityDraft("Updated on phone"),
      sync: { ...update, ydoc: "second" },
    };
    context.mocks.ably.trigger(topic, update);
    await waitFor(() => {
      expect(next).toHaveTextContent("Updated on phone");
    });
  },
);

test.each(["Error", "AbortError"])(
  "a draft subscription failure stops opening the chat before reading the draft (%s)",
  async (name) => {
    const thread = continuityThread(765, 1, "Shared notes");
    const workspace = installContinuityWorkspace(context, {
      caseId: 765,
      threads: [thread],
    });
    const subscription = context.mocks.ably.deferSubscribeOnChannel(
      "user-org:chat-list-user-965:chat-list-org-965",
      "draftChanged:" + thread.id,
    );
    let reads = 0;
    context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
      reads++;
      return respond(200, textContinuityDraft("Old notes"));
    });
    const page = await startPage({
      context,
      path: "/chats/" + thread.id,
      ...workspace.pageOptions,
      featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
    });
    await subscription.started;
    const failure = new Error("Draft subscription failed");
    failure.name = name;
    subscription.fail(failure);
    await expect(page.ready).rejects.toBe(failure);
    expect(reads).toBe(0);
  },
);

test("a draft notification before the save receipt still applies a concurrent deletion at the same revision", async () => {
  const initial = {
    epoch: 0,
    revision: 1,
    signature: "1".repeat(64),
    ydoc: "initial",
  };
  const branch = {
    epoch: 0,
    revision: 3,
    signature: "2".repeat(64),
    ydoc: "branch",
  };
  const merged = { epoch: 0, revision: 3, signature: "3".repeat(64) };
  let current = { ...textContinuityDraft("First draft"), sync: initial };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, current);
  });
  context.mocks.api(composerDraftContract.sync, ({ respond }) => {
    current = {
      ...textContinuityDraft("First edit"),
      sync: { ...merged, ydoc: "merged" },
    };
    context.mocks.ably.trigger("draftChanged:new", merged);
    return respond(200, { sync: branch, refresh: true });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("First draft");
  });
  await fill(editor, "First draft edit");
  await waitFor(() => {
    expect(editor).toHaveTextContent("First edit");
  });
});

test("a refresh during an in-flight save applies the merged draft at the receipt revision", async () => {
  const first = continuityThread(772, 1, "Shared draft");
  const workspace = installContinuityWorkspace(context, {
    caseId: 772,
    threads: [first],
  });
  const sync = {
    epoch: 0,
    revision: 1,
    ydoc: "initial",
    signature: "1".repeat(64),
  };
  const saving = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const reads: string[] = [];
  let current = { ...textContinuityDraft("Initial"), sync };
  context.mocks.api(chatThreadDraftContract.get, ({ params, respond }) => {
    reads.push(params.id);
    return respond(200, current);
  });
  context.mocks.api(
    chatThreadDraftContract.sync,
    async ({ respond, withSignal }) => {
      saving.resolve();
      await withSignal(release.promise);
      return respond(200, {
        sync: { ...sync, revision: 3, ydoc: "branch" },
        refresh: true,
      });
    },
  );
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Initial");
  });
  await fill(editor, "Initial web");
  await saving.promise;
  current = {
    ...textContinuityDraft("Phone Initial web"),
    sync: { ...sync, revision: 3, ydoc: "merged" },
  };
  // An older publisher may include a snapshot that is already out of date.
  context.mocks.ably.trigger("draftChanged:" + first.id, {
    ...textContinuityDraft("Phone Initial"),
    sync: { ...sync, revision: 2, ydoc: "phone" },
  });
  await waitFor(() => {
    expect(reads).toStrictEqual([first.id, first.id]);
  });
  expect(editor.textContent).toBe("Initial web");
  release.resolve();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Phone Initial web");
  });
  expect(reads).toStrictEqual([first.id, first.id]);
});

test("Returning to New chat saves fresh edits while the previous page's draft save is pending", async () => {
  const sync = {
    epoch: 0,
    revision: 1,
    ydoc: "AAA=",
    signature: "1".repeat(64),
  };
  const started = context.mocks.deferred<void>();
  const token = context.mocks.deferred<string>();
  const saved: string[] = [];
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, { ...textContinuityDraft("First"), sync });
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    saved.push(draftPlainText(body.draftUserMessage));
    return respond(200, { sync: { ...sync, revision: 2 }, refresh: false });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("First");
  });
  // The SDK may still be reading a token when the first page goes away.
  mockedClerk.sessionGetToken.mockImplementationOnce(() => {
    started.resolve();
    return token.promise;
  });
  await fill(editor, "old");
  await started.promise;
  await fill(editor, "queued");
  window.history.pushState(null, "", "/works");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await waitFor(() => {
    expect(editor).not.toBeInTheDocument();
  });
  window.history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await fill(await findComposerEditor(), "fresh");
  token.resolve("previous-page-token");
  await waitFor(() => {
    expect(saved).toStrictEqual(["fresh"]);
  });
});

test("Realtime draft typing coalesces rapid edits and serializes behind an in-flight save", async () => {
  const initial = {
    epoch: 0,
    revision: 1,
    ydoc: "AAA=",
    signature: "1".repeat(64),
  };
  const firstStarted = context.mocks.deferred<AbortSignal>();
  const releaseFirst = context.mocks.deferred<void>();
  const requests: { readonly text: string; readonly revision: number }[] = [];
  let revision = initial.revision;
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: null,
      draftAttachments: null,
      sync: initial,
    });
  });
  context.mocks.api(
    composerDraftContract.sync,
    async ({ body, request, respond }) => {
      if (!body.sync) {
        throw new Error("Expected realtime draft sync baseline");
      }
      const text = draftPlainText(body.draftUserMessage);
      requests.push({ text, revision: body.sync.revision });
      if (requests.length === 1) {
        firstStarted.resolve(request.signal);
        await releaseFirst.promise;
      }
      revision += 1;
      return respond(200, {
        sync: {
          ...body.sync,
          revision,
          ydoc: `rev-${revision}`,
          signature: String(revision).repeat(64),
        },
        refresh: false,
      });
    },
  );
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  await user.type(editor, "abc");
  const firstSignal = await firstStarted.promise;
  expect(requests).toStrictEqual([{ text: "abc", revision: 1 }]);

  await user.type(editor, "def");
  expect(firstSignal.aborted).toBeFalsy();
  releaseFirst.resolve();

  await waitFor(() => {
    expect(requests).toStrictEqual([
      { text: "abc", revision: 1 },
      { text: "abcdef", revision: 2 },
    ]);
  });
});

test("realtime remote text updates reuse mounted attachments without re-fetching file URLs", async () => {
  const thread = continuityThread(774, 1, "Circuit debug");
  const photo = continuityAttachment(
    774,
    1,
    "photo.jpg",
    "image/jpeg",
    4_100_000,
  );
  const notes = continuityAttachment(774, 2, "notes.txt", "text/plain", 128);
  const resolvedFileIds: string[] = [];
  const workspace = installContinuityWorkspace(context, {
    caseId: 774,
    threads: [thread],
    resolveAttachment(fileId) {
      resolvedFileIds.push(fileId);
      return "available";
    },
  });
  function draftWithFiles(
    text: string,
    files: readonly (typeof photo)[],
    revision: number,
  ) {
    return {
      ...continuityDraft(
        [
          { type: "text", text },
          ...files.map((file) => {
            return {
              type: "file" as const,
              fileId: file.id,
              filenameSnapshot: file.filename,
              contentType: file.contentType,
            };
          }),
        ],
        [...files],
      ),
      sync: {
        epoch: 0,
        revision,
        ydoc: `rev-${revision}`,
        signature: String(revision).repeat(64),
      },
    };
  }
  let current = draftWithFiles("Draft v1", [photo], 1);
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, current);
  });
  await setupPage({
    context,
    path: "/chats/" + thread.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: true },
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Draft v1");
  });
  const initialPhotoRemoveButton = await findAction(
    "button",
    "Remove photo.jpg",
  );
  expect(resolvedFileIds).toStrictEqual([photo.id]);

  current = draftWithFiles("Draft v2 from phone", [photo], 2);
  context.mocks.ably.trigger("draftChanged:" + thread.id, {
    epoch: 0,
    revision: 2,
    signature: current.sync.signature,
  });
  await waitFor(() => {
    expect(editor).toHaveTextContent("Draft v2 from phone");
  });
  expect(queryFastControl("button", "Remove photo.jpg")).toBe(
    initialPhotoRemoveButton,
  );
  expect(resolvedFileIds).toStrictEqual([photo.id]);

  current = draftWithFiles("Draft v3 with second file", [photo, notes], 3);
  context.mocks.ably.trigger("draftChanged:" + thread.id, {
    epoch: 0,
    revision: 3,
    signature: current.sync.signature,
  });
  await waitFor(() => {
    expect(editor).toHaveTextContent("Draft v3 with second file");
    expect(queryFastControl("button", "Remove notes.txt")).toBeInTheDocument();
  });
  expect(queryFastControl("button", "Remove photo.jpg")).toBe(
    initialPhotoRemoveButton,
  );
  expect(resolvedFileIds).toStrictEqual([photo.id, notes.id]);

  current = draftWithFiles("Draft v4 photo removed", [notes], 4);
  context.mocks.ably.trigger("draftChanged:" + thread.id, {
    epoch: 0,
    revision: 4,
    signature: current.sync.signature,
  });
  await waitFor(() => {
    expect(editor).toHaveTextContent("Draft v4 photo removed");
    expect(
      queryFastControl("button", "Remove photo.jpg"),
    ).not.toBeInTheDocument();
  });
  expect(queryFastControl("button", "Remove notes.txt")).toBeInTheDocument();
  expect(resolvedFileIds).toStrictEqual([photo.id, notes.id]);
});
