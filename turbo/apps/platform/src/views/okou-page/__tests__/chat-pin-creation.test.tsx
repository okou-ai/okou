import {
  chatThreadsContract,
  chatThreadPinContract,
  chatThreadUnpinContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  chatListEvent,
  chatListThread,
  installActiveChatBoundaries,
  installChatListRunModels,
  installChatListStream,
  sidebarThreadLinks,
} from "./chat-list-test-helpers.ts";
import {
  createChatRunFixtures,
  findEnabledButton,
} from "./chat-run-test-fixtures.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";

const context = testContext();

function togglePin() {
  fireEvent.keyDown(document, {
    key: "D",
    code: "KeyD",
    ctrlKey: true,
    shiftKey: true,
  });
}

async function startChat(realtime: boolean) {
  const creating = context.mocks.deferred<string>();
  const create = context.mocks.deferred<boolean>();
  const sent = context.mocks.deferred<void>();
  const writes: string[] = [];
  let retry = false;
  createChatRunFixtures(context).installRunChat({
    selectedModel: "claude-sonnet-5",
    onSendRequest: () => {
      sent.resolve();
    },
  });
  installChatListRunModels(context);
  installChatListStream(context, { caseId: 937, snapshot: [] });
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    const id = body.clientThreadId!;
    if (!retry) {
      creating.resolve(id);
    }
    if (!retry && !(await create.promise)) {
      retry = true;
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Creation failed" },
      });
    }
    writes.push("created");
    return respond(201, {
      id,
      title: null,
      createdAt: "2026-09-19T10:00:00Z",
      selectedModel: body.model ?? "claude-sonnet-5",
      serviceTier: null,
    });
  });
  context.mocks.api(chatThreadPinContract.pin, ({ params, respond }) => {
    writes.push("pin " + params.id);
    return respond(204);
  });
  context.mocks.api(chatThreadUnpinContract.unpin, ({ params, respond }) => {
    writes.push("unpin " + params.id);
    return respond(204);
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: realtime },
  });
  await fill(await findComposerEditor(), "Review the shipment");
  click(await findEnabledButton("Send"));
  const id = await creating.promise;
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + id);
    expect(sidebarThreadLinks()[0]).toHaveAttribute("href", "/chats/" + id);
  });
  return { id, writes, create, sent };
}

test.each([false, true])(
  "pinning during creation waits for the new chat with realtime drafts %s",
  async (realtime) => {
    const { id, writes, create } = await startChat(realtime);
    try {
      togglePin();
      await waitFor(() => {
        expect(sidebarThreadLinks()[0]).toHaveAccessibleName(/Pinned/);
      });
      expect(writes).toStrictEqual([]);
    } finally {
      create.resolve(true);
    }
    await waitFor(() => {
      expect(writes).toStrictEqual(["created", "pin " + id]);
    });
  },
);

test.each([false, true])(
  "only the last toggle before creation is applied (pinned %s)",
  async (pinned) => {
    const { id, writes, create, sent } = await startChat(false);
    try {
      togglePin();
      await waitFor(() => {
        expect(sidebarThreadLinks()[0]).toHaveAccessibleName(/Pinned/);
      });
      togglePin();
      await waitFor(() => {
        expect(sidebarThreadLinks()[0]).not.toHaveAccessibleName(/Pinned/);
      });
      if (pinned) {
        togglePin();
      }
      await waitFor(() => {
        expect(sidebarThreadLinks()[0]).toHaveAccessibleName(
          pinned ? /Pinned/ : "New chat",
        );
      });
      expect(writes).toStrictEqual([]);
    } finally {
      create.resolve(true);
    }
    await sent.promise;
    await waitFor(() => {
      expect(writes).toStrictEqual(
        pinned ? ["created", "pin " + id] : ["created"],
      );
    });
  },
);

test("a failed creation releases the pending pin and keeps the message retryable", async () => {
  const { writes, create, sent } = await startChat(false);
  togglePin();
  create.resolve(false);
  const retry = await findEnabledButton("Retry sending message");
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).not.toHaveAccessibleName(/Pinned/);
  });
  expect(writes).toStrictEqual([]);
  click(retry);
  await sent.promise;
  expect(writes).toStrictEqual(["created"]);
});

test.each([true, false])(
  "a missing chat refreshes the list after a pin shortcut (initially pinned %s)",
  async (pinned) => {
    const chat = chatListThread(1, "Archived invoices", {
      pinnedAt: pinned ? "2026-09-19T10:00:00Z" : null,
    });
    installActiveChatBoundaries(context, { metadata: chat });
    const stream = installChatListStream(context, {
      caseId: 938,
      snapshot: [chat],
    });
    const missing = {
      error: { code: "NOT_FOUND", message: "Chat thread not found" },
    };
    context.mocks.api(chatThreadPinContract.pin, ({ respond }) => {
      return respond(404, missing);
    });
    context.mocks.api(chatThreadUnpinContract.unpin, ({ respond }) => {
      return respond(404, missing);
    });
    await setupPage({ context, path: "/chats/" + chat.id });
    await waitFor(() => {
      expect(sidebarThreadLinks()[0]).toHaveTextContent("Archived invoices");
    });
    stream.setEvents([chatListEvent(938, 2, "deleted", chat.id)]);
    togglePin();
    await waitFor(() => {
      expect(sidebarThreadLinks()).toHaveLength(0);
    });
    const heading = await screen.findByRole("heading", {
      name: missing.error.message,
    });
    expect(screen.getAllByText(missing.error.message)).toStrictEqual([heading]);
  },
);

test("a 404 rolls the pin back even before a deletion reaches the list", async () => {
  const chat = chatListThread(1, "Invoices");
  installActiveChatBoundaries(context, { metadata: chat });
  installChatListStream(context, { caseId: 939, snapshot: [chat] });
  const release = context.mocks.deferred<void>();
  const pins: string[] = [];
  context.mocks.api(chatThreadPinContract.pin, async ({ params, respond }) => {
    pins.push(params.id);
    if (pins.length === 1) {
      await release.promise;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    }
    return respond(204);
  });
  await setupPage({ context, path: "/chats/" + chat.id });
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).toHaveTextContent("Invoices");
  });
  try {
    togglePin();
    await waitFor(() => {
      expect(sidebarThreadLinks()[0]).toHaveAccessibleName(/Pinned/);
    });
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).not.toHaveAccessibleName(/Pinned/);
  });
  expect(screen.queryByText("Chat thread not found")).toBeNull();
  togglePin();
  await waitFor(() => {
    expect(pins).toStrictEqual([chat.id, chat.id]);
    expect(sidebarThreadLinks()[0]).toHaveAccessibleName(/Pinned/);
  });
});
