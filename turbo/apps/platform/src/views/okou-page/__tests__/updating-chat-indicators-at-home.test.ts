import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import {
  chatThreadsContract,
  chatThreadEventsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";
const context = testContext();
function feeds() {
  const thread = chatListThread(17, "Release review");
  const witness = chatListThread(18, "Build in progress");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 917,
    threads: [thread, witness],
  });
  return {
    thread,
    witness,
    start: () => {
      return setupPage({
        context,
        ...pageOptions,
        path: "/",
      });
    },
  };
}
const notify = () => {
  return context.mocks.ably.trigger("chatIndicatorsChanged", {});
};
test("sidebar-controls-010 A finished chat opens from cache while badges refresh independently", async () => {
  const { thread, witness, start } = feeds();
  const rows = mockChatEventRows(
    normalizeMockChatEvents(
      [
        {
          role: "user" as const,
          content: "Review the release",
          seqId: 1,
          runId: crypto.randomUUID(),
          id: crypto.randomUUID(),
          createdAt: "2026-09-16T10:12:00Z",
        },
      ],
      thread.id,
    ),
  );
  let running = false;
  const startup = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  const nextFinish = context.mocks.deferred<void>();
  context.mocks.api(
    chatThreadEventsContract.catchUp,
    async ({ body, respond }) => {
      const events = Object.fromEntries(
        body.map(([id]) => {
          return [id, []];
        }),
      );
      if (!startup.settled()) {
        startup.resolve();
      } else if (Object.hasOwn(events, thread.id)) {
        if (!started.settled()) {
          started.resolve();
          await release.promise;
          return respond(200, {
            events: { ...events, [thread.id]: rows },
            notFoundThreads: [],
          });
        }
        if (!nextFinish.settled()) {
          nextFinish.resolve();
        }
      }
      return respond(200, { events, notFoundThreads: [] });
    },
  );
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: running ? { [witness.id]: "active" } : {},
      unreadAt: {},
    });
  });
  await start();
  await screen.findByText(thread.title!);
  await startup.promise;
  try {
    context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
    await started.promise;
    running = true;
    notify();
    await waitFor(() => {
      return expect(
        threadLinkByTitle("Build in progress"),
      ).toHaveAccessibleName("Build in progress Running");
    });
  } finally {
    release.resolve();
  }
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  await nextFinish.promise;

  // Withhold fresh history so only the background catch-up can supply the message.
  const remote = context.mocks.deferred<void>();
  context.mocks.api(chatThreadEventsContract.rows, async ({ respond }) => {
    await remote.promise;
    return respond(200, {
      rows: [],
      cursor: { lastEventId: rows[0].id, lastSeqId: rows[0].seqId },
      hasMore: false,
    });
  });
  try {
    click(threadLinkByTitle("Release review"));
    await expect(
      screen.findByText("Review the release"),
    ).resolves.toBeInTheDocument();
  } finally {
    remote.resolve();
  }
});
test("sidebar-controls-012 A burst received during an unsuccessful leading refresh still exposes the latest unread chat", async () => {
  const { thread, witness, start } = feeds();
  const begun = context.mocks.deferred<void>(),
    held = context.mocks.deferred<void>();
  const latest = context.mocks.deferred<void>();
  let mode: "quiet" | "leading" | "latest" = "quiet";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading") {
      begun.resolve();
      await held.promise;
      return respond(503, {
        error: { code: "UNAVAILABLE", message: "Leading response unavailable" },
      });
    }
    if (mode === "latest" && !latest.settled()) {
      latest.resolve();
    }
    return respond(
      200,
      mode === "latest"
        ? {
            threads: { [thread.id]: "unread" },
            unreadAt: { [thread.id]: thread.updatedAt },
          }
        : { threads: { [witness.id]: "active" }, unreadAt: {} },
    );
  });
  try {
    await start();
    await screen.findByText(thread.title!);
    const link = threadLinkByTitle(thread.title!);
    expect(link).toHaveAccessibleName("Release review");
    await waitFor(() => {
      return expect(
        threadLinkByTitle("Build in progress"),
      ).toHaveAccessibleName("Build in progress Running");
    });
    mode = "leading";
    notify();
    await begun.promise;
    mode = "latest";
    for (let i = 0; i < 20; i++) {
      notify();
    }
    expect(link).toHaveAccessibleName("Release review");
    held.resolve();
    await latest.promise;
    await waitFor(() => {
      return expect(link).toHaveAccessibleName("Release review Unread");
    });
  } finally {
    if (!held.settled()) {
      held.resolve();
    }
  }
});

test("message-port-033 Unread and read-cursor updates leave the transcript alone until its next message arrives", async () => {
  const notes = continuityThread(922, 1, "Transit log");
  const flagged = continuityThread(922, 2, "Permit review");
  const labels = ["Train arrived", "Inspector signed"];
  const rows = mockChatEventRows(
    normalizeMockChatEvents(
      labels.map((content, index) => {
        return {
          role: "user" as const,
          content,
          seqId: index + 1,
          runId: crypto.randomUUID(),
          id: crypto.randomUUID(),
          createdAt: "2026-09-16T10:12:00Z",
        };
      }),
      notes.id,
    ),
  );
  const ws = installContinuityWorkspace(context, {
    caseId: 922,
    threads: [notes, flagged],
    chatEventRows: rows.slice(0, 1),
  });
  let unread = false;
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: unread ? { [flagged.id]: "unread" } : {},
      unreadAt: unread ? { [flagged.id]: flagged.updatedAt } : {},
    });
  });
  const batches: string[][] = [];
  const startup = context.mocks.deferred<void>();
  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    batches.push(
      body
        .map(([id]) => {
          return id;
        })
        .sort(),
    );
    if (!startup.settled()) {
      startup.resolve();
    }
    return respond(200, {
      events: Object.fromEntries(
        body.map(([id]) => {
          return [id, []];
        }),
      ),
      notFoundThreads: [],
    });
  });
  await setupPage({
    ...ws.pageOptions,
    context,
    path: "/chats/" + notes.id,
  });
  await screen.findByText("Train arrived");
  const permit = threadLinkByTitle("Permit review");
  unread = true;
  notify();
  await waitFor(() => {
    return expect(permit).toHaveAccessibleName("Permit review Unread");
  });
  unread = false;
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: flagged.id,
    readThroughSeqId: 1,
  });
  await waitFor(() => {
    return expect(permit).toHaveAccessibleName("Permit review");
  });
  await startup.promise;
  const topic = "chatThreadMessageCreated:" + notes.id;
  expect(screen.queryByText("Inspector signed")).toBeNull();
  ws.setChatEventRows(rows);
  context.mocks.ably.trigger(topic, { threadId: notes.id });
  await expect(
    screen.findByText("Inspector signed"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Train arrived")).toBeInTheDocument();
  expect(batches).toStrictEqual([[notes.id, flagged.id].sort()]);
});

test("read-cursor bursts share the indicator refresh throttle and clear unread immediately", async () => {
  const { thread, witness, start } = feeds();
  const leading = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let mode: "initial" | "leading" | "latest" = "initial";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading" && !leading.settled()) {
      leading.resolve();
    } else if (mode === "latest") {
      await release.promise;
      return respond(200, {
        threads: { [witness.id]: "active" },
        unreadAt: {},
      });
    }
    return respond(200, {
      threads: { [thread.id]: "unread" },
      unreadAt: { [thread.id]: thread.updatedAt },
    });
  });

  await start();
  await screen.findByText(thread.title!);
  const link = threadLinkByTitle(thread.title!);
  const witnessLink = threadLinkByTitle(witness.title!);
  await waitFor(() => {
    return expect(link).toHaveAccessibleName("Release review Unread");
  });

  // Start the shared refresh before the burst.
  mode = "leading";
  notify();
  await leading.promise;

  // The read cursor must clear the dot before the server confirms the read.
  mode = "latest";
  const readAt = new Date(Date.parse(thread.updatedAt) + 1000).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: readAt,
  });
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: witness.id,
    lastReadAt: readAt,
  });
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: readAt,
  });
  try {
    await waitFor(() => {
      return expect(link).toHaveAccessibleName("Release review");
    });
    expect(witnessLink).toHaveAccessibleName("Build in progress");
  } finally {
    release.resolve();
  }

  await waitFor(() => {
    return expect(witnessLink).toHaveAccessibleName(
      "Build in progress Running",
    );
  });
  expect(link).toHaveAccessibleName("Release review");
});

test("a newer read cursor during a throttled mark-unread wait is not cleared by the trailing refresh", async () => {
  const { thread, witness, start } = feeds();
  const leading = context.mocks.deferred<void>();
  const newerCursor = context.mocks.deferred<void>();
  const latest = context.mocks.deferred<void>();
  let mode: "initial" | "leading" | "latest" = "initial";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading" && !leading.settled()) {
      leading.resolve();
    } else if (mode === "latest") {
      if (!latest.settled()) {
        latest.resolve();
      }
      await newerCursor.promise;
    }
    return respond(200, {
      threads:
        mode === "latest"
          ? { [thread.id]: "unread", [witness.id]: "active" }
          : { [thread.id]: "unread" },
      unreadAt: { [thread.id]: thread.updatedAt },
    });
  });

  await start();
  await screen.findByText(thread.title!);
  const link = threadLinkByTitle(thread.title!);
  const witnessLink = threadLinkByTitle(witness.title!);
  await waitFor(() => {
    return expect(link).toHaveAccessibleName("Release review Unread");
  });

  // Seed an earlier read mark.
  mode = "leading";
  const earlierReadAt = new Date(
    Date.parse(thread.updatedAt) - 1000,
  ).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: earlierReadAt,
  });
  await leading.promise;

  // A newer read cursor supersedes the mark-unread before its response.
  mode = "latest";
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: null,
  });
  await latest.promise;
  const newerReadAt = new Date(
    Date.parse(thread.updatedAt) + 1000,
  ).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    // Hold the older HTTP response until the queued cursor is consumed.
    get lastReadAt() {
      if (!newerCursor.settled()) {
        newerCursor.resolve();
      }
      return newerReadAt;
    },
  });
  await waitFor(() => {
    return expect(witnessLink).toHaveAccessibleName(
      "Build in progress Running",
    );
  });
  expect(link).toHaveAccessibleName("Release review");
});
