import {
  chatThreadMarkReadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";

const context = testContext();
const title = "Release plan";
function releaseThread() {
  return { ...chatListThread(18, title), id: RUN_THREAD_ID };
}
const finished = "2026-08-11T18:00:00.000Z";

function unreadAt(at: string) {
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: { [RUN_THREAD_ID]: "unread" },
      unreadAt: { [RUN_THREAD_ID]: at },
    });
  });
}

function observeRead() {
  const read = context.mocks.deferred<string | undefined>();
  context.mocks.api(
    chatThreadMarkReadContract.markRead,
    ({ query, respond }) => {
      read.resolve(query.throughEventId);
      return respond(200, { lastReadAt: finished });
    },
  );
  return read;
}

async function leaveChat() {
  click(await findFastControl("link", /^New chat/));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
}

test.each(["window", "document"])(
  "a reply received with the Mac %s hidden is read on return",
  async (hidden) => {
    const mac = desktop();
    const page = context.mocks.browser.visibilityState("visible");
    mockNow(new Date(finished), context.signal);
    const runId = crypto.randomUUID();
    const thread = releaseThread();
    const chat = mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      threadTitle: title,
      activeRunIds: [runId],
      chatEvents: [
        {
          role: "user",
          content: "Check the release",
          runId,
          createdAt: thread.createdAt,
        },
      ],
    });
    chat.setThreadList([thread]);
    unreadAt(finished);
    const read = observeRead();
    await setupPage({ context, path: RUN_PATH });
    await screen.findByText("Check the release", {
      selector: "[data-role=user] *",
    });
    if (hidden === "window") {
      mac.setWindowVisible(false);
    } else {
      page.changeTo("hidden");
    }
    chat.completeRun("Ready to ship");
    await screen.findByText("Ready to ship");
    expect(read.settled()).toBeFalsy();
    if (hidden === "window") {
      mac.setWindowVisible(true);
    } else {
      page.changeTo("visible");
    }
    await expect(read.promise).resolves.toBeDefined();
    await leaveChat();
    await waitFor(() => {
      expect(threadLinkByTitle(title)).toHaveAccessibleName(title);
    });
  },
);

function hiddenChat() {
  const mac = desktop();
  mac.setWindowVisible(false);
  context.mocks.browser.visibilityState("visible");
  const runId = crypto.randomUUID();
  const id = crypto.randomUUID();
  const chat = mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    threadTitle: title,
    chatEvents: [
      assistantEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Plan attached",
      }),
      completedEvent({ id, runId, seqId: 2, createdAt: finished }),
    ],
  });
  chat.setThreadList([releaseThread()]);
  return { mac, id };
}

test("reopening a hidden Mac chat acknowledges only the displayed completion when the server is ahead", async () => {
  const { mac, id } = hiddenChat();
  const newer = "2026-08-11T18:01:00.000Z";
  unreadAt(newer);
  const read = observeRead();
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Plan attached");
  expect(read.settled()).toBeFalsy();
  mac.setWindowVisible(true);
  await expect(read.promise).resolves.toBe(id);
  await leaveChat();
  await waitFor(() => {
    expect(threadLinkByTitle(title)).toHaveAccessibleName(
      "Release plan Unread",
    );
  });
});

test("leaving a hidden Mac chat retires its deferred read", async () => {
  const { mac } = hiddenChat();
  unreadAt(finished);
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Plan attached");
  await leaveChat();
  mac.setWindowVisible(true);
  await waitFor(() => {
    expect(threadLinkByTitle(title)).toHaveAccessibleName(
      "Release plan Unread",
    );
  });
});
