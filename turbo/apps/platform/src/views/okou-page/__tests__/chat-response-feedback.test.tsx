import {
  chatResponseFeedbackContract,
  type ChatResponseFeedback,
  type ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";

import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { readClipboardItemText } from "./chat-clipboard-test-helpers.ts";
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
  readonly waitForSubmission?: Promise<void>;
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
    ({ params, respond }) => {
      if (params.threadId !== RUN_THREAD_ID) {
        return respond(404, notFound);
      }
      return respond(200, { feedback: [...saved.values()] });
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
    ({ params, respond }) => {
      if (
        params.threadId !== RUN_THREAD_ID ||
        !eligibleRunIds.has(params.runId)
      ) {
        return respond(404, notFound);
      }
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

async function openNegativeFeedback(
  actions: HTMLElement,
): Promise<HTMLElement> {
  click(await findEnabledButton("Dislike response", actions));
  return screen.findByRole("dialog", { name: DIALOG_TITLE });
}

async function expectDialogClosed(): Promise<void> {
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: DIALOG_TITLE }),
    ).not.toBeInTheDocument();
  });
}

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
  expect(queryButton("Like response", actions)).not.toBeInTheDocument();
  expect(queryButton("Dislike response", actions)).not.toBeInTheDocument();
});

test("Liking shows a background-free happy avatar, settles to a solid thumb after three seconds and can be undone", async () => {
  installConversation();
  await openConversation();
  const actions = await responseActions();

  click(await findEnabledButton("Like response", actions));
  const thanks = await within(actions).findByText("Thanks for your feedback");
  expect(thanks.closest('[role="status"]')).toBeInTheDocument();
  const avatar = thanks.parentElement?.querySelector("[data-okou-avatar]");
  expect(avatar).toBeInTheDocument();
  expect(avatar?.querySelector("image")).not.toBeInTheDocument();
  const removeLike = await findEnabledButton("Remove like", actions);
  expect(removeLike.querySelector("svg")).not.toBeInTheDocument();
  expect(removeLike).toHaveAttribute("aria-pressed", "true");
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );

  const finished = context.mocks.deferred<void>();
  const observer = new MutationObserver(() => {
    if (!actions.querySelector("[data-okou-avatar]")) {
      finished.resolve();
    }
  });
  observer.observe(actions, { childList: true, subtree: true });
  try {
    await finished.promise;
  } finally {
    observer.disconnect();
  }
  expect(removeLike.querySelector("svg")).toHaveAttribute(
    "fill",
    "currentColor",
  );
  expect(
    within(actions).queryByText("Thanks for your feedback"),
  ).not.toBeInTheDocument();
  expect(actions.querySelector("[data-okou-avatar]")).not.toBeInTheDocument();
  expect(removeLike).toHaveAttribute("aria-pressed", "true");

  click(removeLike);
  const like = await findEnabledButton("Like response", actions);
  expect(like.querySelector("svg")).toHaveAttribute("fill", "none");
  expect(like).toHaveAttribute("aria-pressed", "false");
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
});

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
  click(await findEnabledButton("Like response", actions));
  await within(actions).findByText("Thanks for your feedback");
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
  const selected = await findEnabledButton("Remove like", retainedActions);
  await waitFor(() => {
    expect(selected.querySelector("svg")).toHaveAttribute(
      "fill",
      "currentColor",
    );
  });
  expect(selected).toHaveAttribute("aria-pressed", "true");
  expect(
    within(retainedActions).queryByText("Thanks for your feedback"),
  ).not.toBeInTheDocument();
  expect(
    retainedActions.querySelector("[data-okou-avatar]"),
  ).not.toBeInTheDocument();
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
  const removeDislike = await findEnabledButton("Remove dislike", actions);
  expect(removeDislike).toHaveAttribute("aria-pressed", "true");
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

  click(removeDislike);
  const dislike = await findEnabledButton("Dislike response", actions);
  expect(dislike).toHaveAttribute("aria-pressed", "false");
  expect(queryButton("Like response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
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
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );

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
  expect(queryButton("Like response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
});

test("Submission stays pending until saved and returns focus to the rating action", async () => {
  const saved = context.mocks.deferred<void>();
  installConversation({ waitForSubmission: saved.promise });
  await openConversation();
  const actions = await responseActions();
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Dislike response", actions));
  const dialog = await screen.findByRole("dialog", { name: DIALOG_TITLE });
  const comment = within(dialog).getByRole("textbox", { name: COMMENT_LABEL });
  await fill(comment, "Keep the response concise.");
  const submit = await findEnabledButton("Submit feedback", dialog);

  await user.click(submit);
  await waitFor(() => {
    expect(submit).toHaveAttribute("aria-busy", "true");
  });
  expect(submit).toHaveAttribute("aria-disabled", "true");
  expect(comment).toBeDisabled();
  await user.keyboard("{Escape}");
  expect(
    screen.getByRole("dialog", { name: DIALOG_TITLE }),
  ).toBeInTheDocument();
  expect(comment).toHaveValue("Keep the response concise.");

  saved.resolve();
  const selected = await findEnabledButton("Remove dislike", actions);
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
    await user.click(submit);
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
    const selected = await findEnabledButton("Remove dislike", latestActions);
    expect(selected).toHaveAttribute("aria-pressed", "true");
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
  const selected = await findEnabledButton("Remove dislike", actions);
  expect(selected).toHaveAttribute("aria-pressed", "true");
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
  const selected = await findEnabledButton("Remove dislike", actions);
  expect(selected).toHaveAttribute("aria-pressed", "true");
  await expectDialogClosed();
});

test("Cancelling a switch to dislike keeps the saved like until a negative submission succeeds", async () => {
  installConversation({
    saved: [{ runId: RUN_ID, rating: "up", reasons: [], comment: "" }],
  });
  await openConversation();
  const actions = await responseActions();
  const liked = await findEnabledButton("Remove like", actions);
  expect(liked).toHaveAttribute("aria-pressed", "true");
  expect(liked.querySelector("svg")).toHaveAttribute("fill", "currentColor");

  let dialog = await openNegativeFeedback(actions);
  click(await findEnabledButton("Didn't follow instructions", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
    "Use the original outline.",
  );
  click(await findEnabledButton("Cancel", dialog));
  await expectDialogClosed();
  expect(queryButton("Remove like", actions)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );

  dialog = await openNegativeFeedback(actions);
  expect(
    within(dialog).getByRole("textbox", { name: COMMENT_LABEL }),
  ).toHaveValue("");
  click(await findEnabledButton("Didn't follow instructions", dialog));
  click(await findEnabledButton("Submit feedback", dialog));
  const disliked = await findEnabledButton("Remove dislike", actions);
  expect(disliked).toHaveAttribute("aria-pressed", "true");
  expect(queryButton("Like response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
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
  const previousLike = await findEnabledButton("Remove like", earlierActions);
  expect(previousLike).toHaveAttribute("aria-pressed", "true");
  const savedDislike = await findEnabledButton("Remove dislike", actions);
  expect(savedDislike).toHaveAttribute("aria-pressed", "true");

  click(await findEnabledButton("Like response", actions));
  const selected = await findEnabledButton("Remove like", actions);
  expect(selected).toHaveAttribute("aria-pressed", "true");
  expect(queryButton("Remove like", earlierActions)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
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
  const restoredLike = await findEnabledButton("Remove like", restoredActions);
  expect(restoredLike).toHaveAttribute("aria-pressed", "true");
  await expect(
    findEnabledButton("Remove like", restoredEarlierActions),
  ).resolves.toHaveAttribute("aria-pressed", "true");

  click(restoredLike);
  const unselected = await findEnabledButton("Like response", restoredActions);
  expect(unselected).toHaveAttribute("aria-pressed", "false");
  expect(queryButton("Remove like", restoredEarlierActions)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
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
  await expect(
    findEnabledButton("Remove like", actions),
  ).resolves.toHaveAttribute("aria-pressed", "true");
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
  const selected = await findEnabledButton("Remove like", retainedActions);
  expect(selected).toHaveAttribute("aria-pressed", "true");
  click(selected);
  await expect(
    findEnabledButton("Like response", retainedActions),
  ).resolves.toHaveAttribute("aria-pressed", "false");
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

  click(await findEnabledButton("Like response", initialActions));
  const liked = await findEnabledButton("Remove like", initialActions);
  expect(liked).toHaveAttribute("aria-pressed", "true");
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
    actions.querySelector('button[aria-label="Remove like"]'),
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
  const disliked = await findEnabledButton("Remove dislike", actions);
  expect(disliked).toHaveAttribute("aria-pressed", "true");
  await expectDialogClosed();
  await waitFor(() => {
    expect(disliked).toHaveFocus();
  });

  const intermediateActions = await responseActions(intermediateResponse);
  expect(queryButton("Copy message", intermediateActions)).toBeEnabled();
  expect(queryButton("Share message", intermediateActions)).toBeEnabled();
  expect(queryButton("Generate PDF", intermediateActions)).toBeEnabled();
  expect(
    queryButton("Remove like", intermediateActions),
  ).not.toBeInTheDocument();
  expect(
    queryButton("Dislike response", intermediateActions),
  ).not.toBeInTheDocument();

  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    runId: RUN_ID,
    body: { rating: "down", reasons: ["incomplete"], comment },
  });
});
