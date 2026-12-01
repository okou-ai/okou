import {
  chatResponseFeedbackContract,
  type ChatResponseFeedback,
  type ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { readClipboardItemText } from "./chat-clipboard-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  promptEvent,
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
  readonly eventId: string;
  readonly body: ChatResponseFeedbackRequest;
}

interface FeedbackApiOptions {
  readonly saved?: readonly ChatResponseFeedback[];
  readonly eligibleEventIds?: readonly string[];
  readonly failFirstSubmission?: boolean;
  readonly waitForSubmission?: Promise<void>;
  readonly captureSubmission?: (submission: FeedbackSubmission) => void;
}

function mockResponseFeedback(options: FeedbackApiOptions = {}): void {
  // The HTTP fixture owns persistence, just as the API does in production.
  const saved = new Map(
    (options.saved ?? []).map((feedback) => {
      return [feedback.eventId, feedback] as const;
    }),
  );
  const eligibleEventIds = new Set(options.eligibleEventIds ?? [RESPONSE_ID]);
  let failNextSubmission = options.failFirstSubmission ?? false;
  const notFound = {
    error: { code: "NOT_FOUND", message: "Response not found" },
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
        !eligibleEventIds.has(params.eventId)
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
        eventId: params.eventId,
        body,
      });
      const feedback: ChatResponseFeedback = {
        eventId: params.eventId,
        ...body,
      };
      saved.set(params.eventId, feedback);
      return respond(200, feedback);
    },
  );
  context.mocks.api(
    chatResponseFeedbackContract.remove,
    ({ params, respond }) => {
      if (
        params.threadId !== RUN_THREAD_ID ||
        !eligibleEventIds.has(params.eventId)
      ) {
        return respond(404, notFound);
      }
      saved.delete(params.eventId);
      return respond(204);
    },
  );
}

function installConversation(options: FeedbackApiOptions = {}): void {
  installRunChat({
    chatEvents: [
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
      completedEvent({ id: COMPLETED_ID, runId: RUN_ID, seqId: 3 }),
    ],
  });
  mockResponseFeedback(options);
}

async function openConversation(enabled = true): Promise<void> {
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: {
      [FeatureSwitchKey.ChatResponseFeedback]: enabled,
      [FeatureSwitchKey.ChatShareRefresh]: true,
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

test("Liking temporarily replaces the thumb with a background-free happy avatar and can be undone", async () => {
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

  click(removeLike);
  const like = await findEnabledButton("Like response", actions);
  expect(like.querySelector("svg")).toHaveAttribute("fill", "none");
  expect(like).toHaveAttribute("aria-pressed", "false");
  expect(queryButton("Dislike response", actions)).toHaveAttribute(
    "aria-pressed",
    "false",
  );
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
    eventId: RESPONSE_ID,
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
    eventId: RESPONSE_ID,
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
    saved: [{ eventId: RESPONSE_ID, rating: "up", reasons: [], comment: "" }],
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

test("Saved ratings restore per response and changing the final persisted output leaves the earlier response selected", async () => {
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
      { eventId: previousResponseId, rating: "up", reasons: [], comment: "" },
      {
        eventId: RESPONSE_ID,
        rating: "down",
        reasons: ["incomplete"],
        comment: "Missing the owners.",
      },
    ],
    eligibleEventIds: [previousResponseId, intermediateResponseId, RESPONSE_ID],
    captureSubmission: submission.resolve,
  });
  await openConversation();
  const earlierActions = await responseActions(previousResponse);
  const actions = await responseActions();
  const previousLike = await findEnabledButton("Remove like", earlierActions);
  expect(previousLike).toHaveAttribute("aria-pressed", "true");
  const savedDislike = await findEnabledButton("Remove dislike", actions);
  expect(savedDislike).toHaveAttribute("aria-pressed", "true");

  click(savedDislike);
  const dislike = await findEnabledButton("Dislike response", actions);
  expect(dislike).toHaveAttribute("aria-pressed", "false");
  expect(queryButton("Remove like", earlierActions)).toHaveAttribute(
    "aria-pressed",
    "true",
  );

  click(await findEnabledButton("Like response", actions));
  const selected = await findEnabledButton("Remove like", actions);
  expect(selected).toHaveAttribute("aria-pressed", "true");
  expect(queryButton("Remove like", earlierActions)).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(submission.promise).resolves.toStrictEqual({
    threadId: RUN_THREAD_ID,
    eventId: RESPONSE_ID,
    body: { rating: "up", reasons: [], comment: "" },
  });
});
