// @vitest-environment-options {"url":"https://app.okou.ai"}
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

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
