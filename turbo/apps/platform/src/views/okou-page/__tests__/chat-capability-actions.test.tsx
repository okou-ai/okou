import { mailUrl } from "./chat-capability-mail-test-helpers.ts";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_THREAD_ID,
  mockAttachmentChat,
  mockSplitAttachmentChats,
  SECOND_ATTACHMENT_THREAD_ID,
} from "./chat-attachment-test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  selectPassage,
} from "./chat-capability-test-helpers.ts";
import { parseChatClipboardPayload } from "./chat-clipboard-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  findLink,
  getWorkHistoryToggle,
  promptEvent,
  publishRunUpdate,
  queryButton,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";

const context = testContext();

test("chat-capability-feedback-002 sending a quoted comment preserves the existing text and attachment", async () => {
  const file = "review-notes.txt",
    passage = "Inspect the staged delivery.",
    note = "Mention the alternate route.",
    message = "Here is my review.";
  const sent = context.mocks.deferred<UserMessageDocument | undefined>();
  createChatRunFixtures(context).installRunChat({
    chatEvents: completedConversation(passage),
    onSendRequest(body) {
      sent.resolve(body.userMessage);
    },
  });
  context.mocks.upload.success({
    id: "review-file",
    filename: file,
    contentType: "text/plain",
    size: 6,
    url: "https://cdn.vm7.io/review-notes.txt",
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText(passage);
  const user = userEvent.setup({ delay: null });
  await user.type(await screen.findByLabelText("Message"), message);
  await user.upload(
    await screen.findByLabelText("Attach", { selector: "input" }),
    new File(["review"], file, { type: "text/plain" }),
  );
  await screen.findByText(file);
  await selectPassage(passage);
  click(await findButton("Quote"));
  await user.type(
    await screen.findByRole("textbox", {
      name: "Ask or comment on this quote",
    }),
    note,
  );
  click(await findEnabledButton("Send"));
  const submission = await sent.promise;
  expect(
    submission?.parts
      .filter((part) => {
        return part.type === "text";
      })
      .map((part) => {
        return part.text.trim();
      }),
  ).toContain(message);
  expect(submission?.parts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        type: "file",
        fileId: "review-file",
        filenameSnapshot: file,
      }),
      expect.objectContaining({
        type: "feedback",
        quote: passage,
        note: [{ type: "text", text: note }],
      }),
    ]),
  );
  await screen.findByText(note);
});

test("chat-capability-feedback-submission-001 sending a quoted correction clears the editor and posts it to this chat", async () => {
  const runId = crypto.randomUUID(),
    passage = "Inspect the east loading dock",
    comment = "Please use the west loading dock.";
  const unavailable = "retired-dispatch-model";
  const submission = context.mocks.deferred<UserMessageDocument | undefined>();
  createChatRunFixtures(context).installRunChat({
    onSendRequest(body) {
      if ((body.threadId ?? body.clientThreadId) === RUN_THREAD_ID) {
        submission.resolve(body.userMessage);
      }
    },
    selectedModel: unavailable,
    chatEvents: [
      promptEvent({
        id: runId,
        runId,
        seqId: 1,
        text: "Check the dispatch instructions",
      }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 2,
        text: passage,
      }),
      completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }),
    ],
  });
  context.mocks.data.userModelPreference({
    selectedModel: unavailable,
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
    updatedAt: null,
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const source = await screen.findByText(passage);
  const transcript = source.closest<HTMLElement>("[data-message-container]")!;
  await selectPassage(passage);
  click(await findButton("Quote"));
  const note = await screen.findByRole("textbox", {
    name: "Ask or comment on this quote",
  });
  // The note shares a contenteditable with the quote. Select-all would replace both.
  await userEvent.setup({ delay: null }).type(note, comment);
  click(await findEnabledButton("Send"));
  const document = await submission.promise;
  const feedback = document?.parts.find((part) => {
    return part.type === "feedback";
  });
  expect(feedback?.quote).toBe(passage);
  expect(feedback?.note).toStrictEqual([{ type: "text", text: comment }]);
  const posted = await within(transcript).findByText(comment);
  const row = posted.closest<HTMLElement>("[data-chat-scroll-anchor-event-id]");
  expect(row).toBeInTheDocument();
  expect(row).toHaveTextContent(passage);
  expect(posted).toBeVisible();
  await waitFor(() => {
    return expect(
      screen.queryByRole("textbox", { name: "Ask or comment on this quote" }),
    ).toBeNull();
  });
});

test("chat-capability-mail-feedback-001 sending a draft quote keeps its mail source and comment together", async () => {
  const id = crypto.randomUUID(),
    run = crypto.randomUUID(),
    url = mailUrl(context, id);
  const passage = "launch review to Monday morning",
    comment = "Rewrite this as a clear scheduling request";
  const sent = context.mocks.deferred<UserMessageDocument | undefined>();
  createChatRunFixtures(context).installRunChat({
    onSendRequest(body) {
      if ((body.threadId ?? body.clientThreadId) === RUN_THREAD_ID) {
        sent.resolve(body.userMessage);
      }
    },
    chatEvents: [
      promptEvent({
        id: run,
        runId: run,
        seqId: 1,
        text: "Prepare the launch email",
      }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId: run,
        seqId: 2,
        text: url,
      }),
      completedEvent({ id: crypto.randomUUID(), runId: run, seqId: 3 }),
    ],
  });
  context.mocks.api(mailContract.getDraft, ({ respond }) => {
    return respond(200, {
      mailDraftId: id,
      mailDraftUrl: url,
      mailDraft: {
        provider: "gmail",
        gmailDraftId: "draft-launch",
        gmailThreadId: "launch-thread",
        gmailMessageId: "draft-message",
        version: 3,
        from: "dispatch@example.org",
        to: ["team@example.org"],
        cc: [],
        bcc: [],
        subject: "Proposed launch review",
        body: "Move the " + passage + ".",
        references: [],
        status: "draft",
        detailAvailable: true,
        createdAt: "2026-09-01T12:00:00Z",
        updatedAt: "2026-09-01T12:00:00Z",
        attachments: [],
      },
    });
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  click(await screen.findByText("Proposed launch review"));
  await screen.findByText("Move the " + passage + ".");
  await selectPassage(passage);
  click(await findButton("Quote"));
  const editor = await screen.findByRole("textbox", {
    name: "Ask or comment on this quote",
  });
  await userEvent.setup({ delay: null }).type(editor, comment);
  click(await findEnabledButton("Send"));
  const feedback = (await sent.promise)?.parts.find((p) => {
    return p.type === "feedback";
  });
  expect(feedback).toMatchObject({
    quote: passage,
    note: [{ type: "text", text: comment }],
    source: { type: "mail", id, status: "draft" },
  });
  const posted = await screen.findByText(comment);
  const row = posted.closest<HTMLElement>(
    "[data-chat-scroll-anchor-event-id]",
  )!;
  expect(
    within(row).getByText("Quoted from an email draft"),
  ).toBeInTheDocument();
});

const { installRunChat } = createChatRunFixtures(context);
const LAUNCH_RUN_ID = "d0000000-0000-4000-a000-000000000c01";
const DIGEST_RUN_ID = "d0000000-0000-4000-a000-000000000c02";
const LEGACY_RUN_ID = "d0000000-0000-4000-a000-000000000c03";

async function openDebugChat(
  chatEvents: MockChatEventInput[],
  {
    activeRunIds = [],
    debug = true,
  }: {
    activeRunIds?: string[];
    debug?: boolean;
  } = {},
): Promise<void> {
  installRunChat({ chatEvents, activeRunIds });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.OkouDebug]: debug },
  });
  await readyChat();
}

/** The action row under the user message that shows `text`. */
async function messageActions(text: string): Promise<HTMLElement> {
  return await waitFor(() => {
    const rows = document.querySelectorAll<HTMLElement>(
      "[data-chat-user-message-actions]",
    );
    const row = [...rows].find((candidate) => {
      return candidate.parentElement?.textContent?.includes(text);
    });
    if (!row) {
      throw new Error(`Expected actions for "${text}"`);
    }
    return row;
  });
}

function control(
  role: "button" | "link",
  name: string,
  container: HTMLElement,
): HTMLElement | undefined {
  return queryAllByRoleFast(role, container).find((candidate) => {
    return candidate.getAttribute("aria-label") === name;
  });
}

/** The text the latest Copy put on the clipboard, plain or rich. */
async function copiedText(clipboard: {
  readonly plain: { readonly writes: readonly string[] };
  readonly rich: { readonly writes: readonly ClipboardItem[][] };
}): Promise<string | undefined> {
  const item = clipboard.rich.writes.at(-1)?.[0];
  if (item) {
    return await (await item.getType("text/plain")).text();
  }
  return clipboard.plain.writes.at(-1);
}

test("Copy workflow trigger bubbles", async () => {
  const clipboard = {
    plain: context.mocks.browser.clipboardWriteText(),
    rich: context.mocks.browser.clipboardWrite(),
  };
  await openDebugChat([
    {
      id: "digest-trigger",
      role: "user",
      eventType: "input.automation",
      content: null,
      runId: DIGEST_RUN_ID,
      seqId: 1,
      createdAt: "2026-11-20T07:00:00.000Z",
      userMessage: {
        version: 1,
        parts: [
          { type: "automation", workflowName: "Weekly digest" },
          { type: "text", text: "Summarize this week's launches" },
        ],
      },
    },
    {
      id: "legacy-trigger",
      role: "user",
      eventType: "input.automation",
      content: null,
      runId: LEGACY_RUN_ID,
      seqId: 2,
      createdAt: "2026-11-20T07:05:00.000Z",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "automation",
            workflowName: "CRM sync",
            automationBrief: "Sync the CRM notes",
          },
        ],
      },
    },
  ]);
  const digest = await messageActions("Summarize this week's launches");
  const legacy = await messageActions("Sync the CRM notes");
  expect(control("link", "View run logs", digest)).toHaveAttribute(
    "href",
    `https://debug.okou.ai/runs/${DIGEST_RUN_ID}`,
  );

  click(control("button", "Copy message", digest) as HTMLElement);
  await waitFor(async () => {
    await expect(copiedText(clipboard)).resolves.toBe(
      "Summarize this week's launches",
    );
  });
  click(control("button", "Copy message", legacy) as HTMLElement);
  await waitFor(async () => {
    await expect(copiedText(clipboard)).resolves.toBe("Sync the CRM notes");
  });
});

test("opens the Run on the debug site", async () => {
  await openDebugChat([
    {
      role: "user",
      content: "A dispatched message",
      runId: LAUNCH_RUN_ID,
      seqId: 1,
      createdAt: "2026-11-20T07:00:00.000Z",
    },
    {
      role: "user",
      content: "A message without a Run",
      runId: undefined,
      seqId: 2,
      createdAt: "2026-11-20T07:01:00.000Z",
    },
  ]);

  const actions = await messageActions("A dispatched message");
  const link = control("link", "View run logs", actions);
  expect(link).toHaveAttribute(
    "href",
    `https://debug.okou.ai/runs/${LAUNCH_RUN_ID}`,
  );
  expect(link).toHaveAttribute("target", "_blank");
  expect(link).toHaveAttribute("rel", "noopener noreferrer");
  const withoutRun = await messageActions("A message without a Run");
  expect(control("link", "View run logs", withoutRun)).toBeUndefined();
});

test("Copy and paste a structured chat message from the keyboard without flattening it", async () => {
  // user-event installs its own clipboard, so the boundary mock follows it.
  const user = userEvent.setup({ delay: null });
  const clipboard = context.mocks.browser.clipboardWrite();
  await openDebugChat(
    [
      {
        id: "structured-prompt",
        role: "user",
        // Older clients stored a flattened copy beside the structured message.
        content: "Legacy flattened launch notes",
        runId: LAUNCH_RUN_ID,
        seqId: 1,
        createdAt: "2026-11-20T07:00:00.000Z",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Tighten the launch plan" },
            {
              type: "file",
              fileId: "file-launch-plan",
              filenameSnapshot: "launch-plan.pdf",
              contentType: "application/pdf",
            },
            {
              type: "feedback",
              quote: "Q3 revenue target",
              note: [{ type: "text", text: "Use the revised forecast" }],
            },
            {
              type: "template",
              titleSnapshot: "Launch deck",
              template: {
                type: "presentation",
                selection: { templateId: "launch-deck" },
              },
            },
          ],
        },
      },
    ],
    { debug: false },
  );
  const actions = await messageActions("Tighten the launch plan");
  expect(control("link", "View run logs", actions)).toBeUndefined();

  control("button", "Copy message", actions)?.focus();
  await user.keyboard("{Enter}");

  const item = await waitFor(() => {
    const written = clipboard.writes.at(-1)?.[0];
    if (!written) {
      throw new Error("Expected a rich clipboard write");
    }
    return written;
  });
  const plain = await (await item.getType("text/plain")).text();
  const html = await (await item.getType("text/html")).text();
  expect(plain).toMatch(/^Tighten the launch plan\n/u);
  // One attachment, named and linked by its private file URL.
  expect(plain).toMatch(
    /\n\nAttachments:\n- launch-plan\.pdf: http:\/\/localhost\/api\/web\/file-url\?file_id=file-launch-plan$/u,
  );
  expect(plain).not.toContain("Legacy flattened launch notes");
  expect(html).not.toContain("Legacy flattened launch notes");
  const exported = parseChatClipboardPayload(html);
  expect(exported.text).toContain("Tighten the launch plan");
  expect(exported.attachments).toMatchObject([
    {
      id: "file-launch-plan",
      filename: "launch-plan.pdf",
      url: new URL(
        "/api/web/file-url?file_id=file-launch-plan",
        location.origin,
      ).href,
    },
  ]);

  const composer = screen.getByRole("textbox", { name: "Message" });
  await user.click(composer);
  const pasted = new DataTransfer();
  pasted.setData("text/plain", plain);
  pasted.setData("text/html", html);
  await user.paste(pasted);

  const card = composer.closest<HTMLElement>(
    '[data-slot="chat-composer-card"]',
  );
  if (!card) {
    throw new Error("Expected the composer card");
  }
  await waitFor(() => {
    expect(control("button", "Remove launch-plan.pdf", card)).toBeDefined();
  });
  expect(composer).toHaveTextContent("Tighten the launch plan");
  expect(card).toHaveTextContent("Use the revised forecast");
  expect(card).not.toHaveTextContent("Legacy flattened launch notes");
  expect(card).toHaveTextContent("Launch deck");
});

async function openWorkflowHistory() {
  const history: MockChatEventInput[] = [];
  const workflows = [
    {
      runId: "33ab3b66-64a5-49d9-b22e-e43d0dec7901",
      name: "Policy digest",
      evidence: "Read the review guidelines.",
      result: "The policy digest is ready.",
    },
    {
      runId: "1009fa1f-6363-498a-926a-00ff3ea52b01",
      name: "Launch digest",
      evidence: "Read the launch calendar.",
      result: "The launch digest is ready.",
    },
  ] as const;
  const active = "464186e9-104b-49c4-ad59-fdc6ba81909c";
  function workflowInput(
    runId: string,
    name: string,
    seqId: number,
  ): MockChatEventInput {
    return {
      id: runId,
      eventType: "input.automation",
      runId,
      seqId,
      createdAt: "2026-08-01T10:00:00Z",
      content: null,
      userMessage: {
        version: 1,
        parts: [
          { type: "automation", workflowName: name, automationBrief: name },
        ],
      },
    };
  }
  for (const [
    index,
    { runId, name, evidence, result },
  ] of workflows.entries()) {
    const first = 1 + index * 4;
    history.push(
      workflowInput(runId, name, first),
      assistantEvent({
        id: runId + "-evidence",
        seqId: first + 1,
        runId,
        text: evidence,
      }),
      assistantEvent({
        id: runId + "-result",
        seqId: first + 2,
        runId,
        text: result,
      }),
      completedEvent({ id: runId + "-done", seqId: first + 3, runId }),
    );
  }
  history.push(workflowInput(active, "Current digest", 9));
  createChatRunFixtures(context).installRunChat({
    chatEvents: history,
    activeRunIds: [active],
  });
  await setupPage({ context, path: RUN_PATH });
  return { history, workflows, active };
}

test("chat-capability-run-history-001 expands evidence for one completed workflow while the current run keeps thinking", async () => {
  const {
    workflows: [policy, launch],
  } = await openWorkflowHistory();
  const policyTurn = (
    await screen.findByText(policy.result)
  ).closest<HTMLElement>('[data-role="assistant"]')!;
  const launchTurn = screen
    .getByText(launch.result)
    .closest<HTMLElement>('[data-role="assistant"]')!;
  expect(screen.queryByText(policy.evidence)).toBeNull();
  expect(screen.queryByText(launch.evidence)).toBeNull();
  expect(getWorkHistoryToggle("collapsed", launchTurn)).toBeVisible();
  click(getWorkHistoryToggle("collapsed", policyTurn));
  await expect(
    within(policyTurn).findByText(policy.evidence),
  ).resolves.toBeVisible();
  expect(screen.queryByText(launch.evidence)).toBeNull();
  await expect(screen.findByText("Thinking...")).resolves.toBeVisible();
});

test("a live workflow publishes its result in a separate reply from the completed launch digest", async () => {
  const {
    history,
    workflows: [, launch],
    active,
  } = await openWorkflowHistory();
  await expect(screen.findByText("Thinking...")).resolves.toBeVisible();
  const earlier = screen
    .getByText(launch.result)
    .closest<HTMLElement>('[data-role="assistant"]')!;
  history.push(
    assistantEvent({
      id: active + "-result",
      seqId: 10,
      runId: active,
      text: "Current digest is ready.",
    }),
  );
  publishRunUpdate();

  const current = await screen.findByText("Current digest is ready.");
  expect(current).toBeVisible();
  expect(within(earlier).getByText(launch.result)).toBeVisible();
  const currentTurn = current.closest<HTMLElement>('[data-role="assistant"]');
  expect(currentTurn).toBeTruthy();
  expect(currentTurn).not.toBe(earlier);
});

const historyCreatedAt = "2026-10-01T11:00:00Z";
const historyRunId = "0f1b14c5-bb0c-4fff-b889-856c59166e46";

test("chat-capability-history-visibility-002 keeps the four saved template names readable in the sent message", async () => {
  const templates = [
    {
      type: "template",
      titleSnapshot: "Quarterly Storyboard",
      template: {
        type: "presentation",
        selection: { templateId: "storyboard" },
      },
    },
    {
      type: "template",
      titleSnapshot: "Warm Documentary",
      template: { type: "video", selection: { stylePresetId: "documentary" } },
    },
    {
      type: "template",
      titleSnapshot: "Paper Cutout",
      template: {
        type: "illustration",
        selection: { illustrationStyleId: "cutout" },
      },
    },
    {
      type: "template",
      titleSnapshot: "Editorial Landing Page",
      template: {
        type: "website",
        selection: { websiteTemplateId: "editorial" },
      },
    },
  ] satisfies UserMessageDocument["parts"];
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "user",
        content: null,
        createdAt: historyCreatedAt,
        runId: historyRunId,
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Use our launch templates" },
            ...templates,
          ],
        },
      },
    ],
  });
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  const prompt = await screen.findByText("Use our launch templates");
  const turn = within(prompt.closest<HTMLElement>('[data-role="user"]')!);
  for (const template of templates) {
    const label = turn.getByText(template.titleSnapshot);
    expect(
      label.closest("button, a, [role=button], [role=link], [tabindex='0']"),
    ).toBeNull();
  }
});

test("chat-capability-history-visibility-003 switches from an active run to the finished chat and its answer", async () => {
  const question = "Collect launch responses";
  mockSplitAttachmentChats(
    context,
    {
      threadId: ATTACHMENT_THREAD_ID,
      title: "Ongoing collection",
      events: [
        {
          role: "user",
          content: question,
          createdAt: historyCreatedAt,
          runId: historyRunId,
        },
      ],
    },
    {
      threadId: SECOND_ATTACHMENT_THREAD_ID,
      title: "Published report",
      events: [
        {
          role: "user",
          content: "Publish the summary",
          createdAt: historyCreatedAt,
          runId: "690eb790-cd51-4501-82da-5ae78a51ac42",
        },
        {
          role: "assistant",
          content: "The summary is published",
          createdAt: historyCreatedAt,
          runId: "690eb790-cd51-4501-82da-5ae78a51ac42",
          runLifecycleEvent: "completed",
        },
      ],
    },
  );
  await setupPage({ context, path: `/chats/${ATTACHMENT_THREAD_ID}` });
  await screen.findByText(question);
  await screen.findByLabelText("Stop");
  click(await findLink("Published report"));
  await screen.findByText("The summary is published");
  expect(window.location.pathname).toBe(
    `/chats/${SECOND_ATTACHMENT_THREAD_ID}`,
  );
  expect(screen.queryByText(question)).not.toBeInTheDocument();
  expect(queryButton("Stop")).not.toBeInTheDocument();
});

const forwardingPassage = "launch plan has three careful stages";
async function startFork(actions: boolean) {
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation(
      forwardingPassage,
      "Unrelated revision feedback",
    ),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.SlashActions]: actions },
  });
  const original = await findComposerEditor();
  await fill(original, "Unfinished source notes");
  await screen.findByText(forwardingPassage);
  await selectPassage(forwardingPassage);
  return { original };
}

async function openForwardSuggestions(actions = false) {
  const { original } = await startFork(actions);
  click(await findFastControl("button", /^Fork(?! from here)/i));
  const dialog = await screen.findByRole("dialog");
  const editor = await within(dialog).findByRole("textbox", {
    name: "Message",
  });
  const user = userEvent.setup({ delay: null });
  const tail = editor.querySelector<HTMLElement>(
    "[data-feedback-note] p:last-child",
  );
  if (!tail) {
    throw new Error("The selected passage has no editable note");
  }
  await user.click(tail);
  const range = document.createRange();
  range.selectNodeContents(tail);
  range.collapse(false);
  const sel = window.getSelection()!;
  sel.removeAllRanges();
  sel.addRange(range);
  fireEvent(document, new Event("selectionchange"));
  await user.keyboard("Forward draft /");
  const menu = await screen.findByTestId("slash-workflow-menu");
  return { editor, dialog, original, menu, user };
}

function expectForwardDraft(
  editor: HTMLElement,
  dialog: HTMLElement,
  original: HTMLElement,
) {
  expect(editor).toHaveTextContent("Forward draft /");
  expect(editor).toHaveFocus();
  expect(dialog).toBeInTheDocument();
  expect(original).toHaveTextContent("Unfinished source notes");
}

test("chat-capability-voice-forwarding-003 composing Enter leaves the selected passage dialog and slash menu intact", async () => {
  const { editor, dialog, original, menu } = await openForwardSuggestions();
  fireEvent.compositionStart(editor);
  fireEvent.keyDown(editor, { key: "Enter", keyCode: 229, isComposing: true });
  expect(menu).toBeInTheDocument();
  fireEvent.compositionEnd(editor, { data: "" });
  expectForwardDraft(editor, dialog, original);
});

test("chat-capability-voice-forwarding-004 Escape closes suggestions inside the selected passage composer", async () => {
  const { editor, dialog, original, menu, user } =
    await openForwardSuggestions();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(menu).not.toBeInTheDocument();
  });
  expectForwardDraft(editor, dialog, original);
});

test("chat-capability-voice-forwarding-002 previewing Schedule keeps focus and both independent drafts", async () => {
  const { editor, original, dialog, menu, user } =
    await openForwardSuggestions(true);
  const schedule = await findFastControl("button", /^Schedule/, menu);
  await user.hover(schedule);
  await expect(
    within(menu).findByRole("region", { name: "Schedule" }),
  ).resolves.toBeVisible();
  expectForwardDraft(editor, dialog, original);
});
