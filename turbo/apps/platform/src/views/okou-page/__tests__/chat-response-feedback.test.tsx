// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import * as idb from "idb";
import {
  chatEventsContract,
  chatThreadEventsContract,
  chatThreadsContract,
  type ChatThreadEvent,
} from "@okouai/api-contracts/contracts/chat-threads";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, test, vi } from "vitest";

import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  chatEventRowsResponse,
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { readClipboardItemText } from "./chat-clipboard-test-helpers.ts";
import { chatListEvent } from "./chat-list-test-helpers.ts";
import {
  continuityEventRow,
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
  type MockChatEventInput,
} from "./chat-event-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
  publishRunUpdate,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";

vi.mock("idb", async () => {
  const actual = await vi.importActual<typeof import("idb")>("idb");
  return { ...actual };
});

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);
const RUN_ID = "b0000000-0000-4000-a000-000000000811";
const PROMPT_ID = "b0000000-0000-4000-a000-000000000812";
const RESPONSE_ID = "b0000000-0000-4000-a000-000000000813";
const COMPLETED_ID = "b0000000-0000-4000-a000-000000000814";
const RESPONSE = "The release checklist is ready for review.";
const FEEDBACK_LABEL = "Response feedback";
const LIKE = "Like" as const;
const LIKED = "Liked" as const;
const BAD_RESPONSE = "Bad response" as const;
const DIALOG_TITLE = "What could be better?";
const COMMENT_LABEL = "Additional feedback (optional)";

beforeEach(() => {
  context.mocks.posthog();
});

function feedbackEvents() {
  return context.mocks
    .posthog()
    .events.filter((event) => {
      return event.name === "chat_response_feedback_changed";
    })
    .map((event) => {
      return event.properties;
    });
}

// Control only the next storage open. The real IndexedDB transactions and
// upgrades still run, including during a fresh page load.
function nextFeedbackOpen(...waits: (Promise<void> | Error)[]) {
  const open = idb.openDB;
  vi.spyOn(idb, "openDB").mockImplementation(async (name, version, options) => {
    if (name === "okou-response-feedback") {
      const wait = waits.shift();
      if (wait instanceof Error) {
        throw wait;
      }
      await wait;
    }
    return open(name, version, options);
  });
}

function failNextSave() {
  nextFeedbackOpen(new DOMException("Storage is full", "QuotaExceededError"));
}

async function submitDislike(actions: HTMLElement) {
  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Submit feedback", dialog));
  await expectDialogClosed();
  await findRating(actions, "down");
}

function closePage() {
  cleanup();
  if (vi.isMockFunction(history.replaceState)) {
    vi.mocked(history.replaceState).mockRestore();
  }
}

function persistedResponseEvents(): MockChatEventInput[] {
  return [
    promptEvent({
      id: PROMPT_ID,
      runId: RUN_ID,
      seqId: 1,
      text: "Prepare the release checklist.",
    }),
    assistantEvent({
      id: RESPONSE_ID,
      runId: RUN_ID,
      seqId: 2,
      text: RESPONSE,
    }),
  ];
}

function installConversation(): void {
  installRunChat({
    chatEvents: [
      ...persistedResponseEvents(),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
    ],
  });
}

async function openConversation(pageContext = context): Promise<void> {
  await setupPage({ context: pageContext, path: RUN_PATH });
}

async function responseActions(text = RESPONSE): Promise<HTMLElement> {
  const message = await screen.findByText(text);
  const response = message.closest<HTMLElement>('[data-role="assistant"]');
  if (!response) {
    throw new Error("Expected the assistant response containing its actions");
  }
  return within(response).findByTestId("chat-event-actions");
}

type Rating = "up" | "down";

interface RatingButtons {
  readonly good: HTMLElement;
  readonly bad: HTMLElement;
}

function findRating(
  actions: HTMLElement,
  rating?: Rating,
): Promise<RatingButtons> {
  return waitFor(() => {
    const good = queryButton(rating === "up" ? LIKED : LIKE, actions);
    const bad = queryButton(BAD_RESPONSE, actions);
    for (const button of [good, bad]) {
      expect(button).toBeEnabled();
      expect(button).not.toHaveAttribute("aria-disabled", "true");
    }
    expect(good).toHaveAttribute("aria-pressed", String(rating === "up"));
    expect(bad).toHaveAttribute("aria-pressed", String(rating === "down"));
    return { good: good!, bad: bad! };
  });
}

async function rate(
  actions: HTMLElement,
  name: typeof LIKE | typeof LIKED | typeof BAD_RESPONSE,
): Promise<void> {
  await userEvent.click(await findEnabledButton(name, actions));
}

async function openNegativeFeedback(
  actions: HTMLElement,
): Promise<HTMLElement> {
  await rate(actions, BAD_RESPONSE);
  return screen.findByRole("dialog", { name: DIALOG_TITLE });
}

async function expectDialogClosed(): Promise<void> {
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();
  });
}

test("A new conversation sends successfully while its creation is pending", async () => {
  const creating = context.mocks.deferred<string>();
  const confirmCreation = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<void>();
  installRunChat({
    onSendRequest: () => {
      sent.resolve();
    },
  });
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    if (!body.clientThreadId) {
      throw new Error("Expected the new conversation's client identity");
    }
    creating.resolve(body.clientThreadId);
    await confirmCreation.promise;
    return respond(201, {
      id: body.clientThreadId,
      title: null,
      createdAt: "2026-08-01T10:00:00.000Z",
      selectedModel: "claude-sonnet-5",
      serviceTier: null,
    });
  });
  await setupPage({
    context,
    path: "/",
  });
  const prompt = "Prepare the next release checklist.";
  await fill(await screen.findByRole("textbox", { name: "Message" }), prompt);
  click(await findEnabledButton("Send"));
  const threadId = await creating.promise;
  try {
    await screen.findByText(prompt, { selector: '[data-role="user"] *' });
    expect(location.pathname).toBe(`/chats/${threadId}`);
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      /^$/,
    );
  } finally {
    confirmCreation.resolve();
  }
  await sent.promise;
  await screen.findByText("Thinking...");
});

test("The first output of an initially active run can be liked without waiting for historical feedback", async () => {
  const events: MockChatEventInput[] = [
    promptEvent({
      id: PROMPT_ID,
      runId: RUN_ID,
      seqId: 1,
      text: "Prepare the release checklist.",
    }),
  ];
  const activeRunIds = [RUN_ID];
  installRunChat({ chatEvents: events, activeRunIds });
  const disabledTransitions: MutationRecord[] = [];
  const observeDisabled = (records: MutationRecord[]) => {
    disabledTransitions.push(
      ...records.filter(({ target, oldValue }) => {
        return (
          target instanceof HTMLButtonElement &&
          target.id === `chat-response-feedback-${RUN_ID}` &&
          oldValue !== null
        );
      }),
    );
  };
  const observer = new MutationObserver(observeDisabled);
  observer.observe(document.body, {
    attributes: true,
    attributeFilter: ["disabled"],
    attributeOldValue: true,
    subtree: true,
  });

  try {
    await openConversation();
    await screen.findByText("Thinking...");
    await findEnabledButton("Stop");

    events.push(
      assistantEvent({
        id: RESPONSE_ID,
        runId: RUN_ID,
        seqId: 2,
        text: RESPONSE,
      }),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
    );
    activeRunIds.splice(0);
    publishRunUpdate();

    const actions = await responseActions();
    await findRating(actions);
    observeDisabled(observer.takeRecords());
    // Stop before rating: a write may legitimately disable actions.
    observer.disconnect();
    expect(disabledTransitions).toStrictEqual([]);
    await rate(actions, LIKE);
    await findRating(actions, "up");
  } finally {
    observer.disconnect();
  }
});

test("A new reply can be liked while an older reply loads its rating, and a late read preserves both ratings", async () => {
  const listed = context.mocks.deferred<void>();
  const newRunId = "b0000000-0000-4000-a000-000000000841";
  const newResponse = "The updated checklist includes the rollout owners.";
  const events: MockChatEventInput[] = [
    ...persistedResponseEvents(),
    completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
  ];
  installRunChat({ chatEvents: events });
  const original = createTestRuntime(context);
  await openConversation(original);
  await submitDislike(await responseActions());
  closePage();
  original.dispose();
  nextFeedbackOpen(listed.promise);

  try {
    await openConversation();
    const historicalActions = await responseActions();
    expect(queryButton(LIKE, historicalActions)).toBeDisabled();
    expect(queryButton(BAD_RESPONSE, historicalActions)).toBeDisabled();

    events.push(
      promptEvent({
        id: crypto.randomUUID(),
        runId: newRunId,
        seqId: 4,
        text: "Include the rollout owners.",
      }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId: newRunId,
        seqId: 5,
        text: newResponse,
      }),
      completedEvent({
        id: crypto.randomUUID(),
        runId: newRunId,
        seqId: 6,
      }),
    );
    publishRunUpdate();

    const actions = await responseActions(newResponse);
    await findRating(actions);
    await rate(actions, LIKE);
    await findRating(actions, "up");
    expect(queryButton(LIKE, historicalActions)).toBeDisabled();
    expect(queryButton(BAD_RESPONSE, historicalActions)).toBeDisabled();

    listed.resolve();
    await findRating(historicalActions, "down");
    await findRating(actions, "up");
  } finally {
    if (!listed.settled()) {
      listed.resolve();
    }
  }
});

test("A home composer's first canonical batch keeps its claimed reply unrated and immediately available to like", async () => {
  const initialHistoryRequested = context.mocks.deferred<void>();
  const initialHistory = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<string>();
  const events: MockChatEventInput[] = [];
  const threadEvents: ChatThreadEvent[] = [];
  let createdThreadId: string | undefined;
  const prompt = "Prepare the next release checklist.";
  installRunChat({ chatEvents: events });
  context.mocks.api(chatThreadsContract.create, ({ body, respond }) => {
    if (!body.clientThreadId || !body.eventId) {
      throw new Error("Expected the new thread's canonical creation IDs");
    }
    createdThreadId = body.clientThreadId;
    threadEvents.push(
      chatListEvent(842, 1, "created", body.clientThreadId, {
        id: body.eventId,
        selectedModel: body.model ?? null,
        serviceTier: body.serviceTier ?? null,
      }),
    );
    return respond(201, {
      id: body.clientThreadId,
      title: body.title ?? null,
      createdAt: "2026-08-01T10:00:00.000Z",
      selectedModel: body.model ?? "claude-sonnet-5",
      serviceTier: body.serviceTier ?? null,
    });
  });
  // Start without the lifecycle helper's unrelated RUN_THREAD_ID snapshot.
  // Creation is confirmed by its actual event ID, not by the send's HTTP 201.
  context.mocks.api(chatThreadsContract.snapshot, ({ respond }) => {
    return respond(200, {
      chatThreads: [],
      latestEventId: null,
      latestSeqId: null,
    });
  });
  context.mocks.api(chatThreadsContract.events, ({ query, respond }) => {
    return respond(200, {
      events: threadEvents.filter((event) => {
        return event.seqId > (query.sinceSeqId ?? 0);
      }),
      hasMore: false,
    });
  });
  // This brand-new thread has no sealed archive or advanced snapshot watermark.
  context.mocks.api(chatThreadEventsContract.snapshot, ({ respond }) => {
    return respond(404, {
      error: {
        code: "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
        message: "Chat event snapshot not found",
      },
    });
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    if (!body.threadId || !body.clientEventId || body.prompt === undefined) {
      throw new Error("Expected the first send's thread and client event IDs");
    }
    events.push(
      promptEvent({ id: body.clientEventId, seqId: 1, text: body.prompt }),
      {
        ...promptEvent({
          id: PROMPT_ID,
          runId: RUN_ID,
          seqId: 2,
          text: body.prompt,
        }),
        revokesEventId: body.clientEventId,
      },
      assistantEvent({
        id: RESPONSE_ID,
        runId: RUN_ID,
        seqId: 3,
        text: RESPONSE,
      }),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 4 }),
    );
    sent.resolve(body.threadId);
    return respond(201, {
      threadId: body.threadId,
      createdAt: "2026-08-01T10:00:01.000Z",
    });
  });
  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ params, query, respond }) => {
      if (params.threadId !== createdThreadId) {
        return respond(200, chatEventRowsResponse([], query));
      }
      if (!initialHistoryRequested.settled()) {
        initialHistoryRequested.resolve();
      }
      await initialHistory.promise;
      const remaining = mockChatEventRows(
        normalizeMockChatEvents(events, params.threadId),
      ).filter((row) => {
        return row.seqId > query.sinceSeqId;
      });
      const rows = remaining.slice(0, query.limit);
      return respond(
        200,
        chatEventRowsResponse(rows, query, {
          hasMore: rows.length < remaining.length,
        }),
      );
    },
  );
  context.mocks.api(
    chatThreadEventsContract.catchUp,
    async ({ body, respond }) => {
      if (
        body.some(([threadId]) => {
          return threadId === createdThreadId;
        })
      ) {
        await initialHistory.promise;
      }
      return respond(200, {
        events: Object.fromEntries(
          body.map(([threadId, sinceSeqId]) => {
            const rows =
              threadId === createdThreadId
                ? mockChatEventRows(normalizeMockChatEvents(events, threadId))
                : [];
            return [
              threadId,
              rows.filter((row) => {
                return row.seqId > sinceSeqId;
              }),
            ];
          }),
        ),
        notFoundThreads: [],
      });
    },
  );
  try {
    await setupPage({
      context,
      path: "/",
    });
    await fill(await screen.findByRole("textbox", { name: "Message" }), prompt);
    click(await findEnabledButton("Send"));
    const threadId = await sent.promise;
    await screen.findByText(prompt, { selector: '[data-role="user"] *' });
    expect(location.pathname).toBe(`/chats/${threadId}`);

    // Notify after the new thread panel has mounted, not inside the send
    // handler where its event consumer may not yet be registered.
    context.mocks.ably.trigger("threadListChanged");
    publishRunUpdate(threadId);
    await initialHistoryRequested.promise;
    initialHistory.resolve();
    const actions = await responseActions();
    expect(screen.getAllByText(prompt)).toHaveLength(1);
    await findRating(actions);
    await rate(actions, LIKE);
    await findRating(actions, "up");
    expect(feedbackEvents()).toStrictEqual([
      expect.objectContaining({
        thread_id: threadId,
        run_id: RUN_ID,
        rating: "up",
      }),
    ]);
  } finally {
    if (!initialHistory.settled()) {
      initialHistory.resolve();
    }
  }
});

test("Action hints follow the hovered reply and reflect which message was copied", async () => {
  const user = userEvent.setup({ delay: null });
  context.mocks.browser.clipboardWrite();
  context.mocks.browser.clipboardWriteText();
  const nextRun = "b0000000-0000-4000-a000-000000000831";
  const nextReply = "The checklist has been updated.";
  installRunChat({
    chatEvents: [
      ...persistedResponseEvents(),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
      promptEvent({
        id: "b0000000-0000-4000-a000-000000000832",
        runId: nextRun,
        seqId: 4,
        text: "Update the checklist.",
      }),
      assistantEvent({
        id: "b0000000-0000-4000-a000-000000000833",
        runId: nextRun,
        seqId: 5,
        text: nextReply,
      }),
      completedEvent({
        id: "b0000000-0000-4000-a000-000000000834",
        runId: nextRun,
        seqId: 6,
      }),
    ],
  });
  await openConversation();
  const first = await responseActions();
  const second = await responseActions(nextReply);
  const copy = await findEnabledButton("Copy message", first);
  await user.hover(copy);
  await expect(screen.findByText("Copy message")).resolves.toBeVisible();
  await user.click(copy);
  const share = await findEnabledButton("Share message", second);
  await user.hover(share);
  await expect(screen.findByText("Share message")).resolves.toBeVisible();
  expect(screen.queryByText("Copy message")).not.toBeInTheDocument();
  await user.hover(copy);
  await expect(screen.findByText("Copied!")).resolves.toBeVisible();
  await user.hover(await findEnabledButton("Copy message", second));
  await expect(screen.findByText("Copy message")).resolves.toBeVisible();
  expect(screen.queryByText("Copied!")).not.toBeInTheDocument();

  // Navigate without moving the pointer off the active message action.
  window.history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await waitFor(() => {
    expect(second).not.toBeInTheDocument();
    expect(screen.queryByText("Copy message")).not.toBeInTheDocument();
  });
});

test("Response ratings are available alongside copy, share and PDF actions", async () => {
  const clipboard = context.mocks.browser.clipboardWrite();
  const plainClipboard = context.mocks.browser.clipboardWriteText();
  installConversation();
  await openConversation();
  const actions = await responseActions();

  click(await findEnabledButton("Copy message", actions));
  await waitFor(async () => {
    const richItem = clipboard.writes.at(-1)?.[0];
    const text = richItem
      ? await readClipboardItemText(richItem, "text/plain")
      : plainClipboard.writes.at(-1);
    expect(text).toBe(RESPONSE);
  });
  expect(queryButton("Share message", actions)).toBeEnabled();
  expect(queryButton("Generate PDF", actions)).toBeEnabled();
  await findRating(actions);
});

test("An icon-only like fills the thumb and shows a heart immediately without a spinner or avatar", async () => {
  const saving = context.mocks.deferred<void>();
  installConversation();
  await openConversation();
  const actions = await responseActions();
  const { good } = await findRating(actions);
  nextFeedbackOpen(saving.promise);
  expect(good).toHaveTextContent(/^$/);

  try {
    click(good);
    const selected = queryButton(LIKED, actions);
    expect(selected).toHaveTextContent(/^$/);
    expect(selected).toHaveAttribute("aria-pressed", "true");
    expect(selected).not.toHaveAttribute("aria-busy");
    expect(selected?.querySelector("svg")).toHaveAttribute(
      "fill",
      "currentColor",
    );
    expect(
      selected?.querySelector('[data-slot="response-like-heart"]'),
    ).toBeInTheDocument();
    expect(actions.querySelector("[data-okou-avatar]")).not.toBeInTheDocument();
  } finally {
    saving.resolve();
  }
  const { good: liked } = await findRating(actions, "up");
  expect(liked).toHaveTextContent(/^$/);
  click(liked);
  const { good: unrated } = await findRating(actions);
  expect(unrated).toHaveTextContent(/^$/);
  expect(unrated.querySelector("svg")).toHaveAttribute("fill", "none");
  expect(
    unrated.querySelector('[data-slot="response-like-heart"]'),
  ).not.toBeInTheDocument();
});

test("Undoing a like before it saves immediately restores Like and keeps the last choice", async () => {
  const saving = context.mocks.deferred<void>();
  installConversation();
  await openConversation();
  const actions = await responseActions();
  const { good } = await findRating(actions);
  nextFeedbackOpen(saving.promise, saving.promise);
  try {
    click(good);
    await rate(actions, LIKED);
    const unliked = queryButton(LIKE, actions);
    expect(unliked).toHaveAttribute("aria-pressed", "false");
    expect(unliked).not.toHaveAttribute("aria-busy");
    expect(
      actions.querySelector('[data-slot="response-like-heart"]'),
    ).not.toBeInTheDocument();

    saving.resolve();
    await findRating(actions);
    expect(feedbackEvents()).toStrictEqual([
      expect.objectContaining({ operation: "set", rating: "up" }),
      expect.objectContaining({ operation: "remove", rating: null }),
    ]);
  } finally {
    if (!saving.settled()) {
      saving.resolve();
    }
  }
});

test("Rapidly liking, undoing and liking again reports each change and restores the final rating", async () => {
  installConversation();
  const original = createTestRuntime(context);
  await openConversation(original);
  const actions = await responseActions();
  const { good } = await findRating(actions);
  click(good);
  click(good);
  click(good);
  await findRating(actions, "up");
  closePage();
  original.dispose();
  await openConversation();
  await findRating(await responseActions(), "up");
  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({ operation: "set", rating: "up" }),
    expect.objectContaining({ operation: "remove", rating: null }),
    expect.objectContaining({ operation: "set", rating: "up" }),
  ]);
});

test("An unsuccessful like restores the previous dislike and can be retried", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();
  await submitDislike(actions);
  failNextSave();
  const { good } = await findRating(actions, "down");
  click(good);
  expect(queryButton(LIKED, actions)).toHaveAttribute("aria-pressed", "true");
  expect(queryButton(BAD_RESPONSE, actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  const { good: restored } = await findRating(actions, "down");
  expect(
    restored.querySelector('[data-slot="response-like-heart"]'),
  ).not.toBeInTheDocument();
  click(restored);
  await findRating(actions, "up");
});

test.each([
  { input: "mouse", press: "[MouseLeft>]", release: "[/MouseLeft]" },
  { input: "touch", press: "[TouchA>]", release: "[/TouchA]" },
])(
  "Disliking with $input opens the feedback form directly and cancelling leaves both choices neutral",
  async ({ press, release }) => {
    installConversation();
    await openConversation();
    const actions = await responseActions();
    const { bad } = await findRating(actions);
    const user = userEvent.setup({ delay: null });

    await user.pointer([{ keys: press, target: bad }, { keys: release }]);
    const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
    await waitFor(() => {
      expect(dialog.contains(document.activeElement)).toBeTruthy();
    });
    click(await findEnabledButton("Cancel", dialog));
    await expectDialogClosed();
    await waitFor(() => {
      expect(bad).toHaveFocus();
    });
    await findRating(actions);
  },
);

test.each([
  { key: "{Enter}", name: "Enter" },
  { key: " ", name: "Space" },
])(
  "Both ratings sit in one labelled group and support $name activation, Escape dismissal and focus return",
  async ({ key }) => {
    installConversation();
    await openConversation();
    const actions = await responseActions();
    const { good, bad } = await findRating(actions);
    const group = within(actions).getByRole("group", { name: FEEDBACK_LABEL });
    expect(group).toContainElement(good);
    expect(group).toContainElement(bad);
    const user = userEvent.setup({ delay: null });

    bad.focus();
    await user.keyboard(key);
    const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
    await waitFor(() => {
      expect(dialog.contains(document.activeElement)).toBeTruthy();
    });
    await user.keyboard("{Escape}");
    await expectDialogClosed();
    await waitFor(() => {
      expect(bad).toHaveFocus();
    });
    await findRating(actions);

    good.focus();
    await user.keyboard(key);
    await findRating(actions, "up");
    expect(good).toHaveFocus();
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();

    await user.keyboard(key);
    await findRating(actions);
    expect(good).toHaveFocus();
  },
);

test("Opening Side Chat preserves the original response and its saved rating", async () => {
  installConversation();
  const side = continuityThread(996, 2, "Reference conversation");
  const workspace = installContinuityWorkspace(context, {
    caseId: 996,
    threads: [
      { ...continuityThread(996, 1, "Run conversation"), id: RUN_THREAD_ID },
      side,
    ],
    chatEventRows: mockChatEventRows(
      normalizeMockChatEvents(
        [
          ...persistedResponseEvents(),
          completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
        ],
        RUN_THREAD_ID,
      ),
    ),
  });
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: RUN_PATH,
  });
  const actions = await responseActions();
  const user = userEvent.setup({ delay: null });
  const { good } = await findRating(actions);
  click(good);
  expect(
    actions.querySelector('[data-slot="response-like-heart"]'),
  ).toBeInTheDocument();
  await findRating(actions, "up");
  const sideLink = continuitySidebarLink(side.id);

  await user.keyboard("{Alt>}");
  await user.click(sideLink);
  await user.keyboard("{/Alt}");
  await screen.findByText("Reference conversation", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname).toBe(RUN_PATH);
  expect(new URLSearchParams(location.search).get("pnl_threadId")).toBe(
    side.id,
  );
  const retainedActions = await responseActions();
  const { good: selected } = await findRating(retainedActions, "up");
  expect(retainedActions).toBe(actions);
  expect(selected.querySelector("svg")).toHaveAttribute("fill", "currentColor");
});

test("Dismissing failed feedback leaves Side Chat with a fresh draft for its own reply", async () => {
  const main = continuityThread(997, 1, "Release checklist");
  const side = continuityThread(997, 2, "Release budget");
  const sideRun = crypto.randomUUID();
  const sideReply = "The release budget is ready.";
  function turn(threadId: string, runId: string, answer: string) {
    return [
      continuityEventRow(997, 1, threadId, "input.prompt", {
        runId,
        payload: {
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "Is it ready?" }],
          },
        },
      }),
      continuityEventRow(997, 2, threadId, "output.message", {
        runId,
        payload: { content: answer },
      }),
      continuityEventRow(997, 3, threadId, "run.completed", { runId }),
    ];
  }
  const workspace = installContinuityWorkspace(context, {
    caseId: 997,
    threads: [main, side],
    chatEventRows: [
      ...turn(main.id, RUN_ID, RESPONSE),
      ...turn(side.id, sideRun, sideReply),
    ],
  });
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}?pnl_type=chat&pnl_threadId=${side.id}`,
  });
  const mainActions = await responseActions();
  const sideActions = await responseActions(sideReply);
  const first = await openNegativeFeedback(mainActions);
  click(await findEnabledButton("Incomplete content", first));
  await fill(
    within(first).getByRole("textbox", { name: COMMENT_LABEL }),
    "The checklist needs owners.",
  );
  failNextSave();
  click(await findEnabledButton("Submit feedback", first));
  await within(first).findByRole("alert");
  click(await findEnabledButton("Cancel", first));
  await expectDialogClosed();

  const second = await openNegativeFeedback(sideActions);
  expect(within(second).queryByRole("alert")).not.toBeInTheDocument();
  const comment = within(second).getByRole("textbox", { name: COMMENT_LABEL });
  expect(comment).toHaveValue("");
  expect(queryButton("Incomplete content", second)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  await fill(comment, "Show the budget in dollars.");
  click(await findEnabledButton("Submit feedback", second));
  await expectDialogClosed();
  await findRating(sideActions, "down");
  await findRating(mainActions);
  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({
      thread_id: side.id,
      run_id: sideRun,
      rating: "down",
      reasons: [],
      comment: "Show the budget in dollars.",
    }),
  ]);
});

test("Negative feedback reports the chosen reasons and comment, closes the dialog and can be removed", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();

  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Inaccurate result", dialog));
  click(await findEnabledButton("Incomplete content", dialog));
  click(await findEnabledButton("Other", dialog));
  expect(queryButton("Other", dialog)).toHaveAttribute("aria-pressed", "true");
  click(await findEnabledButton("Other", dialog));
  const comment = "Include the rollout owner and correct the launch date.";
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );

  click(await findEnabledButton("Submit feedback", dialog));
  await findRating(actions, "down");
  await expectDialogClosed();
  const target = {
    org_id: "org_default",
    thread_id: RUN_THREAD_ID,
    run_id: RUN_ID,
    source: "web",
    surface: "chat_thread",
    environment: "production",
    $geoip_disable: true,
  };
  await rate(actions, BAD_RESPONSE);
  await findRating(actions);
  expect(feedbackEvents()).toStrictEqual([
    {
      ...target,
      operation: "set",
      rating: "down",
      reasons: ["inaccurate", "incomplete"],
      comment,
    },
    { ...target, operation: "remove", rating: null, reasons: [], comment: "" },
  ]);
});

test("Keyboard removal of a saved dislike keeps its rating and focus until removal completes", async () => {
  const removed = context.mocks.deferred<void>();
  installConversation();
  await openConversation();
  const actions = await responseActions();
  await submitDislike(actions);
  nextFeedbackOpen(removed.promise);
  const { bad: trigger } = await findRating(actions, "down");
  const user = userEvent.setup({ delay: null });

  try {
    trigger.focus();
    await user.keyboard("{Enter}");
    await waitFor(() => {
      expect(trigger).toHaveAttribute("aria-disabled", "true");
      expect(trigger).toHaveFocus();
    });
    expect(trigger).toHaveAttribute("aria-pressed", "true");
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();
    await user.keyboard("{Enter}");
    expect(trigger).toHaveFocus();
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();

    removed.resolve();
    const { bad: neutral } = await findRating(actions);
    await waitFor(() => {
      expect(neutral).toHaveFocus();
    });
  } finally {
    if (!removed.settled()) {
      removed.resolve();
    }
  }
});

test("Cancel and Escape discard an unsubmitted negative draft without selecting a rating", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();

  let dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Poor formatting", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    "Keep the checklist as a table.",
  );
  click(await findEnabledButton("Cancel", dialog));
  await expectDialogClosed();
  await findRating(actions);

  dialog = await openNegativeFeedback(actions);
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue("");
  expect(queryButton("Poor formatting", dialog)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  click(await findEnabledButton("Too slow or stuck", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    "The result arrived after the meeting.",
  );
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await expectDialogClosed();
  await findRating(actions);
  expect(feedbackEvents()).toStrictEqual([]);
});

test("Submission stays pending until saved and returns focus to the feedback button", async () => {
  const saved = context.mocks.deferred<void>();
  installConversation();
  await openConversation();
  const actions = await responseActions();
  const user = userEvent.setup({ delay: null });
  const dialog = await openNegativeFeedback(actions);
  const comment = within(dialog).getByRole("textbox", { name: COMMENT_LABEL });
  await fill(comment, "Keep the response concise.");
  const submit = await findEnabledButton("Submit feedback", dialog);

  nextFeedbackOpen(saved.promise);
  click(submit);
  await waitFor(() => {
    expect(submit).toHaveAttribute("aria-busy", "true");
  });
  expect(submit).toHaveAttribute("aria-disabled", "true");
  expect(comment).toBeDisabled();
  expect(queryButton("Cancel", dialog)).toBeDisabled();
  await user.keyboard("{Escape}");
  expect(
    screen.getByRole("dialog", { name: DIALOG_TITLE }),
  ).toBeInTheDocument();
  expect(comment).toHaveValue("Keep the response concise.");

  saved.resolve();
  const { bad: selected } = await findRating(actions, "down");
  await expectDialogClosed();
  await waitFor(() => {
    expect(selected).toHaveFocus();
  });
});

test("Unpersisted streaming output keeps a focused negative draft and its pending submission open", async () => {
  const saved = context.mocks.deferred<void>();
  installRunChat({
    chatEvents: persistedResponseEvents(),
    activeRunIds: [RUN_ID],
  });
  const member = { id: "feedback-reader", fullName: "Feedback Reader" };
  const org = { id: "org_feedback", name: "Feedback" };
  const channel = sessionOutputChannelName(member.id, org.id, RUN_ID);
  await setupPage({
    context,
    path: RUN_PATH,
    auth: {
      user: member,
      organization: { activeOrg: org, memberships: [{ id: org.id }] },
    },
  });
  const actions = await responseActions();
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, RUN_ID),
    ).toBeTruthy();
  });
  const eventId = crypto.randomUUID();
  let chunkIndex = 0;
  const chunk = (delta: string) => {
    context.mocks.ably.triggerOnChannel(channel, RUN_ID, {
      threadId: RUN_THREAD_ID,
      runId: RUN_ID,
      eventId,
      runEventId: "feedback-stream",
      createdAt: "2026-08-01T10:00:03.000Z",
      chunkIndex: chunkIndex++,
      delta,
    });
  };
  const user = userEvent.setup({ delay: null });
  const initialDialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Incomplete content", initialDialog));
  const comment = "Keep the rollout owners in the checklist.";
  await fill(
    within(initialDialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );

  try {
    chunk("Verifying the rollout owners.");
    await screen.findByText("Verifying the rollout owners.");
    const dialog = screen.getByRole("dialog", { name: DIALOG_TITLE });
    const commentInput = within(dialog).getByRole("textbox", {
      name: COMMENT_LABEL,
    });
    expect(commentInput).toHaveValue(comment);
    expect(commentInput).toHaveFocus();
    expect(queryButton("Incomplete content", dialog)).toHaveAttribute(
      "aria-pressed",
      "true",
    );
    const submit = await findEnabledButton("Submit feedback", dialog);
    nextFeedbackOpen(saved.promise);
    click(submit);
    await waitFor(() => {
      expect(submit).toHaveAttribute("aria-busy", "true");
    });

    chunk("\n\nThe rollback owner is confirmed.");
    await screen.findByText("The rollback owner is confirmed.");
    await user.keyboard("{Escape}");
    const pendingDialog = screen.getByRole("dialog", { name: DIALOG_TITLE });
    const pendingComment = within(pendingDialog).getByRole("textbox", {
      name: COMMENT_LABEL,
    });
    expect(pendingComment).toBeDisabled();
    expect(pendingComment).toHaveValue(comment);
    expect(queryButton("Submit feedback", pendingDialog)).toHaveAttribute(
      "aria-busy",
      "true",
    );

    saved.resolve();
    await expectDialogClosed();
    const latestActions = await responseActions(
      "The rollback owner is confirmed.",
    );
    const { bad: selected } = await findRating(latestActions, "down");
    await waitFor(() => {
      expect(selected).toHaveFocus();
    });
    expect(feedbackEvents()).toStrictEqual([
      expect.objectContaining({
        org_id: org.id,
        thread_id: RUN_THREAD_ID,
        run_id: RUN_ID,
        rating: "down",
        reasons: ["incomplete"],
        comment,
      }),
    ]);
  } finally {
    if (!saved.settled()) {
      saved.resolve();
    }
  }
});

test("A negative rating can be submitted without a reason or comment", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();

  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Submit feedback", dialog));
  await findRating(actions, "down");
  await expectDialogClosed();
  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({
      thread_id: RUN_THREAD_ID,
      run_id: RUN_ID,
      rating: "down",
      reasons: [],
      comment: "",
    }),
  ]);
});

test("A failed submission preserves the negative draft and the user can retry it", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();

  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Too slow or stuck", dialog));
  const comment = "The checklist took too long to arrive.";
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );
  failNextSave();
  click(await findEnabledButton("Submit feedback", dialog));

  const error = await within(dialog).findByRole("alert");
  expect(error).toHaveTextContent("Could not submit your feedback. Try again.");
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue(comment);
  expect(queryButton("Too slow or stuck", dialog)).toHaveAttribute(
    "aria-pressed",
    "true",
  );

  click(await findEnabledButton("Submit feedback", dialog));
  await findRating(actions, "down");
  await expectDialogClosed();
  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({ rating: "down", reasons: ["slow"], comment }),
  ]);
});

test("Cancelling a switch to dislike keeps the saved like until a negative submission succeeds", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();
  await rate(actions, LIKE);
  await findRating(actions, "up");

  let dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Didn't follow instructions", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    "Use the original outline.",
  );
  click(await findEnabledButton("Cancel", dialog));
  await expectDialogClosed();
  await findRating(actions, "up");

  dialog = await openNegativeFeedback(actions);
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue("");
  click(await findEnabledButton("Didn't follow instructions", dialog));
  click(await findEnabledButton("Submit feedback", dialog));
  await findRating(actions, "down");
  await expectDialogClosed();
});

test.each([
  { userId: "other-user", orgId: "org_default" },
  { userId: "test-user-123", orgId: "other-org" },
])(
  "A fresh visit as $userId in $orgId has its own ratings on a shared browser",
  async ({ userId, orgId }) => {
    installConversation();
    const original = createTestRuntime(context);
    await openConversation(original);
    const actions = await responseActions();
    await rate(actions, LIKE);
    await findRating(actions, "up");
    closePage();
    original.dispose();
    await setupPage({
      context,
      path: RUN_PATH,
      auth: {
        user: { id: userId, fullName: "Test User" },
        organization: {
          activeOrg: { id: orgId, name: "Workspace" },
          memberships: [{ id: orgId }],
        },
      },
    });
    const { good } = await findRating(await responseActions());
    expect(good).toHaveAttribute("aria-pressed", "false");
  },
);

test("Saved ratings restore per run and replacing or removing one rating leaves other runs unchanged", async () => {
  const previousRunId = "b0000000-0000-4000-a000-000000000821";
  const previousPromptId = "b0000000-0000-4000-a000-000000000822";
  const previousResponseId = "b0000000-0000-4000-a000-000000000823";
  const previousCompletedId = "b0000000-0000-4000-a000-000000000824";
  const intermediateResponseId = "b0000000-0000-4000-a000-000000000825";
  const previousResponse = "The earlier release risks are documented.";
  installRunChat({
    chatEvents: [
      promptEvent({
        id: previousPromptId,
        runId: previousRunId,
        seqId: 1,
        text: "Summarize the release risks.",
      }),
      assistantEvent({
        id: previousResponseId,
        runId: previousRunId,
        seqId: 2,
        text: previousResponse,
      }),
      completedEvent({
        id: previousCompletedId,
        runId: previousRunId,
        seqId: 3,
      }),
      promptEvent({
        id: PROMPT_ID,
        runId: RUN_ID,
        seqId: 4,
        text: "Prepare the release checklist.",
      }),
      assistantEvent({
        id: intermediateResponseId,
        runId: RUN_ID,
        seqId: 5,
        text: "Checking the owners before preparing the checklist.",
      }),
      assistantEvent({
        id: RESPONSE_ID,
        runId: RUN_ID,
        seqId: 6,
        text: RESPONSE,
      }),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 7 }),
    ],
  });
  const original = createTestRuntime(context);
  await openConversation(original);
  const earlierActions = await responseActions(previousResponse);
  const actions = await responseActions();
  await rate(earlierActions, LIKE);
  await findRating(earlierActions, "up");
  await submitDislike(actions);

  await rate(actions, LIKE);
  await findRating(actions, "up");
  await findRating(earlierActions, "up");
  closePage();
  original.dispose();
  const restored = createTestRuntime(context);
  await openConversation(restored);
  const restoredEarlierActions = await responseActions(previousResponse);
  const restoredActions = await responseActions();
  await findRating(restoredActions, "up");
  await findRating(restoredEarlierActions, "up");

  await rate(restoredActions, LIKED);
  await findRating(restoredActions);
  await findRating(restoredEarlierActions, "up");
  closePage();
  restored.dispose();
  await openConversation();
  await findRating(await responseActions());
  await findRating(await responseActions(previousResponse), "up");
  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({
      run_id: previousRunId,
      operation: "set",
      rating: "up",
    }),
    expect.objectContaining({
      run_id: RUN_ID,
      operation: "set",
      rating: "down",
    }),
    expect.objectContaining({
      run_id: RUN_ID,
      operation: "set",
      rating: "up",
      reasons: [],
      comment: "",
    }),
    expect.objectContaining({
      run_id: RUN_ID,
      operation: "remove",
      rating: null,
    }),
  ]);
});

test("A same-run consumed input ending in failure keeps the prior response's rating and open draft", async () => {
  const events = persistedResponseEvents();
  const activeRunIds = [RUN_ID];
  installRunChat({ chatEvents: events, activeRunIds });
  await openConversation();
  const actions = await responseActions();
  await rate(actions, LIKE);
  await findRating(actions, "up");
  const initialDialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Incomplete content", initialDialog));
  const comment = "Keep the earlier response available for review.";
  await fill(
    within(initialDialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );

  events.push(
    promptEvent({
      id: crypto.randomUUID(),
      runId: RUN_ID,
      seqId: 3,
      text: "Include the rollout owners.",
    }),
    {
      id: crypto.randomUUID(),
      runId: RUN_ID,
      seqId: 4,
      role: "assistant",
      content: null,
      runLifecycleEvent: "failed",
      error: "Execution deadline exceeded",
      failureReason: "execution_timeout",
      createdAt: "2026-08-01T10:00:04.000Z",
    },
  );
  activeRunIds.splice(0);
  publishRunUpdate();

  const failure = await screen.findByText("Time limit reached");
  expect(failure.closest("[data-chat-run-status-tail]")).toBeInTheDocument();
  const dialog = screen.getByRole("dialog", { name: DIALOG_TITLE });
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue(comment);
  expect(queryButton("Incomplete content", dialog)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(await findEnabledButton("Cancel", dialog));
  await expectDialogClosed();
  const retainedActions = await responseActions();
  await findRating(retainedActions, "up");
  await rate(retainedActions, LIKED);
  await findRating(retainedActions);
});

test("A run keeps its rating and one open feedback draft when later output groups arrive", async () => {
  const intermediateResponseId = "b0000000-0000-4000-a000-000000000831";
  const steerId = "b0000000-0000-4000-a000-000000000832";
  const intermediateResponse =
    "Checking the owners before preparing the checklist.";
  const activeRunIds = [RUN_ID];
  const events = [
    promptEvent({
      id: PROMPT_ID,
      runId: RUN_ID,
      seqId: 1,
      text: "Prepare the release checklist.",
    }),
    assistantEvent({
      id: intermediateResponseId,
      runId: RUN_ID,
      seqId: 2,
      text: intermediateResponse,
    }),
  ];
  installRunChat({ chatEvents: events, activeRunIds });
  await openConversation();
  const initialActions = await responseActions(intermediateResponse);

  await rate(initialActions, LIKE);
  await findRating(initialActions, "up");
  const initialDialog = await openNegativeFeedback(initialActions);
  click(await findEnabledButton("Incomplete content", initialDialog));
  const comment = "Include the owner for each rollout step.";
  await fill(
    within(initialDialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );

  events.push(
    promptEvent({
      id: steerId,
      runId: RUN_ID,
      seqId: 3,
      text: "Include the rollout owners.",
    }),
    assistantEvent({
      id: RESPONSE_ID,
      runId: RUN_ID,
      seqId: 4,
      text: RESPONSE,
    }),
    completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 5 }),
  );
  activeRunIds.splice(0);
  publishRunUpdate();

  const actions = await responseActions();
  // The open modal hides the page from role queries.
  expect(
    actions.querySelector(`button[aria-label="${LIKED}"]`),
  ).toHaveAttribute("aria-pressed", "true");
  const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
  expect(screen.getAllByRole("dialog", { hidden: true })).toHaveLength(1);
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue(comment);
  expect(queryButton("Incomplete content", dialog)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(await findEnabledButton("Submit feedback", dialog));
  const { bad: disliked } = await findRating(actions, "down");
  await expectDialogClosed();
  await waitFor(() => {
    expect(disliked).toHaveFocus();
  });

  const intermediateActions = await responseActions(intermediateResponse);
  expect(queryButton("Copy message", intermediateActions)).toBeEnabled();
  expect(queryButton("Share message", intermediateActions)).toBeEnabled();
  expect(queryButton("Generate PDF", intermediateActions)).toBeEnabled();
  expect(
    within(intermediateActions).queryByRole("group", {
      name: FEEDBACK_LABEL,
    }),
  ).not.toBeInTheDocument();

  expect(feedbackEvents()).toStrictEqual([
    expect.objectContaining({ run_id: RUN_ID, rating: "up" }),
    expect.objectContaining({
      thread_id: RUN_THREAD_ID,
      run_id: RUN_ID,
      rating: "down",
      reasons: ["incomplete"],
      comment,
    }),
  ]);
});
