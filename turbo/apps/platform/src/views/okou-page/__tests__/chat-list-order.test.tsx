import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { menuItemByText, openThreadMenu } from "./sidebar-test-helpers.tsx";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  click,
  setupPage,
  startPage,
  fill,
} from "../../../__tests__/page-helper.ts";
import {
  mockChatThreadSnapshotResponse,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  cachedChatListAtRefreshThreshold,
  cachedChatListEvents,
  chatListEvent,
  chatListThread,
  installChatListStream,
  installActiveChatBoundaries,
  installChatListRunModels,
  sidebarThreadTitles,
  sidebarThreadLinks,
} from "./chat-list-test-helpers.ts";
import {
  queryComposerModelTrigger,
  composerModelTrigger,
} from "./chat-composer-test-helpers.ts";
import {
  type ChatThreadEvent,
  type ChatThreadSnapshotProjection,
  chatEventsContract,
  chatThreadByIdContract,
  chatThreadMuteContract,
  chatThreadsContract,
  chatThreadDraftContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  openModelPanel,
  findModelOption,
  closeModelPanel,
} from "./chat-model-panel-test-helpers.ts";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import userEvent from "@testing-library/user-event";
import {
  createChatRunFixtures,
  findEnabledButton,
  sendText,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();

test("A remote draft moves its sidebar mark without reordering unopened chats", async () => {
  const older = chatListThread(1, "Earlier");
  const newer = chatListThread(2, "Latest", { hasDraft: true });
  const stream = installChatListStream(context, {
    caseId: 859,
    snapshot: [newer, older],
  });
  await setupPage({ context, path: "/" });
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).toHaveAccessibleName(/Latest.*Draft/);
  });
  stream.setEvents([
    chatListEvent(859, 2, "sort_touched", newer.id, { hasDraft: false }),
    chatListEvent(859, 3, "sort_touched", older.id, { hasDraft: true }),
  ]);
  context.mocks.ably.trigger("threadListChanged");
  await waitFor(() => {
    const [first, second] = sidebarThreadLinks();
    expect(second).toHaveAccessibleName(/Earlier.*Draft/);
    expect(first).not.toHaveAccessibleName(/Draft/);
    expect(sidebarThreadTitles()).toStrictEqual(["Latest", "Earlier"]);
  });
});

test("A member can replay early configuration after leaving the retired agent URL", async () => {
  const record = chatListThread(8, "Prepared conversation", {
    selectedModel: "deepseek-v4-flash",
  });
  installChatListRunModels(context);
  installActiveChatBoundaries(context, {
    metadata: record,
  });
  installChatListStream(context, {
    caseId: 286,
    snapshot: [],
    events: [
      chatListEvent(286, 2, "model_selection_updated", record.id, {
        selectedModel: "gpt-5.6-sol",
      }),
      chatListEvent(286, 3, "service_tier_updated", record.id, {
        serviceTier: "priority",
      }),
      chatListEvent(286, 4, "created", record.id, {
        title: record.title,
        selectedModel: record.selectedModel,
        createdAt: record.createdAt,
      }),
    ],
  });
  await setupPage({
    context,
    path: "/agents/c7000000-0000-4000-a000-000000000001/chat",
  });
  const browse = await findFastControl("link", "Browse workflows");
  expect(browse).toHaveAttribute("href", "/workflows");
  expect(screen.queryByText(record.title!)).toBeNull();
  click(
    await findFastControl("link", "Back to home", screen.getByRole("main")),
  );
  const sidebar = within(await screen.findByTestId("chat-list-column"));
  click(await sidebar.findByText("Prepared conversation"));
  await waitFor(() => {
    expect(location.pathname).toBe(`/chats/${record.id}`);
    expect(
      queryComposerModelTrigger("GPT 5.6 Sol, Max, Fast"),
    ).toBeInTheDocument();
  });
});

test("chat-list-configuration-003 applies tier and model changes without moving the configured chat", async () => {
  const configured = chatListThread(5, "Configured conversation", {
    selectedModel: "gpt-5.6-sol",
  });
  const recent = chatListThread(22, "Newer conversation");
  const remote = context.mocks.deferred<void>();
  const records = [configured, recent];
  installChatListRunModels(context);
  installActiveChatBoundaries(context, {
    metadata: configured,
  });
  const priority = chatListEvent(
    287,
    2,
    "service_tier_updated",
    configured.id,
    { serviceTier: "priority" },
  );
  const modelUpdate = chatListEvent(
    287,
    3,
    "model_selection_updated",
    configured.id,
    { selectedModel: "gpt-6-sol" },
  );
  const stream = installChatListStream(context, {
    caseId: 287,
    snapshot: records,
    remoteGate: remote.promise,
    events: [priority],
  });
  const page = await startPage({
    context,
    path: `/chats/${configured.id}`,
    cachedChatThreadEvents: cachedChatListEvents(287, records),
  });
  await page.content;
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual([
      recent.title,
      configured.title,
    ]);
    expect(queryComposerModelTrigger("GPT 5.6 Sol")).toBeInTheDocument();
  });
  expect(
    queryComposerModelTrigger("GPT 5.6 Sol, Max, Fast"),
  ).not.toBeInTheDocument();
  remote.resolve();
  await waitFor(() => {
    expect(
      queryComposerModelTrigger("GPT 5.6 Sol, Max, Fast"),
    ).toBeInTheDocument();
  });
  stream.setEvents([priority, modelUpdate]);
  context.mocks.ably.trigger("threadListChanged");
  await waitFor(() => {
    expect(
      queryComposerModelTrigger("GPT 6 Sol, Max, Fast"),
    ).toBeInTheDocument();
  });
  expect(sidebarThreadTitles()).toStrictEqual([recent.title, configured.title]);
});

async function openCachedList(
  caseId: number,
  threads: ChatThreadSnapshotProjection[],
) {
  const remote = context.mocks.deferred<void>();
  const stream = installChatListStream(context, {
    caseId,
    snapshot: threads,
    remoteGate: remote.promise,
  });
  const page = await startPage({
    context,
    path: "/",
    cachedChatThreadEvents: cachedChatListEvents(caseId, threads),
  });
  await page.content;
  const list = within(await screen.findByTestId("chat-list-column"));
  return {
    list,
    deliver(events: ChatThreadEvent[]) {
      stream.setEvents(events);
      remote.resolve();
    },
  };
}

test("chat-list-event-order-001 replaces the removed conversation with the newly created chat destination", async () => {
  const old = chatListThread(9, "Old conversation");
  const current = chatListThread(12, "Current conversation");
  const { list, deliver } = await openCachedList(283, [old]);
  await list.findByText("Old conversation");
  deliver([
    chatListEvent(283, 2, "renamed", old.id, { title: "Closing" }),
    chatListEvent(283, 3, "sort_touched", old.id),
    chatListEvent(283, 4, "created", current.id, { title: current.title }),
    chatListEvent(283, 5, "deleted", old.id),
  ]);
  await list.findByText("Current conversation");
  expect(sidebarThreadTitles()).toStrictEqual(["Current conversation"]);
  expect(sidebarThreadLinks()[0]).toHaveAttribute(
    "href",
    `/chats/${current.id}`,
  );
});

test("chat-list-event-order-002 promotes the oldest chat ahead of the two newer regular chats", async () => {
  const old = chatListThread(1, "Oldest conversation");
  const middle = chatListThread(4, "Middle conversation");
  const recent = chatListThread(7, "Newest conversation");
  const { list, deliver } = await openCachedList(284, [middle, old, recent]);
  await list.findByText("Newest conversation");
  expect(sidebarThreadTitles()).toStrictEqual([
    recent.title,
    middle.title,
    old.title,
  ]);
  deliver([chatListEvent(284, 2, "pinned", old.id)]);
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual([
      old.title,
      recent.title,
      middle.title,
    ]);
  });
});

test("chat-list-event-order-003 retains pin-time ordering when activity reorders regular chats", async () => {
  const first = chatListThread(1, "First pin", {
    pinnedAt: "2026-08-01T00:50:00.000Z",
  });
  const second = chatListThread(2, "Second pin", {
    pinnedAt: "2026-08-01T00:51:00.000Z",
  });
  const tied = chatListThread(3, "Tied pin", { pinnedAt: second.pinnedAt });
  const older = chatListThread(4, "Older regular chat");
  const newer = chatListThread(5, "Newer regular chat");
  const { list, deliver } = await openCachedList(285, [
    older,
    second,
    newer,
    tied,
    first,
  ]);
  const pinned = [tied.title, second.title, first.title];
  await list.findByText("Tied pin");
  expect(sidebarThreadTitles()).toStrictEqual([
    ...pinned,
    newer.title,
    older.title,
  ]);
  deliver([
    chatListEvent(285, 2, "sort_touched", second.id),
    chatListEvent(285, 3, "sort_touched", first.id),
    chatListEvent(285, 4, "sort_touched", older.id),
    chatListEvent(285, 5, "renamed", newer.id, {
      title: "Updated regular chat",
    }),
  ]);
  await list.findByText("Updated regular chat");
  expect(sidebarThreadTitles()).toStrictEqual([
    ...pinned,
    older.title,
    "Updated regular chat",
  ]);
});

const savedDraft = "Continue the saved shipment review";
function offerServerDraft() {
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftAttachments: null,
      draftUserMessage: {
        version: 1,
        parts: [{ type: "text", text: savedDraft }],
      },
    });
  });
}

test("chat-list-optimistic-007 restores actions and the confirmed title even without a list notification", async () => {
  const submitted = context.mocks.deferred<string>();
  const confirm = context.mocks.deferred<void>();
  const createAccepted = context.mocks.deferred<void>();
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
    onSendRequest: () => {
      return createAccepted.resolve();
    },
  });
  installChatListRunModels(context);
  const stream = installChatListStream(context, { caseId: 292, snapshot: [] });
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    if (!body.clientThreadId || !body.eventId) {
      throw new Error("Missing client identity on create");
    }
    submitted.resolve(body.clientThreadId);
    await confirm.promise;
    stream.setEvents([
      chatListEvent(292, 2, "created", body.clientThreadId, {
        id: body.eventId,
        title: "Confirmed conversation",
        selectedModel: body.model ?? null,
      }),
    ]);
    return respond(201, {
      id: body.clientThreadId,
      title: null,
      createdAt: "2026-09-19T10:00:00Z",
      selectedModel: body.model ?? "claude-sonnet-5",
      serviceTier: null,
    });
  });

  offerServerDraft();
  await setupPage({ context, path: "/" });
  await composerModelTrigger("Claude Sonnet 5");
  await fill(
    await screen.findByRole("textbox", { name: "Message" }),
    "Start the local conversation.",
  );
  click(await findEnabledButton("Send"));
  const threadId = await submitted.promise;
  const list = within(await screen.findByTestId("chat-list-column"));
  try {
    await waitFor(() => {
      return expect(sidebarThreadTitles()).toStrictEqual(["New chat"]);
    });
    const composer = screen.getByRole("textbox", { name: "Message" });
    expect(composer).not.toHaveTextContent(savedDraft);
    expect(sidebarThreadLinks()[0]).toHaveAttribute(
      "href",
      `/chats/${threadId}`,
    );
    openThreadMenu("New chat");
    await waitFor(() => {
      for (const action of [
        "Pin",
        "Mark unread",
        "Mute",
        "Archive",
        "Fork",
        "Rename",
        "Move to Project",
        "Delete",
      ]) {
        expect(menuItemByText(action)).toHaveAttribute("aria-disabled", "true");
      }
    });
  } finally {
    confirm.resolve();
  }
  await createAccepted.promise;
  await list.findByText("Confirmed conversation");
  expect(menuItemByText("Delete")).not.toHaveAttribute("aria-disabled", "true");
  expect(sidebarThreadTitles()).toStrictEqual(["Confirmed conversation"]);
  expect(sidebarThreadLinks()[0]).toHaveAttribute("href", `/chats/${threadId}`);
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await expect(composerModelTrigger("Claude Sonnet 5")).resolves.toBeEnabled();
});

function installEarlyChatCreation() {
  const created = context.mocks.deferred<ChatThreadEvent>();
  const finishCreate = context.mocks.deferred<void>();
  const peer = chatListThread(1, "Other chat");
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
  });
  installChatListRunModels(context);
  const stream = installChatListStream(context, {
    caseId: 294,
    snapshot: [peer],
  });
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    const { clientThreadId: id, eventId } = body;
    if (!id || !eventId) {
      throw new Error("Expected a client thread and event ID");
    }
    const title = "Early confirmation";
    const createdAt = "2026-08-01T02:00:00Z";
    created.resolve(
      chatListEvent(294, 2, "created", id, { id: eventId, title, createdAt }),
    );
    await finishCreate.promise;
    return respond(201, {
      id,
      createdAt,
      title,
      selectedModel: body.model ?? null,
      serviceTier: null,
    });
  });
  return { created, finishCreate, stream };
}

test("A failed draft clear keeps actions pending until chat creation finishes", async () => {
  const { created, finishCreate, stream } = installEarlyChatCreation();
  const sent: string[] = [];
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    if (body.draftUserMessage) {
      return respond(204);
    }
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Cannot clear draft" },
    });
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.push(body.threadId!);
    return respond(201, { threadId: body.threadId! });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: false },
  });
  try {
    await sendText("First message");
    stream.setEvents([await created.promise]);
    context.mocks.ably.trigger("threadListChanged");
    const list = within(await screen.findByTestId("chat-list-column"));
    await list.findByText("Early confirmation");
    await screen.findByText("Cannot clear draft");
    await fill(await screen.findByRole("textbox", { name: "Message" }), "Next");
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    openThreadMenu("Early confirmation");
    expect(menuItemByText("Delete")).toHaveAttribute("aria-disabled", "true");
  } finally {
    finishCreate.resolve();
  }
  await waitFor(() => {
    expect(menuItemByText("Delete")).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
  });
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  const retry = await findEnabledButton("Retry sending message");
  expect(sent).toStrictEqual([]);
  click(retry);
  const { chatThreadId } = await created.promise;
  await waitFor(() => {
    expect(sent).toStrictEqual([chatThreadId]);
  });
  expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
    "Next",
  );
});

test("An early list confirmation cannot enable actions during creation, first send or retry", async () => {
  const { created, finishCreate, stream } = installEarlyChatCreation();
  const sending = context.mocks.deferred<void>();
  const failSend = context.mocks.deferred<void>();
  const retrying = context.mocks.deferred<void>();
  const finishRetry = context.mocks.deferred<void>();
  context.mocks.api(chatThreadMuteContract.mute, ({ respond }) => {
    return respond(204);
  });
  context.mocks.api(chatThreadMuteContract.unmute, ({ respond }) => {
    return respond(204);
  });
  context.mocks.api(chatEventsContract.send, async ({ respond }) => {
    if (!sending.settled()) {
      sending.resolve();
      await failSend.promise;
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
      });
    }
    retrying.resolve();
    await finishRetry.promise;
    return respond(201, { threadId: (await created.promise).chatThreadId });
  });
  await setupPage({ context, path: "/" });
  await composerModelTrigger("Claude Sonnet 5");
  await fill(
    await screen.findByRole("textbox", { name: "Message" }),
    "First message",
  );
  click(await findEnabledButton("Send"));
  try {
    const event = await created.promise;
    stream.setEvents([event]);
    context.mocks.ably.trigger("threadListChanged");
    const list = within(await screen.findByTestId("chat-list-column"));
    await list.findByText("Early confirmation");
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Next message");
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    openThreadMenu("Early confirmation");
    await waitFor(() => {
      expect(menuItemByText("Delete")).toHaveAttribute("aria-disabled", "true");
    });
    finishCreate.resolve();
    await sending.promise;
    expect(menuItemByText("Archive")).toHaveAttribute("aria-disabled", "true");
    await userEvent.setup({ delay: null }).keyboard("{Escape}");
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    for (const key of ["D", "X"]) {
      fireEvent.keyDown(document, {
        key,
        code: "Key" + key,
        ctrlKey: true,
        shiftKey: true,
      });
    }
    openThreadMenu("Other chat");
    expect(menuItemByText("Delete")).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
    await userEvent.setup({ delay: null }).keyboard("{Escape}");
    failSend.resolve();
    const retry = await findEnabledButton("Retry sending message");
    await findEnabledButton("Send");
    openThreadMenu("Early confirmation");
    expect(menuItemByText("Pin")).not.toHaveAttribute("aria-disabled", "true");
    expect(menuItemByText("Delete")).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
    click(menuItemByText("Mute"));
    const undo = await findFastControl("button", "Undo");
    click(retry);
    await retrying.promise;
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    click(undo);
    openThreadMenu("Early confirmation");
    expect(menuItemByText("Unmute")).toHaveAttribute("aria-disabled", "true");
    expect(menuItemByText("Delete")).toHaveAttribute("aria-disabled", "true");
  } finally {
    for (const gate of [finishCreate, failSend, finishRetry]) {
      if (!gate.settled()) {
        gate.resolve();
      }
    }
  }
  await waitFor(() => {
    expect(menuItemByText("Delete")).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
  });
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await findEnabledButton("Send");
  expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
    "Next message",
  );
});

function installConfirmedChatCreation() {
  createChatRunFixtures(context).installRunChat({
    onThreadCreate: ({ clientThreadId, eventId }) => {
      if (!clientThreadId || !eventId) {
        throw new Error("Missing chat creation identity");
      }
      stream.setEvents([
        chatListEvent(295, 2, "created", clientThreadId, {
          id: eventId,
          title: "Delivery interrupted",
        }),
      ]);
    },
  });
  const stream = installChatListStream(context, { caseId: 295, snapshot: [] });
}

test("A failed follow-up waits for the first message retry in the same chat", async () => {
  const retrying = context.mocks.deferred<void>();
  const finish = context.mocks.deferred<void>();
  const inputs: unknown[] = [];
  installConfirmedChatCreation();
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    inputs.push(body);
    if (inputs.length <= 2) {
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
      });
    }
    if (inputs.length === 3) {
      retrying.resolve();
      await finish.promise;
    }
    return respond(201, { threadId: body.threadId! });
  });
  await setupPage({ context, path: "/" });
  const label = "Retry sending message";
  await sendText("First message");
  const first = await findEnabledButton(label);
  await sendText("Follow-up");
  const followUp = await screen.findByText("Follow-up");
  const row = followUp.closest('[data-role="user"]')!;
  const next = await findEnabledButton(label, row);
  try {
    click(first);
    await retrying.promise;
    expect(inputs[2]).toStrictEqual(inputs[0]);
    expect(next).toBeDisabled();
  } finally {
    finish.resolve();
  }
  click(await findEnabledButton(label));
  await waitFor(() => {
    expect(inputs[3]).toStrictEqual(inputs[1]);
  });
});

test("A failed first input stays retryable after a rejected deletion", async () => {
  const deleting = context.mocks.deferred<void>();
  const finishDelete = context.mocks.deferred<void>();
  const inputs: unknown[] = [];
  installConfirmedChatCreation();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    inputs.push(body);
    if (inputs.length > 1) {
      return respond(201, { threadId: body.threadId! });
    }
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
    });
  });
  context.mocks.api(chatThreadByIdContract.delete, async ({ respond }) => {
    deleting.resolve();
    await finishDelete.promise;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Chat thread not found" },
    });
  });
  await setupPage({ context, path: "/" });
  await sendText("Keep this message");
  const retry = await findEnabledButton("Retry sending message");
  const list = within(await screen.findByTestId("chat-list-column"));
  await list.findByText("Delivery interrupted");
  openThreadMenu("Delivery interrupted");
  click(menuItemByText("Delete"));
  const dialog = await screen.findByRole("dialog", { name: "Delete chat?" });
  try {
    click(await findFastControl("button", "Delete", dialog));
    await deleting.promise;
    await waitFor(() => {
      expect(retry).toBeDisabled();
    });
    click(retry);
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, "Keep this draft");
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    await userEvent.setup({ delay: null }).keyboard("{Enter}");
  } finally {
    finishDelete.resolve();
  }
  await screen.findByText("Chat thread not found");
  await findEnabledButton("Send");
  expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
    "Keep this draft",
  );
  expect(inputs).toHaveLength(1);
  click(await findEnabledButton("Retry sending message"));
  await waitFor(() => {
    expect(inputs).toHaveLength(2);
  });
  expect(inputs[1]).toStrictEqual(inputs[0]);
  expect(screen.getAllByText("Keep this message")).toHaveLength(1);
});

async function createChatAcrossSnapshot(
  state: "visible" | "deleted" | "deleted-after-read",
) {
  const peer = chatListThread(1, "Other chat");
  const created = context.mocks.deferred<ChatThreadEvent>();
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
    onThreadCreate: ({ clientThreadId, eventId }) => {
      if (!clientThreadId || !eventId) {
        throw new Error("Missing client identity on create");
      }
      created.resolve(
        chatListEvent(293, 102, "created", clientThreadId, {
          id: eventId,
          title: "New chat",
          createdAt: "2026-08-01T02:00:00Z",
        }),
      );
    },
  });
  installChatListRunModels(context);
  const stream = installChatListStream(context, {
    caseId: 293,
    snapshot: [peer],
  });
  const renamed = chatListEvent(293, 104, "renamed", peer.id, {
    title: "Updated peer",
    createdAt: "2026-08-01T02:01:00Z",
  });
  context.mocks.api(chatThreadsContract.snapshot, async ({ respond }) => {
    const event = await created.promise;
    // A concurrent deletion can commit after the events page but before
    // publication of the replacement snapshot.
    const latest =
      state === "deleted-after-read"
        ? chatListEvent(293, 105, "deleted", event.chatThreadId, {
            createdAt: "2026-08-01T02:02:00Z",
          })
        : renamed;
    const chatThreads = [{ ...peer, title: renamed.title }];
    if (state === "visible") {
      chatThreads.push(
        chatListThread(2, "New chat", { id: event.chatThreadId }),
      );
    }
    return respond(
      200,
      mockChatThreadSnapshotResponse(context, {
        chatThreads,
        latestEventId: latest.id,
        latestSeqId: latest.seqId,
      }),
    );
  });
  await setupPage({
    context,
    path: "/",
    cachedChatThreadEvents: cachedChatListAtRefreshThreshold(293, peer),
  });
  await composerModelTrigger("Claude Sonnet 5");
  await fill(
    await screen.findByRole("textbox", { name: "Message" }),
    "Start a chat",
  );
  click(await findEnabledButton("Send"));
  const event = await created.promise;
  const events = [event];
  if (state === "deleted") {
    events.push(
      chatListEvent(293, 103, "deleted", event.chatThreadId, {
        createdAt: "2026-08-01T02:00:30Z",
      }),
    );
  }
  stream.setEvents([...events, renamed]);
  context.mocks.ably.trigger("threadListChanged");
  await screen.findByText("Updated peer");
}

test("A new chat stays deletable when a newer snapshot covers its creation and a peer rename", async () => {
  await createChatAcrossSnapshot("visible");
  openThreadMenu("New chat");
  await waitFor(() => {
    expect(menuItemByText("Delete")).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
  });
});

test.each(["deleted", "deleted-after-read"] as const)(
  "A new chat stays out of the sidebar when the snapshot covers its removal (%s)",
  async (state) => {
    await createChatAcrossSnapshot(state);
    expect(sidebarThreadTitles()).toStrictEqual(["Updated peer"]);
  },
);

test("The pending conversation plays its inline QuickTime recording before its artifact catalog exists", async () => {
  const movie = {
    id: crypto.randomUUID(),
    filename: "recording.mov",
    contentType: "video/quicktime",
    size: 5,
    url: "https://files.example.org/review/recording.mov",
  };
  context.mocks.upload.success(movie);
  const receipt = context.mocks.deferred<string>(),
    release = context.mocks.deferred<void>();
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
  });
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    return query.file_id === movie.id
      ? respond(200, {
          url: movie.url,
          downloadUrl: movie.url,
          expiresAt: "2099-01-01T00:00:00Z",
          publicUrl: movie.url,
        })
      : respond(404, {
          error: { code: "FILE_NOT_FOUND", message: "Missing file" },
        });
  });
  installChatListRunModels(context);
  installChatListStream(context, { caseId: 901, snapshot: [] });
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    const id = body.clientThreadId!;
    receipt.resolve(id);
    await release.promise;
    return respond(201, {
      id,
      title: null,
      createdAt: "2026-11-23T00:00:00Z",
      selectedModel: body.model ?? "claude-sonnet-5",
      serviceTier: null,
    });
  });
  await setupPage({ context, path: "/" });
  await composerModelTrigger("Claude Sonnet 5");
  await fill(
    await screen.findByRole("textbox", { name: "Message" }),
    "Review the recorded clip.",
  );
  await userEvent
    .setup({ delay: null })
    .upload(
      await screen.findByLabelText("Attach", { selector: "input" }),
      new File(["movie"], movie.filename, { type: movie.contentType }),
    );
  await findEnabledButton("Remove recording.mov");
  click(await findEnabledButton("Send"));
  const id = await receipt.promise;
  await waitFor(() => {
    return expect(sidebarThreadLinks()[0]).toHaveAttribute(
      "href",
      "/chats/" + id,
    );
  });
  await screen.findByText("Review the recorded clip.");
  await waitFor(() => {
    return expect(document.querySelector("video")?.getAttribute("src")).toBe(
      movie.url + "#t=0.001",
    );
  });
});

test("The confirmed conversation restores the shipment draft supplied by the same draft endpoint", async () => {
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
  });
  offerServerDraft();
  await setupPage({ context, path: RUN_PATH });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  await waitFor(() => {
    return expect(editor).toHaveTextContent(savedDraft);
  });
});

test.each([
  ["chat-list-optimistic-001", false, "Start the local conversation."],
  ["chat-list-optimistic-005", true, "Review the winter shipment"],
] as const)(
  "%s the pending conversation keeps the requested destination and model",
  async (_case, changeModel, prompt) => {
    const creation = context.mocks.deferred<{
      id: string;
      model: string | null | undefined;
    }>();
    const acknowledge = context.mocks.deferred<void>();
    const initialModel = changeModel ? "gpt-5.6-luna" : "claude-sonnet-5";
    createChatRunFixtures(context).installRunChat({
      selectedModel: initialModel,
    });
    accountModels(context, ["gpt-5.6-luna", "claude-sonnet-5"], initialModel);
    installChatListStream(context, { caseId: 475, snapshot: [] });
    offerServerDraft();
    context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
      const id = body.clientThreadId;
      if (!id) {
        throw new Error("Expected the new conversation's ID");
      }
      creation.resolve({ id, model: body.model });
      await acknowledge.promise;
      return respond(201, {
        id,
        selectedModel: body.model ?? null,
        serviceTier: null,
        createdAt: "2026-11-24T00:00:00Z",
        title: null,
      });
    });
    await setupPage({ context, path: "/" });
    if (changeModel) {
      const models = await openModelPanel("GPT 5.6 Luna");
      click(await findModelOption("Claude Sonnet 5", models));
      await composerModelTrigger("Claude Sonnet 5");
      await closeModelPanel();
    }
    const editor = await screen.findByRole("textbox", { name: "Message" });
    await fill(editor, prompt);
    expect(editor).toHaveTextContent(prompt);
    click(await findEnabledButton("Send"));
    const { id, model } = await creation.promise;
    expect(model).toBe("claude-sonnet-5");
    await waitFor(() => {
      expect(sidebarThreadTitles()).toStrictEqual(["New chat"]);
      expect(sidebarThreadLinks()[0]).toHaveAttribute("href", "/chats/" + id);
    });
    await screen.findByText(prompt);
    const picker = await composerModelTrigger("Claude Sonnet 5");
    expect(picker).toBeVisible();
    expect(picker).toBeDisabled();
    expect(
      screen.getByRole("textbox", { name: "Message" }),
    ).not.toHaveTextContent(savedDraft);
  },
);
