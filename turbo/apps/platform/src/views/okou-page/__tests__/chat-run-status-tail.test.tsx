import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { test, expect } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  assistantEvent,
  promptEvent,
  completedEvent,
  createChatRunFixtures,
  publishRunUpdate,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
  findEnabledButton,
} from "./chat-run-test-fixtures.ts";
import { changeChatIndicators } from "../../../mocks/mock-helpers.ts";
import { publicArtifactUrl } from "./chat-attachment-test-helpers.ts";
import { mockThreadFollowups } from "./chat-test-helpers.ts";

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);
const runId = "70755889-0650-4423-af5f-4469cfa70880";
const checkEventId = "2f1a6c3e-91b4-4d5e-8c7a-0b3d9e6f4a21";
const result = "The dependency check identified two owners.";
const file = "owners.md";
const generic = "This run couldn't finish";
function outputs(): MockChatEventInput[] {
  return [
    promptEvent({
      id: checkEventId,
      seqId: 1,
      runId,
      text: "Check ownership.",
    }),
    assistantEvent({
      id: "ownership",
      seqId: 2,
      runId,
      text: result + "\n\n[" + file + "](" + publicArtifactUrl(file) + ")",
    }),
  ];
}
function failedHistory(): MockChatEventInput[] {
  return [
    ...outputs(),
    {
      id: "baseline-failure",
      runId,
      seqId: 3,
      role: "assistant",
      runLifecycleEvent: "failed",
      createdAt: "2026-08-01T10:00:03Z",
      content: null,
      error: "Run failed",
      failureReason: "unknown",
    },
  ];
}
function retainedAnswer() {
  const turn = screen
    .getByText(result)
    .closest<HTMLElement>('[data-role="assistant"]')!;
  expect(within(turn).getByText(file)).toBeVisible();
  expect(within(turn).getByLabelText("Copy message")).toBeEnabled();
}

async function openFailedCheck() {
  const acknowledgement = context.mocks.deferred<void>();
  const service = installRunChat({
    chatEvents: failedHistory(),
    sendGate: acknowledgement.promise,
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText(generic);
  retainedAnswer();
  return { acknowledgement, service };
}

test("chat-run-status-tail-003 clears the old failure as the unacknowledged continuation starts thinking", async () => {
  const { acknowledgement } = await openFailedCheck();
  await sendText("Continue checking");
  await screen.findByText("Thinking...");
  expect(
    screen.getByText("Continue checking", { selector: '[data-role="user"] *' }),
  ).toBeVisible();
  expect(screen.queryByText(generic)).toBeNull();
  retainedAnswer();
  acknowledgement.resolve();
});

test("chat-run-status-tail-004 places the acknowledged continuation's timeout in the status tail", async () => {
  const { acknowledgement, service } = await openFailedCheck();
  await sendText("Continue checking");
  await screen.findByText("Thinking...");
  acknowledgement.resolve();
  await findEnabledButton("Stop");
  service.failRun("Execution deadline exceeded", "execution_timeout");
  const failure = await screen.findByText("Time limit reached");
  expect(failure.closest("[data-chat-run-status-tail]")).toBeInTheDocument();
  expect(screen.queryByText(generic)).toBeNull();
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.getAllByTestId("chat-event-actions")).toHaveLength(1);
  retainedAnswer();
});

test("chat-run-status-tail-008 retires the completed run's follow-up on a pending new check", async () => {
  const gate = context.mocks.deferred<void>();
  installRunChat({
    sendGate: gate.promise,
    chatEvents: [...outputs(), completedEvent({ id: "done", seqId: 3, runId })],
  });
  const requests = mockThreadFollowups(context, {
    [checkEventId]: { kind: "talk", prompt: "Summarize the check" },
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.FollowupPlaceholder]: false },
  });
  const group = await screen.findByRole("group", { name: "Keep going" });
  expect(within(group).getByText("Summarize the check")).toBeVisible();
  expect(requests).toContainEqual({
    threadId: RUN_THREAD_ID,
    userEventId: checkEventId,
  });
  await sendText("Start another check");
  await screen.findByText("Thinking...");
  expect(
    screen.getByText("Start another check", {
      selector: '[data-role="user"] *',
    }),
  ).toBeVisible();
  expect(screen.queryByRole("group", { name: "Keep going" })).toBeNull();
  retainedAnswer();
  gate.resolve();
});

test("chat-run-status-tail-009 asks for the follow-up once the running check completes", async () => {
  const active = [runId];
  const events = outputs();
  installRunChat({ activeRunIds: active, chatEvents: events });
  const requests = mockThreadFollowups(context, {
    [checkEventId]: { kind: "talk", prompt: "Summarize the check" },
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.FollowupPlaceholder]: false },
  });
  await screen.findByText("Thinking...");
  expect(screen.queryByRole("group", { name: "Keep going" })).toBeNull();
  events.push(completedEvent({ id: "done", seqId: 3, runId }));
  active.splice(0);
  publishRunUpdate();
  changeChatIndicators();
  const group = await screen.findByRole("group", { name: "Keep going" });
  expect(within(group).getByText("Summarize the check")).toBeVisible();
  expect(requests).toContainEqual({
    threadId: RUN_THREAD_ID,
    userEventId: checkEventId,
  });
});

test.each([
  { active: true, name: "chat-run-status-tail-005" },
  { active: false, name: "Inactive conversation control" },
])(
  "$name A recorded continuation preserves its earlier report with active membership $active",
  async ({ active }) => {
    const continuation = "Continue from the recorded input";
    installRunChat({
      threadTitle: "Dependency report",
      activeRunIds: active ? [runId] : [],
      chatEvents: [
        ...failedHistory(),
        promptEvent({
          id: "recorded-second-input",
          runId,
          seqId: 4,
          text: continuation,
        }),
      ],
    });
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText(continuation);
    retainedAnswer();
    expect(screen.queryByText(generic)).not.toBeInTheDocument();
    expect(screen.queryByText("Thinking...")).not.toBeInTheDocument();
    const list = within(
      await screen.findByTestId("sidebar-chat-threads-virtual-list"),
    );
    const thread = (await list.findByText("Dependency report")).closest("a")!;
    await waitFor(() => {
      expect(within(thread).queryByText("Running") !== null).toBe(active);
    });
  },
);
