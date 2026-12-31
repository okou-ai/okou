import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import {
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { queryBootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import { mockMonotonicNow, mockNow } from "../../../lib/time.ts";
import {
  chatEventRowsResponse,
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityEventRow,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { chatListEvent } from "./chat-list-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";

const context = testContext();
const PROJECT_ID = "30000000-0000-4000-8000-000000000071";
const CREATED_AT = "2026-11-02T00:00:00.000Z";

function fixture() {
  const thread = continuityThread(121, 1, "Planning conversation");
  const workspace = installContinuityWorkspace(context, {
    caseId: 121,
    threads: [thread],
    chatEventRows: [
      continuityEventRow(121, 1, thread.id, "input.automation", {
        payload: {
          userMessage: {
            version: 1,
            parts: [
              {
                type: "automation",
                workflowName: "Launch follow-up",
                automationBrief: "Queued follow-up",
              },
            ],
          },
        },
      }),
    ],
  });
  let projectName: string | null = null;
  let projectSequence = 1;
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [
        {
          id: PROJECT_ID,
          name: "Launch",
          createdAt: CREATED_AT,
          updatedAt: CREATED_AT,
        },
      ],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  context.mocks.api(projectsContract.events, ({ query, respond }) => {
    return respond(200, {
      events:
        projectName && query.sinceSeqId < projectSequence
          ? [
              {
                id: `30000000-0000-4000-8000-${projectSequence.toString().padStart(12, "0")}`,
                seqId: projectSequence,
                projectId: PROJECT_ID,
                kind: "renamed",
                name: projectName,
                createdAt: CREATED_AT,
              },
            ]
          : [],
      hasMore: false,
    });
  });
  return {
    thread,
    renameProject: (name: string) => {
      projectName = name;
      projectSequence += 1;
    },
    pageOptions: {
      ...workspace.pageOptions,
    },
  };
}

test.each(["home", "thread"] as const)(
  "%s startup shows Projects and follows realtime changes",
  async (route) => {
    let clock = 10_000;
    mockNow(() => {
      return clock;
    }, context.signal);
    const workspace = fixture();
    await setupPage({
      context,
      ...workspace.pageOptions,
      path: route === "home" ? "/" : `/chats/${workspace.thread.id}`,
    });
    expect(screen.getByText("Launch")).toBeInTheDocument();
    expect(
      screen.getByRole("textbox", { name: "Message" }),
    ).toBeInTheDocument();
    workspace.renameProject("Launch ready");
    context.mocks.ably.trigger("threadListChanged");
    await expect(
      screen.findByText("Launch ready"),
    ).resolves.toBeInTheDocument();
    clock += 1000;
    workspace.renameProject("Launch confirmed");
    context.mocks.ably.trigger("threadListChanged");
    await expect(
      screen.findByText("Launch confirmed"),
    ).resolves.toBeInTheDocument();
  },
);

test("A burst of threadListChanged events coalesces into leading and trailing refreshes for projects and threads", async () => {
  let clock = 20_000;
  mockNow(() => {
    return clock;
  }, context.signal);
  const workspace = fixture();
  let tracking = false;
  let projectCalls = 0;
  let threadCalls = 0;
  let projectName = "Launch";
  let projectSeq = 1;
  let threadTitle = workspace.thread.title ?? "Planning conversation";
  let threadSeq = 1;
  const projectLeadingStarted = context.mocks.deferred<void>();
  const projectLeadingGate = context.mocks.deferred<void>();
  const threadLeadingStarted = context.mocks.deferred<void>();
  const threadLeadingGate = context.mocks.deferred<void>();

  context.mocks.api(projectsContract.events, async ({ query, respond }) => {
    if (!tracking) {
      return respond(200, { events: [], hasMore: false });
    }
    projectCalls += 1;
    if (projectCalls === 1) {
      projectLeadingStarted.resolve();
      await projectLeadingGate.promise;
      return respond(503, {
        error: { code: "UNAVAILABLE", message: "Leading project sync failed" },
      });
    }
    return respond(200, {
      events:
        query.sinceSeqId < projectSeq
          ? [
              {
                id: `30000000-0000-4000-8000-${projectSeq.toString().padStart(12, "0")}`,
                seqId: projectSeq,
                projectId: PROJECT_ID,
                kind: "renamed",
                name: projectName,
                createdAt: CREATED_AT,
              },
            ]
          : [],
      hasMore: false,
    });
  });

  context.mocks.api(chatThreadsContract.events, async ({ query, respond }) => {
    if (!tracking) {
      return respond(200, { events: [], hasMore: false });
    }
    threadCalls += 1;
    if (threadCalls === 1) {
      threadLeadingStarted.resolve();
      await threadLeadingGate.promise;
    }
    return respond(200, {
      events:
        (query.sinceSeqId ?? 0) < threadSeq
          ? [
              chatListEvent(121, threadSeq, "renamed", workspace.thread.id, {
                title: threadTitle,
              }),
            ]
          : [],
      hasMore: false,
    });
  });

  try {
    await setupPage({
      context,
      ...workspace.pageOptions,
      path: `/chats/${workspace.thread.id}`,
    });
    expect(screen.getByText("Launch")).toBeInTheDocument();
    expect(threadLinkByTitle("Planning conversation")).toBeInTheDocument();

    tracking = true;
    projectName = "Launch v1";
    projectSeq = 2;
    threadTitle = "Planning v1";
    threadSeq = 2;
    context.mocks.ably.trigger("threadListChanged");
    await Promise.all([
      projectLeadingStarted.promise,
      threadLeadingStarted.promise,
    ]);
    expect(projectCalls).toBe(1);
    expect(threadCalls).toBe(1);

    clock += 200;
    projectName = "Launch v2";
    projectSeq = 3;
    threadTitle = "Planning v2";
    threadSeq = 3;
    for (let i = 0; i < 5; i++) {
      context.mocks.ably.trigger("threadListChanged");
    }

    clock += 200;
    projectName = "Launch final";
    projectSeq = 4;
    threadTitle = "Planning final";
    threadSeq = 4;
    for (let i = 0; i < 5; i++) {
      context.mocks.ably.trigger("threadListChanged");
    }

    // An active thread read drains the same ordered channel as list changes.
    const drained = context.mocks.deferred<void>();
    context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
      drained.resolve();
      return respond(200, chatEventRowsResponse([], query));
    });
    context.mocks.ably.trigger(
      `chatThreadMessageCreated:${workspace.thread.id}`,
    );
    await drained.promise;

    expect(projectCalls).toBe(1);
    expect(threadCalls).toBe(1);

    clock += 600;
    projectLeadingGate.resolve();
    threadLeadingGate.resolve();

    await expect(
      screen.findByText("Launch final"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(threadLinkByTitle("Planning final")).toBeInTheDocument();
    });
    expect(projectCalls).toBe(2);
    expect(threadCalls).toBe(2);
  } finally {
    if (!projectLeadingGate.settled()) {
      projectLeadingGate.resolve();
    }
    if (!threadLeadingGate.settled()) {
      threadLeadingGate.resolve();
    }
  }
});

test("Thread startup syncs events without waiting for realtime", async () => {
  const thread = continuityThread(122, 1, "Uncached conversation");
  const queuedRow = continuityEventRow(122, 1, thread.id, "input.automation", {
    payload: {
      userMessage: {
        version: 1,
        parts: [
          {
            type: "automation",
            workflowName: "Launch follow-up",
            automationBrief: "Queued follow-up",
          },
        ],
      },
    },
  });
  const workspace = installContinuityWorkspace(context, {
    caseId: 122,
    threads: [thread],
    chatEventRows: [],
  });
  const realtimeTokenStarted = context.mocks.deferred<void>();
  const realtimeTokenGate = context.mocks.deferred<void>();
  let eventRowsCalls = 0;

  context.mocks.api(platformRealtimeTokenContract.get, async ({ respond }) => {
    if (!realtimeTokenStarted.settled()) {
      realtimeTokenStarted.resolve();
    }
    await realtimeTokenGate.promise;
    return respond(200, {
      token: "mock-ably-jwt.thread-startup.sig",
    });
  });
  context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
    eventRowsCalls += 1;
    return respond(200, {
      rows: (query.sinceSeqId ?? 0) < 1 ? [queuedRow] : [],
      cursor: { lastEventId: queuedRow.id, lastSeqId: 1 },
      hasMore: false,
    });
  });
  try {
    const page = await startPage({
      context,
      ...workspace.pageOptions,
      path: `/chats/${thread.id}`,
    });
    await realtimeTokenStarted.promise;
    await page.content;
    expect(queryBootstrapSkeleton()).toHaveAttribute("aria-hidden", "true");
    await expect(
      screen.findByText("1 event waiting"),
    ).resolves.toBeInTheDocument();
    expect(eventRowsCalls).toBe(1);
    realtimeTokenGate.resolve();
    await page.ready;
  } finally {
    if (!realtimeTokenGate.settled()) {
      realtimeTokenGate.resolve();
    }
  }
});

test("Home startup syncs Projects without waiting for realtime and loads the composer draft after realtime connects", async () => {
  const workspace = fixture();
  const realtimeTokenStarted = context.mocks.deferred<void>();
  const realtimeTokenGate = context.mocks.deferred<void>();
  const projectEventsStarted = context.mocks.deferred<void>();
  const projectEventsGate = context.mocks.deferred<void>();
  let projectEventsCalls = 0;

  context.mocks.api(platformRealtimeTokenContract.get, async ({ respond }) => {
    if (!realtimeTokenStarted.settled()) {
      realtimeTokenStarted.resolve();
    }
    await realtimeTokenGate.promise;
    return respond(200, {
      token: "mock-ably-jwt.home-startup.sig",
    });
  });
  context.mocks.api(projectsContract.events, async ({ respond }) => {
    projectEventsCalls += 1;
    if (!projectEventsStarted.settled()) {
      projectEventsStarted.resolve();
    }
    await projectEventsGate.promise;
    return respond(200, { events: [], hasMore: false });
  });
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: {
        version: 1 as const,
        parts: [{ type: "text" as const, text: "Saved home draft" }],
      },
      draftAttachments: null,
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });

  try {
    const page = await startPage({
      context,
      ...workspace.pageOptions,
      path: "/",
    });
    await Promise.all([
      realtimeTokenStarted.promise,
      projectEventsStarted.promise,
    ]);
    projectEventsGate.resolve();
    await expect(screen.findByText("Launch")).resolves.toBeInTheDocument();
    expect(projectEventsCalls).toBe(1);

    realtimeTokenGate.resolve();
    await expect(
      screen.findByText("Saved home draft"),
    ).resolves.toBeInTheDocument();
    await page.ready;
  } finally {
    if (!projectEventsGate.settled()) {
      projectEventsGate.resolve();
    }
    if (!realtimeTokenGate.settled()) {
      realtimeTokenGate.resolve();
    }
  }
});

function prefetchRealtimeToken(userId: string, orgId: string) {
  const payload = btoa(
    JSON.stringify({
      "x-ably-clientId": userId,
      "x-ably-capability": JSON.stringify({
        [`user:${userId}`]: ["subscribe"],
        [`org:${orgId}`]: ["subscribe"],
        [`user-org:${userId}:${orgId}`]: ["subscribe"],
        [`user-org-foreground:${userId}:${orgId}`]: ["presence"],
      }),
    }),
  )
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replace(/=+$/u, "");
  const prefetchedJwt = `mock-ably-jwt.${payload}.sig`;
  const bootstrapScript = document.createElement("script");
  bootstrapScript.type = "application/json";
  bootstrapScript.dataset.okouApiBootstrap = "";
  bootstrapScript.dataset.method = "GET";
  bootstrapScript.dataset.path = encodeURIComponent(
    platformRealtimeTokenContract.get.path,
  );
  bootstrapScript.dataset.contentType = "application/json";
  bootstrapScript.textContent = JSON.stringify({ token: prefetchedJwt });
  document.body.append(bootstrapScript);
  context.signal.addEventListener("abort", () => {
    bootstrapScript.remove();
  });
  return { bootstrapScript, prefetchedJwt };
}

test.each(["workspace", "account"])(
  "Realtime startup discards the token prefetched for another %s",
  async (change) => {
    const workspace = fixture();
    const { user, organization } = workspace.pageOptions.auth;
    prefetchRealtimeToken(
      change === "account" ? "previous-user" : user.id,
      change === "workspace" ? "previous-org" : organization!.activeOrg!.id,
    );
    const current = "mock-ably-jwt.current.sig";
    context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
      return respond(200, { token: current });
    });
    await setupPage({ context, ...workspace.pageOptions, path: "/" });
    await screen.findByText("Launch");
    expect(context.mocks.ably.getAuthTokenHistory()).toStrictEqual([current]);
    workspace.renameProject("Active workspace");
    context.mocks.ably.trigger("threadListChanged");
    await screen.findByText("Active workspace");
  },
);

test("Realtime startup consumes a prefetched Ably JWT and shares only overlapping renewals", async () => {
  const workspace = fixture();
  const { bootstrapScript, prefetchedJwt } = prefetchRealtimeToken(
    workspace.pageOptions.auth.user.id,
    workspace.pageOptions.auth.organization!.activeOrg!.id,
  );
  const renewedJwt = "mock-ably-jwt.network-renewed.sig";
  const nextJwt = "mock-ably-jwt.next-renewal.sig";

  let nextToken = renewedJwt;
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    const token = nextToken;
    nextToken = nextJwt;
    return respond(200, { token });
  });

  await setupPage({ context, ...workspace.pageOptions, path: "/" });

  expect(bootstrapScript.isConnected).toBeFalsy();
  expect(context.mocks.ably.getAuthTokenHistory()).toStrictEqual([
    prefetchedJwt,
  ]);

  const renewed = await Promise.all([
    context.mocks.ably.triggerReauth(),
    context.mocks.ably.triggerReauth(),
  ]);
  expect(renewed).toStrictEqual([renewedJwt, renewedJwt]);
  await expect(context.mocks.ably.triggerReauth()).resolves.toBe(nextJwt);
});

test("An Ably reconnect during renewal shares a transport failure and a fresh token restores live updates", async () => {
  const workspace = fixture();
  const started = context.mocks.deferred<void>();
  const disconnect = context.mocks.deferred<void>();
  const freshJwt = "mock-ably-jwt.recovered.sig";
  let renewing = false;
  // A transport failure has no HTTP status to return through the typed contract.
  context.mocks.http.get(
    "*" + platformRealtimeTokenContract.get.path,
    async () => {
      if (!renewing) {
        return HttpResponse.json({ token: "mock-ably-jwt.initial.sig" });
      }
      if (started.settled()) {
        return HttpResponse.json({ token: freshJwt });
      }
      started.resolve();
      await disconnect.promise;
      return HttpResponse.error();
    },
  );

  await setupPage({ context, ...workspace.pageOptions, path: "/" });
  expect(screen.getByText("Launch")).toBeInTheDocument();

  renewing = true;
  const renewal = context.mocks.ably.triggerReauth();
  await started.promise;
  context.mocks.ably.triggerConnectionState("disconnected", { code: 40_142 });
  const reconnect = context.mocks.ably.triggerReauth();
  const results = Promise.allSettled([renewal, reconnect]);
  disconnect.resolve();
  await expect(results).resolves.toMatchObject([
    { status: "rejected", reason: { message: "Failed to fetch" } },
    { status: "rejected", reason: { message: "Failed to fetch" } },
  ]);

  await expect(context.mocks.ably.triggerReauth()).resolves.toBe(freshJwt);
  context.mocks.ably.triggerReconnect();
  workspace.renameProject("Back online");
  context.mocks.ably.trigger("threadListChanged");
  await expect(screen.findByText("Back online")).resolves.toBeInTheDocument();
});

test("Ably can retry after its callback expires while the token read is still pending", async () => {
  mockMonotonicNow(0, context.signal);
  const workspace = fixture();
  const stalled = context.mocks.deferred<AbortSignal>();
  const freshJwt = "mock-ably-jwt.after-timeout.sig";
  let renewing = false;
  context.mocks.api(
    platformRealtimeTokenContract.get,
    ({ respond, never, request }) => {
      if (!renewing) {
        return respond(200, { token: "mock-ably-jwt.initial.sig" });
      }
      if (!stalled.settled()) {
        stalled.resolve(request.signal);
        return never();
      }
      return respond(200, { token: freshJwt });
    },
  );

  await setupPage({ context, ...workspace.pageOptions, path: "/" });
  expect(screen.getByText("Launch")).toBeInTheDocument();

  renewing = true;
  // Ably stops listening for this callback without cancelling our HTTP read.
  const attempt = createTestRuntime(context);
  const renewal = context.mocks.ably.triggerReauth(attempt.signal);
  const previous = await stalled.promise;
  mockMonotonicNow(10_000, context.signal);
  attempt.dispose();
  await expect(renewal).rejects.toMatchObject({ name: "AbortError" });
  await expect(context.mocks.ably.triggerReauth()).resolves.toBe(freshJwt);
  expect(previous.aborted).toBeTruthy();
});
