import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import {
  chatThreadByIdContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { queryBootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityEventRow,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { chatListEvent } from "./chat-list-test-helpers.ts";

const context = testContext();
const PROJECT_ID = "30000000-0000-4000-8000-000000000071";
const CREATED_AT = "2026-11-02T00:00:00.000Z";
const RECOVERY_NOTICE =
  "Finalizing the cancelled run before queued work continues.";

function fixture(message?: string) {
  const thread = continuityThread(121, 1, "Planning conversation");
  const workspace = installContinuityWorkspace(context, {
    caseId: 121,
    threads: [thread],
    chatEventRows: [
      ...(message
        ? [
            continuityEventRow(121, 1, thread.id, "input.prompt", {
              runId: crypto.randomUUID(),
              payload: {
                userMessage: {
                  version: 1,
                  parts: [{ type: "text", text: message }],
                },
              },
            }),
          ]
        : []),
      continuityEventRow(121, message ? 2 : 1, thread.id, "input.automation", {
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
  let recoveryPending = true;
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
  context.mocks.api(chatThreadByIdContract.get, ({ respond }) => {
    return respond(200, {
      lastReadAt: null,
      cancellationRecoveryPending: recoveryPending,
    });
  });
  return {
    thread,
    renameProject: (name: string) => {
      projectName = name;
      projectSequence += 1;
    },
    setRecoveryPending: (value: boolean) => {
      recoveryPending = value;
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
      path: "/",
    });
    expect(screen.getByText("Launch")).toBeInTheDocument();
    expect(screen.getByText("Planning conversation")).toBeInTheDocument();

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

    expect(projectCalls).toBe(1);
    expect(threadCalls).toBe(1);

    clock += 600;
    projectLeadingGate.resolve();
    threadLeadingGate.resolve();

    await expect(
      screen.findByText("Launch final"),
    ).resolves.toBeInTheDocument();
    await expect(
      screen.findByText("Planning final"),
    ).resolves.toBeInTheDocument();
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

test("Thread detail follows new notifications after reconnect", async () => {
  const workspace = fixture();
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${workspace.thread.id}`,
  });
  await expect(screen.findByText(RECOVERY_NOTICE)).resolves.toBeInTheDocument();
  context.mocks.ably.triggerConnectionState("suspended");
  workspace.setRecoveryPending(false);
  context.mocks.ably.triggerConnectionState("connected");
  context.mocks.ably.trigger(`chatThreadDetailChanged:${workspace.thread.id}`);
  await waitFor(() => {
    expect(screen.queryByText(RECOVERY_NOTICE)).not.toBeInTheDocument();
  });
});

test("Thread startup syncs events and thread detail without waiting for realtime", async () => {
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
  let threadDetailCalls = 0;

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
  context.mocks.api(chatThreadByIdContract.get, ({ respond }) => {
    threadDetailCalls += 1;
    return respond(200, {
      lastReadAt: null,
      cancellationRecoveryPending: true,
    });
  });

  try {
    const page = await startPage({
      context,
      ...workspace.pageOptions,
      path: `/chats/${thread.id}`,
    });
    await realtimeTokenStarted.promise;
    await page.ready;
    expect(queryBootstrapSkeleton()).toHaveAttribute("aria-hidden", "true");
    await expect(
      screen.findByText(RECOVERY_NOTICE),
    ).resolves.toBeInTheDocument();
    expect(eventRowsCalls).toBe(1);
    expect(threadDetailCalls).toBe(1);
  } finally {
    if (!realtimeTokenGate.settled()) {
      realtimeTokenGate.resolve();
    }
  }
});

test("A private chat keeps its stored message while only its own detail event refreshes the recovery notice", async () => {
  const content = "Lighthouse crew ready";
  const workspace = fixture(content);
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: "/chats/" + workspace.thread.id,
  });
  await screen.findByText(content);
  const notice = await screen.findByText(RECOVERY_NOTICE);
  const topic = "chatThreadDetailChanged:" + workspace.thread.id;
  const user = workspace.pageOptions.auth.user.id;
  workspace.setRecoveryPending(false);
  context.mocks.ably.triggerOnChannel("user:unrelated-member", topic, {});
  context.mocks.ably.triggerOnChannel("user:" + user, "newFeature:changed", {});
  workspace.renameProject("Survey project synchronized");
  context.mocks.ably.trigger("threadListChanged");
  await screen.findByText("Survey project synchronized");
  expect(notice).toBeVisible();
  context.mocks.ably.triggerOnChannel("user:" + user, topic, {});
  await waitFor(() => {
    return expect(notice).not.toBeInTheDocument();
  });
  await expect(screen.findByText(content)).resolves.toBeVisible();
});

test("Home startup syncs Projects without waiting for realtime and loads the composer draft in parallel", async () => {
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
    return respond(200, {
      draftUserMessage: {
        version: 1,
        parts: [{ type: "text", text: "Saved home draft" }],
      },
      draftAttachments: null,
    });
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
    await expect(
      screen.findByText("Saved home draft"),
    ).resolves.toBeInTheDocument();

    projectEventsGate.resolve();
    await page.ready;
    expect(screen.getByText("Launch")).toBeInTheDocument();
    expect(projectEventsCalls).toBe(1);
  } finally {
    if (!projectEventsGate.settled()) {
      projectEventsGate.resolve();
    }
    if (!realtimeTokenGate.settled()) {
      realtimeTokenGate.resolve();
    }
  }
});

test("Realtime startup consumes a prefetched Ably JWT without a network request and fetches a fresh JWT on renewal", async () => {
  const workspace = fixture();
  const prefetchedJwt = "mock-ably-jwt.prefetched-initial.sig";
  const renewedJwt = "mock-ably-jwt.network-renewed.sig";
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

  let networkCalls = 0;
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    networkCalls += 1;
    return respond(200, { token: renewedJwt });
  });

  try {
    await setupPage({
      context,
      ...workspace.pageOptions,
      path: "/",
    });

    expect(networkCalls).toBe(0);
    expect(bootstrapScript.isConnected).toBeFalsy();
    expect(context.mocks.ably.getAuthTokenHistory()).toStrictEqual([
      prefetchedJwt,
    ]);

    const renewed = await context.mocks.ably.triggerReauth(context.signal);
    expect(networkCalls).toBe(1);
    expect(renewed).toBe(renewedJwt);
    expect(context.mocks.ably.getAuthTokenHistory()).toStrictEqual([
      prefetchedJwt,
      renewedJwt,
    ]);
  } finally {
    bootstrapScript.remove();
  }
});
