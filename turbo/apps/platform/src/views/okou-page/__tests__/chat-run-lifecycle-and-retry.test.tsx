import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { pushSubscriptionsContract } from "@okouai/api-contracts/contracts/push-subscriptions";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { changeChatIndicators } from "../../../mocks/mock-helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { publicArtifactUrl } from "./chat-attachment-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { createChatLifecycleHelpers } from "./chat-lifecycle-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  creditUsage,
  expectTextOrder,
  findButton,
  findEnabledButton,
  promptEvent,
  publishRunUpdate,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
  usageEvent,
} from "./chat-run-test-fixtures.ts";
import { mockThreadFollowups } from "./chat-test-helpers.ts";
import { action, findAction } from "./workspace-billing-fixtures.ts";

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);

test("chat-run-composer-002 starts the sent review and registers the browser push destination", async () => {
  vi.stubEnv("VITE_VAPID_PUBLIC_KEY_PREVIEW", "AQID");
  createChatLifecycleHelpers(context).mockPushBrowserSupport();
  const subscription = context.mocks.deferred<string>();
  context.mocks.api(pushSubscriptionsContract.register, ({ body, respond }) => {
    subscription.resolve(body.endpoint);
    return respond(201, { success: true });
  });
  installRunChat();
  await setupPage({ context, path: "/" });
  const prompt = "Notify me when the launch review is complete.";
  await fill(await screen.findByRole("textbox", { name: "Message" }), prompt);
  click(await findEnabledButton("Send"));
  await screen.findByText(prompt, { selector: '[data-role="user"] *' });
  await screen.findByText("Thinking...");
  expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
    /^$/,
  );
  await expect(subscription.promise).resolves.toBe(
    "https://push.example.test/subscriptions/chat-send",
  );
});

test("chat-run-composer-004 submits the full launch board with the Auto message", async () => {
  const creationModel = context.mocks.deferred<string | null | undefined>();
  const submitted = context.mocks.deferred<UserMessageDocument | undefined>();
  installRunChat({
    selectedModel: null,
    onThreadCreate: (body) => {
      creationModel.resolve(body.model);
    },
    onRunCreate: (body) => {
      submitted.resolve(body.userMessage);
    },
  });
  context.mocks.api(modelControlsContract.models, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
      },
      models: [
        {
          id: AUTO_SELECTED_MODEL,
          name: "Okou",
          shortName: "Okou",
          provider: "built-in",
        },
      ],
    });
  });
  // Keep the Auto attachment above the 5 MiB multipart request threshold.
  const file = new File(
    [new Uint8Array(5 * 1024 * 1024 + 1)],
    "launch-board.png",
    {
      type: "image/png",
    },
  );
  const id = "bc4927e2-aee5-4ade-b740-774594fbcc69";
  context.mocks.upload.success({
    id,
    filename: file.name,
    size: file.size,
    contentType: file.type,
    url: "https://cdn.vm7.io/artifacts/tests/launch-board.png",
  });
  await setupPage({ context, path: "/" });

  await userEvent.upload(
    await screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
    file,
  );
  await screen.findByLabelText("Remove launch-board.png");
  const message = "Review this launch board";
  await fill(screen.getByRole("textbox", { name: "Message" }), message);
  click(await findEnabledButton("Send"));
  await screen.findByText(message, { selector: '[data-role="user"] *' });
  const received = await submitted.promise;
  await expect(creationModel.promise).resolves.toBeNull();
  expect(received?.parts).toContainEqual(
    expect.objectContaining({
      type: "file",
      fileId: id,
      filenameSnapshot: file.name,
      contentType: file.type,
    }),
  );
});

test("Enter queues a ready attachment after the last character is deleted during a run", async () => {
  const runId = crypto.randomUUID();
  const queued = context.mocks.deferred<UserMessageDocument | undefined>();
  installRunChat({
    activeRunIds: [runId],
    chatEvents: [
      promptEvent({ id: runId, runId, seqId: 1, text: "Review the plan" }),
    ],
    onQueuedEventAppend: ({ userMessage }) => {
      queued.resolve(userMessage);
    },
  });
  const file = new File(["milestones"], "plan.txt", { type: "text/plain" });
  const fileId = crypto.randomUUID();
  context.mocks.upload.success({
    id: fileId,
    filename: file.name,
    size: file.size,
    contentType: file.type,
    url: "https://cdn.okou.io/artifacts/tests/plan.txt",
  });

  await setupPage({ context, path: RUN_PATH });
  await findEnabledButton("Stop");
  const user = userEvent.setup({ delay: null });
  await user.upload(
    await screen.findByLabelText("Attach", { selector: "input" }),
    file,
  );
  await findEnabledButton("Send");
  const editor = screen.getByRole("textbox", { name: "Message" });
  await user.click(editor);
  await user.keyboard("a{Backspace}");
  expect(editor).toHaveTextContent(/^$/);
  await user.keyboard("{Enter}");

  expect((await queued.promise)?.parts).toContainEqual(
    expect.objectContaining({
      type: "file",
      fileId,
      filenameSnapshot: file.name,
    }),
  );
  await findEnabledButton("Stop");
});

test("chat-run-composer-005 keeps the pending automation beside an accepted follow-up in the live conversation", async () => {
  const runId = "3210dce2-b225-4c1e-b7cc-a38a9e1ff853";
  const update = "The launch outline is ready";
  const steer = "Clarify the delivery schedule";
  const instruction = "Send the launch recap tomorrow";
  const next = "Keep the owner names in the plan.";
  mockNow(new Date(2026, 7, 1, 23, 59, 59), context.signal);
  const persist = context.mocks.deferred<void>();
  installRunChat({
    activeRunIds: [runId],
    appendGate: persist.promise,
    chatEvents: [
      promptEvent({ id: runId, runId, seqId: 1, text: "Plan the launch" }),
      assistantEvent({ id: "outline", runId, seqId: 2, text: update }),
      promptEvent({ id: "timing", runId, seqId: 3, text: steer }),
      {
        id: "schedule-recap",
        eventType: "input.automation",
        content: null,
        runId: undefined,
        seqId: 4,
        createdAt: "2026-08-01T10:00:04Z",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "automation",
              workflowName: "Recap",
              automationBrief: instruction,
            },
          ],
        },
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  click(await findButton("1 event waiting"));
  const pending = await screen.findByRole("listitem", {
    name: "Pending automation event",
  });
  expect(pending).toHaveTextContent(instruction);
  await sendText(next);
  await screen.findByText(next, { selector: '[data-role="user"] *' });
  // The acknowledgement crosses midnight. Only the persisted input can
  // acquire the new day and introduce its divider before this message.
  mockNow(new Date(2026, 7, 2, 0, 0, 1), context.signal);
  persist.resolve();
  await screen.findByText("Today");
  expectTextOrder(update, steer, "Today", next);
  expect(
    screen.getByRole("listitem", { name: "Pending automation event" }),
  ).toHaveTextContent(instruction);
  await expect(findEnabledButton("Stop")).resolves.toBeInTheDocument();
});

const RUN_ID = "a0000000-0000-4000-a000-000000000e61";

/** The phone's visual viewport, which shrinks when the keyboard opens. */
class PhoneViewport extends EventTarget {
  height = window.innerHeight;
  width = 390;
  scale = 1;
  offsetTop = 0;
  offsetLeft = 0;
  pageTop = 0;
  pageLeft = 0;
}

function swipe(target: Element, fromY: number, toY: number): void {
  fireEvent.touchStart(target, { touches: [{ clientX: 120, clientY: fromY }] });
  fireEvent.touchMove(target, { touches: [{ clientX: 120, clientY: toY }] });
  fireEvent.touchEnd(target, { touches: [] });
}

test("Keep mobile chat gestures predictable in the standalone app", async () => {
  const viewport = new PhoneViewport();
  vi.stubGlobal("visualViewport", viewport);
  context.mocks.browser.matchMedia((query) => {
    return (
      query === "(display-mode: standalone)" || query === "(pointer: coarse)"
    );
  });
  installRunChat({
    chatEvents: [
      promptEvent({
        id: "audit-request",
        runId: RUN_ID,
        seqId: 1,
        text: "Audit the release notes",
      }),
    ],
    activeRunIds: [RUN_ID],
  });
  await setupPage({ context, path: RUN_PATH });
  await readyChat();
  const editor = await findComposerEditor();
  const user = userEvent.setup({ delay: null });
  await user.click(editor);
  await user.paste("Add a summary");
  // The on-screen keyboard covers the lower part of the screen.
  viewport.height = window.innerHeight - 340;
  viewport.dispatchEvent(new Event("resize"));
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute(
      "data-keyboard-open",
      "true",
    );
  });

  swipe(editor, 520, 470);
  expect(editor).toHaveFocus();

  swipe(editor, 470, 520);
  expect(editor).not.toHaveFocus();
  expect(editor).toBeInTheDocument();

  await user.click(editor);
  expect(editor).toHaveFocus();
  const history = document.querySelector(
    "[data-scroll-container]",
  ) as HTMLElement;
  swipe(history, 200, 260);

  expect(editor).not.toHaveFocus();
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Add a summary",
  );
});

const statusTailRunId = "70755889-0650-4423-af5f-4469cfa70880";
const checkEventId = "2f1a6c3e-91b4-4d5e-8c7a-0b3d9e6f4a21";
const result = "The dependency check identified two owners.";
const file = "owners.md";
const generic = "Something went wrong";

function outputs(): MockChatEventInput[] {
  return [
    promptEvent({
      id: checkEventId,
      seqId: 1,
      runId: statusTailRunId,
      text: "Check ownership.",
    }),
    assistantEvent({
      id: "ownership",
      seqId: 2,
      runId: statusTailRunId,
      text: result + "\n\n[" + file + "](" + publicArtifactUrl(file) + ")",
    }),
  ];
}

function failedHistory(): MockChatEventInput[] {
  return [
    ...outputs(),
    {
      id: "baseline-failure",
      runId: statusTailRunId,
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
    chatEvents: [
      ...outputs(),
      completedEvent({ id: "done", seqId: 3, runId: statusTailRunId }),
    ],
  });
  const requests = mockThreadFollowups(context, {
    [checkEventId]: { kind: "talk", prompt: "Summarize the check" },
  });
  await setupPage({
    context,
    path: RUN_PATH,
  });
  await expect(screen.findByText("Summarize the check")).resolves.toBeVisible();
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
  expect(screen.queryByText("Summarize the check")).toBeNull();
  retainedAnswer();
  gate.resolve();
});

test("chat-run-status-tail-009 asks for the follow-up once the running check completes", async () => {
  const active = [statusTailRunId];
  const events = outputs();
  installRunChat({ activeRunIds: active, chatEvents: events });
  const requests = mockThreadFollowups(context, {
    [checkEventId]: { kind: "talk", prompt: "Summarize the check" },
  });
  await setupPage({
    context,
    path: RUN_PATH,
  });
  await screen.findByText("Thinking...");
  expect(screen.queryByText("Summarize the check")).toBeNull();
  events.push(completedEvent({ id: "done", seqId: 3, runId: statusTailRunId }));
  active.splice(0);
  publishRunUpdate();
  changeChatIndicators();
  await expect(screen.findByText("Summarize the check")).resolves.toBeVisible();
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
      activeRunIds: active ? [statusTailRunId] : [],
      chatEvents: [
        ...failedHistory(),
        promptEvent({
          id: "recorded-second-input",
          runId: statusTailRunId,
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

function visit() {
  return setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
  });
}

type Origin =
  "slack" | "feishu" | "teams" | "github" | "telegram" | "agentphone" | "lark";

interface Source {
  kind: Origin;
  href?: string;
  name: string;
  action?: string;
  label?: string;
}

async function enterConversation(sources: Source[]) {
  const height = Object.getOwnPropertyDescriptor(
    HTMLElement.prototype,
    "clientHeight",
  )?.get;
  vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(
    function (this: HTMLElement) {
      return Object.hasOwn(this.dataset, "scrollContainer")
        ? 1200
        : Number(height?.call(this) ?? 0);
    },
  );
  const events: MockChatEventInput[] = [];
  for (const [index, source] of sources.entries()) {
    const seqId = index * 3 + 1,
      runId = crypto.randomUUID(),
      text = "Dispatch " + String(index + 1);
    events.push(
      {
        ...promptEvent({ id: crypto.randomUUID(), seqId, runId, text }),
        userMessage: {
          version: 1,
          parts: [
            {
              type: "source",
              kind: source.kind,
              ...(source.href ? { href: source.href } : {}),
            },
            { type: "text", text },
          ],
        },
      },
      completedEvent({ id: crypto.randomUUID(), runId, seqId: seqId + 2 }),
    );
  }
  createChatRunFixtures(context).installRunChat({ chatEvents: events });
  await visit();
}

async function dispatchRow(index: number) {
  const prompt = await screen.findByText("Dispatch " + String(index + 1));
  const row = prompt.closest<HTMLElement>('[data-role="user"]');
  if (!row) {
    throw new Error("Missing dispatch message");
  }
  return row;
}

test("chat-run-usage-localization-001 Each completed dispatch identifies its service and distinguishes chat from message links", async () => {
  const sources = [
    {
      kind: "github",
      name: "GitHub",
      href: "https://github.com/example/local/issues/42",
      label: "Open original issue or pull request in GitHub",
      action: "Open message",
    },
    {
      kind: "telegram",
      name: "Telegram",
      href: "https://t.me/ledger_test",
      label: "Open chat in Telegram",
      action: "Open chat",
    },
    {
      kind: "slack",
      name: "Slack",
      href: "https://local.slack.com/archives/C123/p456",
      label: "Open original message in Slack",
      action: "Open message",
    },
    {
      kind: "teams",
      name: "Microsoft Teams",
      href: "https://teams.microsoft.com/l/chat/19:ledger",
      label: "Open chat in Microsoft Teams",
      action: "Open chat",
    },
    {
      kind: "feishu",
      name: "Feishu",
      href: "https://open.feishu.cn/chat/ledger",
      label: "Open original chat in Feishu",
      action: "Open chat",
    },
    {
      kind: "telegram",
      name: "Telegram",
      href: "https://t.me/ledger_test/7",
      label: "Open original message in Telegram",
      action: "Open message",
    },
    {
      kind: "teams",
      name: "Microsoft Teams",
      href: "https://teams.microsoft.com/l/message/19:ledger/7",
      label: "Open original message in Microsoft Teams",
      action: "Open message",
    },
  ] as const;
  await enterConversation([
    ...sources,
    { kind: "agentphone", name: "iMessage" },
  ]);
  for (const [index, source] of sources.entries()) {
    const row = await dispatchRow(index);
    const link = queryAllByRoleFast("link", row).find((el) => {
      return el.getAttribute("href") === source.href;
    });
    expect(link).toHaveAccessibleName(source.label);
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveTextContent(source.name);
    expect(link).toHaveTextContent(source.action);
  }
  const sms = await dispatchRow(sources.length);
  expect(within(sms).getByText("iMessage")).toBeInTheDocument();
  expect(queryAllByRoleFast("link", sms)).toHaveLength(0);
});

test("chat-run-usage-localization-003 The canonical Lark dispatch links back to its own chat", async () => {
  const source = {
    kind: "lark",
    name: "Lark",
    href: "https://open.larksuite.com/chat/ch_123",
    label: "Open original chat in Lark",
    action: "Open chat",
  } as const;
  await enterConversation([source]);
  const row = await dispatchRow(0);
  const link = queryAllByRoleFast("link", row).find((el) => {
    return el.getAttribute("aria-label") === source.label;
  });
  expect(link).toHaveTextContent("Lark");
  expect(link).toHaveAttribute("href", source.href);
  expect(link).toHaveAttribute("target", "_blank");
});

test("chat-run-usage-localization-005 The current settlement belongs to its run and Slack's breakdown opens independently", async () => {
  const forecast = crypto.randomUUID(),
    delivery = crypto.randomUUID(),
    first = crypto.randomUUID();
  const model = (amount: number) => {
    return creditUsage(amount, [
      {
        kind: "model",
        credits: amount,
        providers: [
          {
            provider: "gpt-5.6-sol",
            displayName: "GPT 5.6 Sol",
            credits: amount,
          },
        ],
      },
    ]);
  };
  const slack = creditUsage(3, [
    {
      kind: "connector",
      credits: 3,
      providers: [{ provider: "slack", credits: 3 }],
    },
  ]);
  createChatRunFixtures(context).installRunChat({
    runUsage: { [forecast]: model(8), [delivery]: slack },
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId: forecast,
        seqId: 1,
        text: "Compute forecast",
      }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId: forecast,
        seqId: 2,
        text: "Forecast complete",
      }),
      completedEvent({ id: crypto.randomUUID(), runId: forecast, seqId: 3 }),
      usageEvent({ id: first, runId: forecast, seqId: 4, usage: model(5) }),
      usageEvent({
        id: crypto.randomUUID(),
        revokesEventId: first,
        runId: forecast,
        seqId: 5,
        usage: model(999),
      }),
      promptEvent({
        id: crypto.randomUUID(),
        runId: delivery,
        seqId: 6,
        text: "Share to Slack",
      }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId: delivery,
        seqId: 7,
        text: "Posted the forecast",
      }),
      completedEvent({ id: crypto.randomUUID(), runId: delivery, seqId: 8 }),
      usageEvent({
        id: crypto.randomUUID(),
        runId: delivery,
        seqId: 9,
        usage: slack,
      }),
    ],
  });
  await visit();
  const firstAnswer = await screen.findByText("Forecast complete"),
    secondAnswer = await screen.findByText("Posted the forecast");
  const forecastGroup = firstAnswer.closest<HTMLElement>(
    '[data-role="assistant"]',
  );
  const deliveryGroup = secondAnswer.closest<HTMLElement>(
    '[data-role="assistant"]',
  );
  if (!forecastGroup || !deliveryGroup) {
    throw new Error("Missing conversation turn");
  }
  await expect(action("Credit usage 8", forecastGroup)).resolves.toBeEnabled();
  const later = await action("Credit usage 3", deliveryGroup);
  expect(findAction("Credit usage 5")).toBeUndefined();
  expect(findAction("Credit usage 999")).toBeUndefined();
  click(later);
  const detail = await screen.findByText("Slack");
  expect(detail.nextElementSibling).toHaveTextContent(/^3$/u);
  expect(screen.queryByText("GPT 5.6 Sol")).toBeNull();
});
