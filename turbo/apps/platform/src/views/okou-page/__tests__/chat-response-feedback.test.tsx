import {
  chatResponseFeedbackContract,
  type ChatResponseFeedback,
  type ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import {
  chatEventsContract,
  chatThreadEventsContract,
  chatThreadsContract,
  type ChatThreadEvent,
} from "@okouai/api-contracts/contracts/chat-threads";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  chatEventRowsResponse,
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { readClipboardItemText } from "./chat-clipboard-test-helpers.ts";
import { chatListEvent } from "./chat-list-test-helpers.ts";
import {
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

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);
const RUN_ID = "b0000000-0000-4000-a000-000000000811";
const PROMPT_ID = "b0000000-0000-4000-a000-000000000812";
const RESPONSE_ID = "b0000000-0000-4000-a000-000000000813";
const COMPLETED_ID = "b0000000-0000-4000-a000-000000000814";
const RESPONSE = "The release checklist is ready for review.";
const FEEDBACK_LABEL = "Response feedback";
const GOOD_RESPONSE = "Good response";
const BAD_RESPONSE = "Bad response";
const DIALOG_TITLE = "What could be better?";
const COMMENT_LABEL = "Additional feedback (optional)";

interface FeedbackSubmission {
  readonly threadId: string;
  readonly runId: string;
  readonly body: ChatResponseFeedbackRequest;
}

interface FeedbackApiOptions {
  readonly saved?: readonly ChatResponseFeedback[];
  readonly eligibleRunIds?: readonly string[];
  readonly failFirstSubmission?: boolean;
  readonly waitForList?: Promise<void>;
  readonly waitForSubmission?: Promise<void>;
  readonly waitForRemoval?: Promise<void>;
  readonly captureSubmission?: (submission: FeedbackSubmission) => void;
}

function mockResponseFeedback(options: FeedbackApiOptions = {}): void {
  // The HTTP fixture owns persistence, just as the API does in production.
  const saved = new Map(
    (options.saved ?? []).map((feedback) => {
      return [feedback.runId, feedback] as const;
    }),
  );
  const eligibleRunIds = new Set(options.eligibleRunIds ?? [RUN_ID]);
  let failNextSubmission = options.failFirstSubmission ?? false;
  const notFound = {
    error: { code: "NOT_FOUND", message: "Run not found" },
  };

  context.mocks.api(
    chatResponseFeedbackContract.list,
    async ({ params, respond }) => {
      if (params.threadId !== RUN_THREAD_ID) {
        return respond(404, notFound);
      }
      // A delayed read must retain its snapshot when a newer vote is saved.
      const feedback = [...saved.values()];
      await options.waitForList;
      return respond(200, { feedback });
    },
  );
  context.mocks.api(
    chatResponseFeedbackContract.upsert,
    async ({ params, body, respond }) => {
      if (
        params.threadId !== RUN_THREAD_ID ||
        !eligibleRunIds.has(params.runId)
      ) {
        return respond(404, notFound);
      }
      if (failNextSubmission) {
        failNextSubmission = false;
        return respond(503, {
          error: {
            code: "SERVICE_UNAVAILABLE",
            message: "Feedback could not be saved. Please retry.",
          },
        });
      }
      await options.waitForSubmission;
      options.captureSubmission?.({
        threadId: params.threadId,
        runId: params.runId,
        body,
      });
      const feedback: ChatResponseFeedback = {
        runId: params.runId,
        ...body,
      };
      saved.set(params.runId, feedback);
      return respond(200, feedback);
    },
  );
  context.mocks.api(
    chatResponseFeedbackContract.remove,
    async ({ params, respond }) => {
      if (
        params.threadId !== RUN_THREAD_ID ||
        !eligibleRunIds.has(params.runId)
      ) {
        return respond(404, notFound);
      }
      await options.waitForRemoval;
      saved.delete(params.runId);
      return respond(204);
    },
  );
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

function installConversation(options: FeedbackApiOptions = {}): void {
  installRunChat({
    chatEvents: [
      ...persistedResponseEvents(),
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
    ],
  });
  mockResponseFeedback(options);
}

async function openConversation(
  enabled = true,
  pageContext = context,
): Promise<void> {
  await setupPage({
    context: pageContext,
    path: RUN_PATH,
    featureSwitches: {
      [FeatureSwitchKey.ChatResponseFeedback]: enabled,
    },
  });
}

async function responseActions(text = RESPONSE): Promise<HTMLElement> {
  const message = await screen.findByText(text);
  const response = message.closest<HTMLElement>('[data-role="assistant"]');
  if (!response) {
    throw new Error("Expected the assistant response containing its actions");
  }
  return within(response).findByTestId("chat-event-actions");
}

function feedbackMenuItem(menu: HTMLElement, action: string): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return candidate.getAttribute("aria-description") === action;
  });
  if (!item) {
    throw new Error(`Expected feedback menu action "${action}"`);
  }
  return item;
}

async function openFeedbackMenu(actions: HTMLElement): Promise<HTMLElement> {
  click(await findEnabledButton(FEEDBACK_LABEL, actions));
  return screen.findByRole("menu");
}

async function chooseFeedback(
  actions: HTMLElement,
  name: string,
): Promise<void> {
  const menu = await openFeedbackMenu(actions);
  click(feedbackMenuItem(menu, name));
}

function findFeedbackTrigger(
  actions: HTMLElement,
  description = "",
): Promise<HTMLElement> {
  return waitFor(() => {
    const trigger = queryButton(FEEDBACK_LABEL, actions);
    expect(trigger).toBeEnabled();
    expect(trigger).not.toHaveAttribute("aria-disabled", "true");
    expect(trigger).toHaveAccessibleName(FEEDBACK_LABEL);
    expect(trigger?.getAttribute("aria-description") ?? "").toBe(description);
    return trigger!;
  });
}

async function openNegativeFeedback(
  actions: HTMLElement,
): Promise<HTMLElement> {
  await chooseFeedback(actions, "Dislike response");
  return screen.findByRole("dialog", { name: DIALOG_TITLE });
}

async function expectDialogClosed(): Promise<void> {
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();
  });
}

test("A new conversation sends successfully while its creation is pending without a feedback error", async () => {
  const creating = context.mocks.deferred<string>();
  const confirmCreation = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<void>();
  let created = false;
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
    created = true;
    return respond(201, {
      id: body.clientThreadId,
      title: null,
      createdAt: "2026-08-01T10:00:00.000Z",
      selectedModel: "claude-sonnet-5",
      serviceTier: null,
    });
  });
  context.mocks.api(chatResponseFeedbackContract.list, ({ respond }) => {
    return created
      ? respond(200, { feedback: [] })
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Chat thread not found" },
        });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatResponseFeedback]: true },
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
  expect(screen.queryByText("Chat thread not found")).not.toBeInTheDocument();
});

test("The first output of an initially active run can be liked without waiting for historical feedback", async () => {
  const listed = context.mocks.deferred<void>();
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
  mockResponseFeedback({ waitForList: listed.promise });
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
    await findFeedbackTrigger(actions);
    observeDisabled(observer.takeRecords());
    // Stop before opening the menu: a write may legitimately disable actions.
    observer.disconnect();
    expect(disabledTransitions).toStrictEqual([]);
    await chooseFeedback(actions, "Like response");
    await findFeedbackTrigger(actions, GOOD_RESPONSE);
    await expect(
      within(actions).findByText("Thanks for your feedback"),
    ).resolves.toBeInTheDocument();
  } finally {
    observer.disconnect();
    listed.resolve();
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
  mockResponseFeedback({
    saved: [
      {
        runId: RUN_ID,
        rating: "down",
        reasons: ["incomplete"],
        comment: "Missing the owners.",
      },
    ],
    eligibleRunIds: [RUN_ID, newRunId],
    waitForList: listed.promise,
  });

  try {
    await openConversation();
    const historicalActions = await responseActions();
    expect(queryButton(FEEDBACK_LABEL, historicalActions)).toBeDisabled();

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
    await findFeedbackTrigger(actions);
    await chooseFeedback(actions, "Like response");
    await findFeedbackTrigger(actions, GOOD_RESPONSE);
    expect(queryButton(FEEDBACK_LABEL, historicalActions)).toBeDisabled();

    listed.resolve();
    await findFeedbackTrigger(historicalActions, BAD_RESPONSE);
    await findFeedbackTrigger(actions, GOOD_RESPONSE);
  } finally {
    if (!listed.settled()) {
      listed.resolve();
    }
  }
});

test("A home composer's first canonical batch keeps its claimed reply unrated and immediately available to like", async () => {
  const initialHistoryRequested = context.mocks.deferred<void>();
  const initialHistory = context.mocks.deferred<void>();
  const listed = context.mocks.deferred<void>();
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
  context.mocks.api(chatResponseFeedbackContract.list, async ({ respond }) => {
    await listed.promise;
    return respond(200, { feedback: [] });
  });
  context.mocks.api(
    chatResponseFeedbackContract.upsert,
    ({ params, body, respond }) => {
      expect(params.threadId).toBe(createdThreadId);
      expect(params.runId).toBe(RUN_ID);
      return respond(200, { runId: params.runId, ...body });
    },
  );

  try {
    await setupPage({
      context,
      path: "/",
      featureSwitches: { [FeatureSwitchKey.ChatResponseFeedback]: true },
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
    await findFeedbackTrigger(actions);
    await chooseFeedback(actions, "Like response");
    await findFeedbackTrigger(actions, GOOD_RESPONSE);
    await expect(
      within(actions).findByText("Thanks for your feedback"),
    ).resolves.toBeInTheDocument();
  } finally {
    if (!initialHistory.settled()) {
      initialHistory.resolve();
    }
    listed.resolve();
  }
});

test("Disabled response feedback preserves the existing copy, share and PDF actions", async () => {
  const clipboard = context.mocks.browser.clipboardWrite();
  const plainClipboard = context.mocks.browser.clipboardWriteText();
  installConversation();
  await openConversation(false);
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
  expect(queryButton(FEEDBACK_LABEL, actions)).not.toBeInTheDocument();
});

test("Liking shows a background-free happy avatar, settles to a filled thumb after three seconds and can be undone", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();
  await findFeedbackTrigger(actions);

  await chooseFeedback(actions, "Like response");
  const thanks = await within(actions).findByText("Thanks for your feedback");
  expect(thanks.closest('[role="status"]')).toBeInTheDocument();
  const avatar = thanks.parentElement?.querySelector("[data-okou-avatar]");
  expect(avatar).toBeInTheDocument();
  expect(avatar?.querySelector("image")).not.toBeInTheDocument();
  const selected = await findFeedbackTrigger(actions, GOOD_RESPONSE);
  expect(selected.querySelector("svg")).not.toBeInTheDocument();

  const finished = context.mocks.deferred<void>();
  const observer = new MutationObserver(() => {
    if (!thanks.isConnected) {
      finished.resolve();
    }
  });
  observer.observe(actions, { childList: true, subtree: true });
  try {
    await finished.promise;
  } finally {
    observer.disconnect();
  }
  expect(selected.querySelector("svg")).toHaveAttribute("fill", "currentColor");
  expect(
    within(actions).queryByText("Thanks for your feedback"),
  ).not.toBeInTheDocument();
  expect(selected).toHaveAccessibleDescription(GOOD_RESPONSE);

  await chooseFeedback(actions, "Remove like");
  const unrated = await findFeedbackTrigger(actions);
  expect(unrated.querySelector("svg")).toHaveAttribute("fill", "none");
});

test.each([
  { input: "mouse", press: "[MouseLeft>]", release: "[/MouseLeft]" },
  { input: "touch", press: "[TouchA>]", release: "[/TouchA]" },
])(
  "Opening feedback with $input leaves both choices neutral",
  async ({ press, release }) => {
    installConversation();
    await openConversation();
    const actions = await responseActions();
    const trigger = await findFeedbackTrigger(actions);
    const user = userEvent.setup({ delay: null });

    await user.pointer([{ keys: press, target: trigger }, { keys: release }]);
    const menu = await screen.findByRole("menu");
    await waitFor(() => {
      expect(menu).toHaveFocus();
    });

    const bad = feedbackMenuItem(menu, "Dislike response");
    await user.pointer([{ keys: press, target: bad }, { keys: release }]);
    const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
    await waitFor(() => {
      expect(dialog.contains(document.activeElement)).toBeTruthy();
    });
    click(await findEnabledButton("Cancel", dialog));
    await expectDialogClosed();
    await waitFor(() => {
      expect(trigger).toHaveFocus();
    });
    expect(trigger).not.toHaveAttribute("aria-description");
  },
);

test.each([
  { key: "{Enter}", name: "Enter" },
  { key: " ", name: "Space" },
])(
  "The feedback menu supports $name activation, keyboard choices, Escape dismissal and focus return",
  async ({ key }) => {
    installConversation();
    await openConversation();
    const actions = await responseActions();
    const trigger = await findFeedbackTrigger(actions);
    const user = userEvent.setup({ delay: null });

    let menu = await openFeedbackMenu(actions);
    expect(queryAllByRoleFast("menuitem", menu)).toHaveLength(2);
    const good = feedbackMenuItem(menu, "Like response");
    const bad = feedbackMenuItem(menu, "Dislike response");
    expect(good).toHaveAccessibleName(GOOD_RESPONSE);
    expect(good).toHaveAccessibleDescription("Like response");
    expect(good).toHaveTextContent(GOOD_RESPONSE);
    expect(bad).toHaveAccessibleName(BAD_RESPONSE);
    expect(bad).toHaveAccessibleDescription("Dislike response");
    expect(bad).toHaveTextContent(BAD_RESPONSE);
    await user.keyboard("{Home}");
    expect(good).toHaveFocus();
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(trigger).toHaveFocus();
    });
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
    expect(trigger).not.toHaveAttribute("aria-description");

    await user.keyboard(key);
    menu = await screen.findByRole("menu");
    expect(feedbackMenuItem(menu, "Like response")).toHaveFocus();
    await user.keyboard("{ArrowDown}");
    expect(feedbackMenuItem(menu, "Dislike response")).toHaveFocus();
    await user.keyboard(key);
    const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
    await waitFor(() => {
      expect(dialog.contains(document.activeElement)).toBeTruthy();
    });
    await user.keyboard("{Escape}");
    await expectDialogClosed();
    await waitFor(() => {
      expect(trigger).toHaveFocus();
    });
    expect(trigger).not.toHaveAttribute("aria-description");

    await user.keyboard(key);
    menu = await screen.findByRole("menu");
    await user.keyboard("{Home}");
    expect(feedbackMenuItem(menu, "Like response")).toHaveFocus();
    await user.keyboard(key);
    const selected = await findFeedbackTrigger(actions, GOOD_RESPONSE);
    await waitFor(() => {
      expect(selected).toHaveFocus();
    });
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  },
);

test("Opening another chat beside the same thread settles its active like reaction", async () => {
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
    featureSwitches: { [FeatureSwitchKey.ChatResponseFeedback]: true },
  });
  const actions = await responseActions();
  const user = userEvent.setup({ delay: null });
  await chooseFeedback(actions, "Like response");
  await expect(
    within(actions).findByText("Thanks for your feedback"),
  ).resolves.toBeInTheDocument();
  expect(actions.querySelector("[data-okou-avatar]")).toBeInTheDocument();
  const sideLink = continuitySidebarLink(side.id);

  await user.keyboard("{Alt>}");
  await user.click(sideLink);
  await user.keyboard("{/Alt}");
  await screen.findByText("Reference conversation", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname).toBe(RUN_PATH);
  expect(new URLSearchParams(location.search).get("sidebar")).toBe(side.id);
  const retainedActions = await responseActions();
  const selected = await findFeedbackTrigger(retainedActions, GOOD_RESPONSE);
  await waitFor(() => {
    expect(
      within(retainedActions).queryByText("Thanks for your feedback"),
    ).not.toBeInTheDocument();
  });
  expect(selected.querySelector("svg")).toHaveAttribute("fill", "currentColor");
});

test("Negative feedback saves the chosen reasons and comment, closes the dialog and can be removed", async () => {
  const submission = context.mocks.deferred<FeedbackSubmission>();
  installConversation({ captureSubmission: submission.resolve });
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
  await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    runId: RUN_ID,
    body: {
      rating: "down",
      reasons: ["inaccurate", "incomplete"],
      comment,
    },
  });

  await chooseFeedback(actions, "Remove dislike");
  await findFeedbackTrigger(actions);
});

test("Keyboard removal of a saved dislike keeps its rating and focus until the server confirms removal", async () => {
  const removed = context.mocks.deferred<void>();
  installConversation({
    saved: [
      {
        runId: RUN_ID,
        rating: "down",
        reasons: ["incomplete"],
        comment: "Missing the owners.",
      },
    ],
    waitForRemoval: removed.promise,
  });
  await openConversation();
  const actions = await responseActions();
  const trigger = await findFeedbackTrigger(actions, BAD_RESPONSE);
  const user = userEvent.setup({ delay: null });

  try {
    trigger.focus();
    await user.keyboard("{Enter}");
    const menu = await screen.findByRole("menu");
    await user.keyboard("{End}");
    expect(feedbackMenuItem(menu, "Remove dislike")).toHaveFocus();
    await user.keyboard("{Enter}");
    await waitFor(() => {
      expect(trigger).toHaveAttribute("aria-disabled", "true");
      expect(trigger).toHaveFocus();
    });
    expect(trigger).toHaveAccessibleDescription(BAD_RESPONSE);
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();
    await user.keyboard("{Enter}");
    expect(trigger).toHaveFocus();
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();

    removed.resolve();
    const neutral = await findFeedbackTrigger(actions);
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
  await findFeedbackTrigger(actions);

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
  await findFeedbackTrigger(actions);
});

test("Submission stays pending until saved and returns focus to the feedback button", async () => {
  const saved = context.mocks.deferred<void>();
  installConversation({ waitForSubmission: saved.promise });
  await openConversation();
  const actions = await responseActions();
  const user = userEvent.setup({ delay: null });
  const dialog = await openNegativeFeedback(actions);
  const comment = within(dialog).getByRole("textbox", { name: COMMENT_LABEL });
  await fill(comment, "Keep the response concise.");
  const submit = await findEnabledButton("Submit feedback", dialog);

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
  const selected = await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
  await waitFor(() => {
    expect(selected).toHaveFocus();
  });
});

test("Unpersisted streaming output keeps a focused negative draft and its pending submission open", async () => {
  const saved = context.mocks.deferred<void>();
  const submission = context.mocks.deferred<FeedbackSubmission>();
  installRunChat({
    chatEvents: persistedResponseEvents(),
    activeRunIds: [RUN_ID],
  });
  mockResponseFeedback({
    waitForSubmission: saved.promise,
    captureSubmission: submission.resolve,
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
    featureSwitches: { [FeatureSwitchKey.ChatResponseFeedback]: true },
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
    const selected = await findFeedbackTrigger(latestActions, BAD_RESPONSE);
    await waitFor(() => {
      expect(selected).toHaveFocus();
    });
    await expect(submission.promise).resolves.toStrictEqual({
      threadId: RUN_THREAD_ID,
      runId: RUN_ID,
      body: { rating: "down", reasons: ["incomplete"], comment },
    });
  } finally {
    if (!saved.settled()) {
      saved.resolve();
    }
  }
});

test("A negative rating can be submitted without a reason or comment", async () => {
  const submission = context.mocks.deferred<FeedbackSubmission>();
  installConversation({ captureSubmission: submission.resolve });
  await openConversation();
  const actions = await responseActions();

  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Submit feedback", dialog));
  await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    runId: RUN_ID,
    body: { rating: "down", reasons: [], comment: "" },
  });
});

test("A failed submission preserves the negative draft and the user can retry it", async () => {
  installConversation({ failFirstSubmission: true });
  await openConversation();
  const actions = await responseActions();

  const dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Too slow or stuck", dialog));
  const comment = "The checklist took too long to arrive.";
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    comment,
  );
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
  await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
});

test("Cancelling a switch to dislike keeps the saved like until a negative submission succeeds", async () => {
  installConversation({
    saved: [{ runId: RUN_ID, rating: "up", reasons: [], comment: "" }],
  });
  await openConversation();
  const actions = await responseActions();
  await findFeedbackTrigger(actions, GOOD_RESPONSE);

  let dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Didn't follow instructions", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    "Use the original outline.",
  );
  click(await findEnabledButton("Cancel", dialog));
  await expectDialogClosed();
  await findFeedbackTrigger(actions, GOOD_RESPONSE);

  dialog = await openNegativeFeedback(actions);
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue("");
  click(await findEnabledButton("Didn't follow instructions", dialog));
  click(await findEnabledButton("Submit feedback", dialog));
  await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
});

test("Saved ratings restore per run and replacing or removing one rating leaves other runs unchanged", async () => {
  const previousRunId = "b0000000-0000-4000-a000-000000000821";
  const previousPromptId = "b0000000-0000-4000-a000-000000000822";
  const previousResponseId = "b0000000-0000-4000-a000-000000000823";
  const previousCompletedId = "b0000000-0000-4000-a000-000000000824";
  const intermediateResponseId = "b0000000-0000-4000-a000-000000000825";
  const previousResponse = "The earlier release risks are documented.";
  const submission = context.mocks.deferred<FeedbackSubmission>();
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
  mockResponseFeedback({
    saved: [
      { runId: previousRunId, rating: "up", reasons: [], comment: "" },
      {
        runId: RUN_ID,
        rating: "down",
        reasons: ["incomplete"],
        comment: "Missing the owners.",
      },
    ],
    eligibleRunIds: [previousRunId, RUN_ID],
    captureSubmission: submission.resolve,
  });
  const original = createTestRuntime(context);
  await openConversation(true, original);
  const earlierActions = await responseActions(previousResponse);
  const actions = await responseActions();
  await findFeedbackTrigger(earlierActions, GOOD_RESPONSE);
  await findFeedbackTrigger(actions, BAD_RESPONSE);

  await chooseFeedback(actions, "Like response");
  await findFeedbackTrigger(actions, GOOD_RESPONSE);
  await findFeedbackTrigger(earlierActions, GOOD_RESPONSE);
  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    runId: RUN_ID,
    body: { rating: "up", reasons: [], comment: "" },
  });

  cleanup();
  if (vi.isMockFunction(history.replaceState)) {
    vi.mocked(history.replaceState).mockRestore();
  }
  await openConversation(true, createTestRuntime(context));
  original.dispose();
  const restoredEarlierActions = await responseActions(previousResponse);
  const restoredActions = await responseActions();
  await findFeedbackTrigger(restoredActions, GOOD_RESPONSE);
  await findFeedbackTrigger(restoredEarlierActions, GOOD_RESPONSE);

  await chooseFeedback(restoredActions, "Remove like");
  await findFeedbackTrigger(restoredActions);
  await findFeedbackTrigger(restoredEarlierActions, GOOD_RESPONSE);
});

test("A same-run consumed input ending in failure keeps the prior response's rating and open draft", async () => {
  const events = persistedResponseEvents();
  const activeRunIds = [RUN_ID];
  installRunChat({ chatEvents: events, activeRunIds });
  mockResponseFeedback({
    saved: [{ runId: RUN_ID, rating: "up", reasons: [], comment: "" }],
  });
  await openConversation();
  const actions = await responseActions();
  await findFeedbackTrigger(actions, GOOD_RESPONSE);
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
  await findFeedbackTrigger(retainedActions, GOOD_RESPONSE);
  await chooseFeedback(retainedActions, "Remove like");
  await findFeedbackTrigger(retainedActions);
});

test("A run keeps its rating and one open feedback draft when later output groups arrive", async () => {
  const intermediateResponseId = "b0000000-0000-4000-a000-000000000831";
  const steerId = "b0000000-0000-4000-a000-000000000832";
  const intermediateResponse =
    "Checking the owners before preparing the checklist.";
  const submission = context.mocks.deferred<FeedbackSubmission>();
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
  mockResponseFeedback({
    captureSubmission: (feedback) => {
      if (feedback.body.rating === "down") {
        submission.resolve(feedback);
      }
    },
  });
  await openConversation();
  const initialActions = await responseActions(intermediateResponse);

  await chooseFeedback(initialActions, "Like response");
  await findFeedbackTrigger(initialActions, GOOD_RESPONSE);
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
  expect(
    actions.querySelector('button[aria-label="Response feedback"]'),
  ).toHaveAccessibleDescription(GOOD_RESPONSE);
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
  const disliked = await findFeedbackTrigger(actions, BAD_RESPONSE);
  await expectDialogClosed();
  await waitFor(() => {
    expect(disliked).toHaveFocus();
  });

  const intermediateActions = await responseActions(intermediateResponse);
  expect(queryButton("Copy message", intermediateActions)).toBeEnabled();
  expect(queryButton("Share message", intermediateActions)).toBeEnabled();
  expect(queryButton("Generate PDF", intermediateActions)).toBeEnabled();
  expect(
    queryButton(FEEDBACK_LABEL, intermediateActions),
  ).not.toBeInTheDocument();

  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    runId: RUN_ID,
    body: { rating: "down", reasons: ["incomplete"], comment },
  });
});
