import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { publicArtifactUrl } from "./chat-attachment-test-helpers.ts";
import { screen, within, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  expectTextOrder,
  findEnabledButton,
  promptEvent,
  publishRunUpdate,
  RUN_PATH,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import { composerModelTrigger } from "./chat-composer-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  openModelPanel,
  findModelOption,
  closeModelPanel,
} from "./chat-model-panel-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();

const runId = "324cc3fd-7222-4615-984c-9edc05f33929";
const { installRunChat } = createChatRunFixtures(context);

test("chat-run-steer-003 retains the selected prompt and its changing status when a run claims it", async () => {
  const text = "Review the API";
  const queued = promptEvent({ id: "before-claim", text, seqId: 1 });
  const events = [queued];
  installRunChat({ chatEvents: events });
  await setupPage({ context, path: RUN_PATH });
  const waiting = await screen.findByText("Waiting for an Okou Computer");
  const prompt = screen.getByText(text);
  const range = document.createRange();
  range.setStartBefore(prompt);
  range.setEndAfter(waiting.closest('[data-role="assistant-thinking"]')!);
  const selection = window.getSelection()!;
  selection.removeAllRanges();
  selection.addRange(range);
  expect(selection.toString()).toMatch(
    /^Review the API.*Waiting for an Okou Computer.*View usage$/s,
  );
  events.push({
    ...queued,
    id: "claimed",
    seqId: 2,
    runId,
    revokesEventId: queued.id,
  });
  publishRunUpdate();
  await screen.findByText("Thinking...");
  expect(screen.getAllByText(text)).toHaveLength(1);
  expect(screen.queryByText("Waiting for an Okou Computer")).toBeNull();
  expect(selection.toString()).toMatch(/^Review the API.*Thinking\.\.\.$/s);
});

test("chat-run-steer-005 interrupts the active run while its queued follow-up remains in the conversation", async () => {
  const followup = "List the remaining decisions.";
  const stoppedAt = "The rollout schedule has two stages.";
  const events = [
    promptEvent({
      id: "start",
      seqId: 1,
      runId,
      text: "Audit the release plan.",
    }),
    assistantEvent({
      id: "progress",
      seqId: 2,
      runId,
      text: "Reviewing the rollout schedule.",
    }),
    promptEvent({ id: "follow-up", seqId: 3, text: followup }),
  ];
  installRunChat({
    activeRunIds: [runId],
    chatEvents: events,
    onInterruptEventAppend: ({ interruptsRunId }) => {
      // This final progress update is delivered in the same authoritative feed
      // as the interrupt. The optimistic Stop action cannot render it.
      if (interruptsRunId === runId) {
        events.push(
          assistantEvent({
            id: "final-progress",
            seqId: 4,
            runId,
            text: stoppedAt,
          }),
        );
      }
    },
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText(followup);
  await screen.findByText("Thinking...");
  click(await findEnabledButton("Stop"));
  await screen.findByText(stoppedAt);
  await screen.findByText("Waiting for an Okou Computer");
  expect(screen.getByText(followup)).toBeVisible();
  expect(screen.queryByRole("listitem", { name: "Queued message" })).toBeNull();
});

test.each(["history", "live"])(
  "keeps the follow-up and final reply in order on their original day when delivery is confirmed after midnight (%s)",
  async (mode) => {
    mockNow(new Date(2026, 9, 28, 12), context.signal);
    const at = (seqId: number) => {
      return {
        seqId,
        createdAt: new Date(2026, 9, 27, 23, 59, 56 + seqId).toISOString(),
      };
    };
    const request = "Review the launch plan.";
    const followup = "Include the release date.";
    const answer = "Launch is scheduled for Friday.";
    const pending = promptEvent({ id: "pending", text: followup, ...at(2) });
    const events = [
      promptEvent({ id: runId, runId, text: request, ...at(1) }),
      pending,
    ];
    const finish = [
      assistantEvent({ id: "reply", runId, text: answer, ...at(3) }),
      {
        ...pending,
        id: "delivered",
        runId,
        revokesEventId: pending.id,
        ...at(4),
      },
      completedEvent({ id: "done-1", runId, ...at(5) }),
    ];
    if (mode === "history") {
      events.push(...finish);
    }
    installRunChat({ chatEvents: events });
    await setupPage({ context, path: RUN_PATH });
    if (mode === "live") {
      await screen.findByText(followup);
      events.push(...finish);
      publishRunUpdate();
    }

    const done = await screen.findByText(/^All done/);
    expectTextOrder(request, followup, answer);
    const days = screen.getAllByRole("separator", {
      name: /^(Yesterday|Today)$/,
    });
    expect(days).toHaveLength(1);
    expect(days[0]).toHaveAccessibleName("Yesterday");
    expect(done.closest('[data-role="assistant"]')).toContainElement(
      screen.getByText(answer),
    );
  },
);

test("An unclaimed steer shows Thinking before delivery and keeps both timed results when claimed", async () => {
  const at = (sec: number) => {
    return new Date(Date.UTC(2026, 8, 9, 10, 0, sec)).toISOString();
  };
  const output = (
    sec: number,
    id: string,
    text: string,
    file: string,
    seqId: number,
  ) => {
    return assistantEvent({
      id,
      runId,
      seqId,
      createdAt: at(sec),
      text: text + "\n\n[" + file + "](" + publicArtifactUrl(file) + ")",
    });
  };
  const events = [
    promptEvent({
      id: "api-request",
      text: "Review the API",
      runId,
      seqId: 1,
      createdAt: at(0),
    }),
    output(8, "review", "Review complete.", "review.md", 2),
  ];
  installRunChat({ activeRunIds: [runId], chatEvents: events });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Review complete.");
  const queueItem = promptEvent({
    id: "waiting-on-errors",
    text: "Check error handling.",
    seqId: 3,
    createdAt: at(12),
  });
  events.push(queueItem);
  publishRunUpdate();
  await screen.findByText("Check error handling.");
  await screen.findByText("Thinking...");
  expect(screen.queryByRole("listitem", { name: "Queued message" })).toBeNull();
  expect(screen.queryByText("Waiting for an Okou Computer")).toBeNull();
  expect(screen.getByText("Worked for 12 sec")).toBeInTheDocument();
  events.push({
    ...queueItem,
    id: "delivered-to-review",
    runId,
    seqId: 4,
    revokesEventId: queueItem.id,
  });
  publishRunUpdate();

  const steer = screen.getByText("Check error handling.");
  events.push(
    output(18, "followup", "Error paths checked.", "errors.md", 5),
    completedEvent({ id: "finished", runId, seqId: 6, createdAt: at(20) }),
  );
  publishRunUpdate();
  const followup = await screen.findByText("Error paths checked.");
  await waitFor(() => {
    return expect(screen.queryByText("Thinking...")).toBeNull();
  });
  const initial = screen.getByText("Review complete.");
  expect(
    initial.compareDocumentPosition(steer) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(
    steer.compareDocumentPosition(followup) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  for (const [message, file] of [
    [initial, "review.md"],
    [followup, "errors.md"],
  ] as const) {
    const result = within(
      message.closest<HTMLElement>('[data-role="assistant"]')!,
    );
    expect(result.getByText(file)).toBeInTheDocument();
    expect(result.getByLabelText("Copy message")).toBeInTheDocument();
  }
  await screen.findByText("Worked for 12 sec");
  await screen.findByText("Worked for 8 sec");
});

test("prompt-link-008 A separate composer retains Claude Sonnet 5.5 after the linked GPT 6 Astra submission completes", async () => {
  const link = "Launch original research",
    next = "Send my next task with this model.",
    model = "gpt-6-astra";
  accountModels(context, [model, "claude-sonnet-5-5"], model);
  const received = context.mocks.deferred<void>(),
    release = context.mocks.deferred<void>(),
    confirmed = context.mocks.deferred<string | null | undefined>();
  const completed: string[] = [];
  mockChatLifecycle(context, {
    sendGate: ({ prompt }) => {
      return prompt === link ? release.promise : Promise.resolve();
    },
    onSendRequest: (b) => {
      if (b.prompt === link) {
        received.resolve();
      } else if (b.prompt === next) {
        confirmed.resolve(b.prompt);
      }
    },
    onThreadCreate: (b) => {
      completed.push(b.model ?? "none");
    },
  });
  const app = await startPage({
    context,
    path: "/prompt?" + new URLSearchParams({ model, prompt: link }).toString(),
  });
  await received.promise;
  click(await findFastControl("link", "Okou"));
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  const panel = await openModelPanel("GPT 6 Astra");
  click(await findModelOption(/Claude Sonnet 5.5/, panel));
  await closeModelPanel();
  await composerModelTrigger("Claude Sonnet 5.5");
  let linkedStartupFinished = false;
  const linkedStartup = (async () => {
    await app.ready;
    linkedStartupFinished = true;
  })();
  release.resolve();
  await waitFor(() => {
    return expect(linkedStartupFinished).toBeTruthy();
  });
  await linkedStartup;
  await composerModelTrigger("Claude Sonnet 5.5");
  await sendText(next);
  await expect(confirmed.promise).resolves.toBe(next);
  expect(completed).toStrictEqual([model, "claude-sonnet-5-5"]);
  await expect(screen.findByText(next)).resolves.toBeVisible();
});

test.each([
  { active: 10, status: "All Okou Computers are busy" },
  { active: 1, status: "Waiting for an Okou Computer" },
])(
  "A queued prompt shows '$status' and links to the combined Computer page when workspace computers is off",
  async ({ active, status }) => {
    context.mocks.api(runsQueueContract.getQueue, ({ respond }) => {
      return respond(200, {
        concurrency: {
          tier: "team",
          limit: 10,
          active,
          available: 10 - active,
          memberUsage: [],
        },
        runningTasks: [],
      });
    });
    installRunChat({
      chatEvents: [
        promptEvent({ id: "before-claim", text: "Review the API", seqId: 1 }),
      ],
    });
    await setupPage({
      context,
      path: RUN_PATH,
      featureSwitches: { [FeatureSwitchKey.WorkspaceComputers]: false },
    });
    const label = await screen.findByText(status);
    click(await findFastControl("button", "View usage"));
    expect(new URLSearchParams(location.search).get("pnl_type")).toBe("queue");
    await expect(
      findFastControl("link", "View computers and devices"),
    ).resolves.toHaveAttribute("href", "/computers");
    window.history.back();
    await waitFor(() => {
      expect(queryFastControl("link", "View computers and devices")).toBeNull();
    });
    expect(label).toBeInTheDocument();
    window.history.forward();
    const computers = await findFastControl(
      "link",
      "View computers and devices",
    );
    expect(label).toBeInTheDocument();
    click(computers);
    await screen.findByRole("heading", { name: "Computer" });
    expect(location.pathname + location.search).toBe("/computers");
    expect(computers).not.toBeInTheDocument();
    window.history.back();
    await screen.findByText(status);
    expect(location.pathname + location.search).toBe(
      RUN_PATH + "?pnl_type=queue",
    );
    await findFastControl("link", "View computers and devices");
  },
);
