// @vitest-environment-options {"url":"https://app.okou.ai"}
import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findComposer,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle, mockThreadFollowups } from "./chat-test-helpers.ts";

// @vitest-environment-options {"url":"https://app.okou.ai"}

const context = testContext();

test("chat-engagement-telemetry-002 expanding the completed twenty-second history reports its status", async () => {
  const analytics = context.mocks.posthog();
  const runId = "f82f0aba-40a8-4f18-891e-1a9d5525f804";
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        role: "user",
        runId,
        content: "Review the milestones",
        createdAt: "2026-10-01T10:00:00Z",
      },
      {
        role: "assistant",
        runId,
        content: "Checking the milestones",
        createdAt: "2026-10-01T10:00:05Z",
      },
      {
        role: "assistant",
        runId,
        content: "Review complete",
        runLifecycleEvent: "completed",
        createdAt: "2026-10-01T10:00:20Z",
      },
    ],
  });
  await setupPage({ context, host: "app.okou.ai", path: RUN_PATH });
  await screen.findByText("Review complete");
  const toggle = await findFastControl("button", "Expand work history");
  expect(toggle).toHaveTextContent(/20s|20 sec/);
  expect(screen.queryByText("Checking the milestones")).toBeNull();
  click(toggle);
  await screen.findByText("Checking the milestones");
  expect(
    analytics.events
      .filter((e) => {
        return e.name === "chat_work_history_expanded";
      })
      .map((e) => {
        return e.properties;
      }),
  ).toStrictEqual([expect.objectContaining({ work_status: "completed" })]);
});

test("chat-engagement-telemetry-003 follow-up placeholder reports impression once and selections from button and Tab", async () => {
  const analytics = context.mocks.posthog();
  const runId = "d0000000-0000-4000-a000-000000076901";
  const userEventId = "d0000000-0000-4000-a000-000000076902";
  const followup = {
    kind: "generate" as const,
    prompt: "Draft the presentation",
    generationType: "presentation" as const,
  };
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        id: userEventId,
        role: "user",
        runId,
        content: "Review options",
        createdAt: "2026-10-01T10:00:00Z",
      },
      {
        role: "assistant",
        runId,
        content: "One next step",
        runLifecycleEvent: "completed",
        createdAt: "2026-10-01T10:00:20Z",
      },
    ],
  });
  mockThreadFollowups(context, { [userEventId]: followup });
  await setupPage({ context, host: "app.okou.ai", path: RUN_PATH });
  const user = userEvent.setup({ delay: null });
  const editor = await findComposer();
  const accept = await findFastControl("button", "Use this suggestion");
  await user.click(accept);
  expect(editor.textContent).toBe(followup.prompt);
  await fill(editor, "");
  await user.click(editor);
  await user.keyboard("{Tab}");
  expect(editor.textContent).toBe(followup.prompt);

  expect(
    analytics.events
      .filter((e) => {
        return e.name === "chat_recommended_followups_shown";
      })
      .map((e) => {
        return e.properties;
      }),
  ).toStrictEqual([
    expect.objectContaining({
      chat_thread_id: RUN_THREAD_ID,
      assistant_message_id: userEventId,
      followup_layout: "followup-placeholder",
      followup_count: 1,
      workflow_followup_count: 0,
      email_followup_count: 0,
      followup_kinds: ["generate"],
      generation_types: ["presentation"],
    }),
  ]);
  expect(
    analytics.events
      .filter((e) => {
        return e.name === "chat_recommended_followup_selected";
      })
      .map((e) => {
        return e.properties;
      }),
  ).toStrictEqual([
    expect.objectContaining({
      chat_thread_id: RUN_THREAD_ID,
      assistant_message_id: userEventId,
      followup_layout: "followup-placeholder",
      followup_index: 0,
      followup_count: 1,
      followup_kind: "generate",
      generation_type: "presentation",
      accept_method: "button",
    }),
    expect.objectContaining({
      chat_thread_id: RUN_THREAD_ID,
      assistant_message_id: userEventId,
      followup_layout: "followup-placeholder",
      followup_index: 0,
      followup_count: 1,
      followup_kind: "generate",
      generation_type: "presentation",
      accept_method: "tab",
    }),
  ]);
});

test("chat-engagement-telemetry-004 unavailable follow-up reports zero-count placeholder impression", async () => {
  const analytics = context.mocks.posthog();
  const runId = "d0000000-0000-4000-a000-000000076911";
  const userEventId = "d0000000-0000-4000-a000-000000076912";
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        id: userEventId,
        role: "user",
        runId,
        content: "Done for today",
        createdAt: "2026-10-01T10:00:00Z",
      },
      {
        role: "assistant",
        runId,
        content: "All set.",
        runLifecycleEvent: "completed",
        createdAt: "2026-10-01T10:00:20Z",
      },
    ],
  });
  mockThreadFollowups(context, { [userEventId]: null });
  await setupPage({ context, host: "app.okou.ai", path: RUN_PATH });
  await screen.findByText("All set.");
  await waitFor(() => {
    expect(
      analytics.events
        .filter((e) => {
          return e.name === "chat_recommended_followups_shown";
        })
        .map((e) => {
          return e.properties;
        }),
    ).toStrictEqual([
      expect.objectContaining({
        chat_thread_id: RUN_THREAD_ID,
        assistant_message_id: userEventId,
        followup_layout: "followup-placeholder",
        followup_count: 0,
        workflow_followup_count: 0,
        email_followup_count: 0,
        followup_kinds: [],
        generation_types: [],
      }),
    ]);
  });
  expect(screen.queryByLabelText("Use this suggestion")).toBeNull();
});

test("global-shortcut-telemetry-001 reports the registered shortcut once and skips repeats and dialog keydowns", async () => {
  const analytics = context.mocks.posthog();
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await findComposer();
  const toggle = { key: "b", code: "KeyB", metaKey: true };
  fireEvent.keyDown(document.body, toggle);
  fireEvent.keyDown(document.body, { ...toggle, repeat: true });
  fireEvent.keyDown(document.body, { key: "?", code: "Slash", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: /Keyboard shortcuts/i,
  });
  fireEvent.keyDown(help, toggle);

  expect(
    analytics.events
      .filter((event) => {
        return event.name === "keyboard_shortcut_used";
      })
      .map((event) => {
        return event.properties;
      }),
  ).toStrictEqual([{ shortcut: "mod+b" }, { shortcut: "shift+/" }]);
});
