import { ClerkAPIResponseError } from "@clerk/shared/error";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { pushSubscriptionsContract } from "@okouai/api-contracts/contracts/push-subscriptions";
import { SESSION_TOKEN_EXPIRED_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import {
  chatEventsContract,
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { nextDraftReceipt } from "../../../mocks/handlers/api-chat-threads.ts";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { act, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";

import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow, now } from "../../../lib/time.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  mockArtifactCatalogViewport,
} from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import {
  composerWorkflow,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import {
  findEnabledButton,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";
import {
  continuityThread,
  draftPlainText,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { createChatLifecycleHelpers } from "./chat-lifecycle-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { slashChoice, slashRows } from "./workflow-composer-boundary.ts";

const context = testContext();

function denied(expired = true) {
  return HttpResponse.json(
    { error: { code: "UNAUTHORIZED", message: "Not authenticated" } },
    {
      status: 401,
      headers: expired ? { [SESSION_TOKEN_EXPIRED_HEADER]: "1" } : {},
    },
  );
}

function conversation() {
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        role: "assistant",
        content: "Release checks completed",
        runId: "99100000-0000-4000-a000-000000000001",
        createdAt: "2026-08-11T18:00:00Z",
      },
    ],
  });
}

test("a delayed read recovers with the current session and keeps the recovered workflow order", async () => {
  conversation();
  const alpha = composerWorkflow("alpha", null);
  const zulu = composerWorkflow("zulu", null);
  const tokens: (string | null)[] = [];
  context.mocks.http.get(
    "*" + workflowsCollectionContract.recent.path,
    ({ request }) => {
      tokens.push(request.headers.get("authorization"));
      if (tokens.length === 1) {
        // Clerk has already rotated the token while this request was in flight.
        mockedClerk.sessionGetToken.mockResolvedValue("renewed");
        return denied();
      }
      return HttpResponse.json({ workflowIds: [zulu.id] });
    },
  );
  context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, [alpha, zulu]);
  });
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(slashRows()[0]).toHaveTextContent("/zulu");
  await fill(editor, "");
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(slashRows()[0]).toHaveTextContent("/zulu");
  expect(tokens).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
});

test.each([
  ["an ordinary denial", false, "renewed", 1],
  ["the same token", true, "test-token", 1],
  ["a missing token", true, null, 1],
  ["a second expiry", true, "renewed", 2],
] as const)(
  "an indicator read stops after %s",
  async (_case, expired, token, attempts) => {
    conversation();
    const seen: (string | null)[] = [];
    context.mocks.http.get(
      "*" + chatThreadsContract.indicators.path,
      ({ request }) => {
        seen.push(request.headers.get("authorization"));
        mockedClerk.sessionGetToken.mockResolvedValue(token);
        return denied(expired);
      },
    );
    const page = await startPage({ context, path: RUN_PATH });
    await expect(page.ready).rejects.toMatchObject({ status: 401 });
    expect(seen).toStrictEqual(
      ["Bearer test-token", "Bearer renewed"].slice(0, attempts),
    );
  },
);

function changeClerkSession(change: "user" | "workspace" | "sign-out") {
  const clerk = context.mocks.clerk();
  if (change === "workspace") {
    clerk.organization({
      activeOrg: { id: "org_other", name: "Another workspace" },
    });
  } else if (change === "sign-out") {
    clerk.user(null, null);
  } else {
    clerk.user(
      { id: "another-user", fullName: "Test User" },
      { id: "another-session", token: "changed" },
    );
  }
}

test.each(["user", "workspace", "sign-out"] as const)(
  "a changed %s during a token refresh cannot receive the original read",
  async (change) => {
    conversation();
    const refreshing = context.mocks.deferred<void>();
    const token = context.mocks.deferred<string>();
    const seen: (string | null)[] = [];
    context.mocks.http.get(
      "*" + chatThreadsContract.indicators.path,
      ({ request }) => {
        seen.push(request.headers.get("authorization"));
        mockedClerk.sessionGetToken.mockImplementation(async (options) => {
          if (options?.skipCache) {
            refreshing.resolve();
            return await token.promise;
          }
          return "test-token";
        });
        return denied();
      },
    );
    const page = await startPage({ context, path: RUN_PATH });
    await refreshing.promise;
    changeClerkSession(change);
    context.mocks.clerk().stateChanged();
    token.resolve("changed");
    await expect(page.ready).rejects.toMatchObject({ name: "AbortError" });
    expect(seen).toStrictEqual(["Bearer test-token"]);
  },
);

test("a forced upgrade cancels an in-flight indicator retry", async () => {
  conversation();
  const retry = context.mocks.deferred<AbortSignal>();
  const upgrade = context.mocks.deferred<void>();
  const disconnect = context.mocks.deferred<void>();
  const reload = vi.spyOn(window.location, "reload").mockImplementation(() => {
    disconnect.resolve();
  });
  context.mocks.http.get(
    "*" + chatThreadsContract.indicators.path,
    async ({ request }) => {
      if (request.headers.get("authorization") === "Bearer renewed") {
        retry.resolve(request.signal);
        await disconnect.promise;
        return HttpResponse.error();
      }
      mockedClerk.sessionGetToken.mockResolvedValue("renewed");
      return denied();
    },
  );
  context.mocks.http.get("*" + orgContract.get.path, async () => {
    await upgrade.promise;
    return HttpResponse.json(
      { error: "Client update required" },
      { status: 426 },
    );
  });
  const page = await startPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
  });
  await page.content;
  const pending = await retry.promise;
  expect(pending.aborted).toBeFalsy();
  upgrade.resolve();
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(pending.aborted).toBeTruthy();
});

test("an unreadable composer response still surfaces the shared request error", async () => {
  conversation();
  context.mocks.http.get(
    "*" + workflowsCollectionContract.composer.path,
    () => {
      return HttpResponse.text("{", {
        headers: { "Content-Type": "application/json" },
      });
    },
  );
  await setupPage({ context, path: RUN_PATH });
  await fill(await findComposerEditor(), "/");
  await waitFor(() => {
    expect(
      document.querySelector('[data-sonner-toast][data-type="error"]'),
    ).toBeInTheDocument();
  });
});

test("a burst of expired composer reads shares one fresh token", async () => {
  conversation();
  const alpha = composerWorkflow("alpha", null);
  const zulu = composerWorkflow("zulu", null);
  const forced = context.mocks.deferred<string>();
  const reads: string[] = [];
  const requests: string[] = [];
  let refreshes = 0;
  const started = context.mocks.deferred<void>();
  const both = context.mocks.deferred<void>();
  mockedClerk.sessionGetToken.mockImplementation(async (options) => {
    if (options?.skipCache) {
      refreshes++;
      if (!started.settled()) {
        started.resolve();
      }
      return await forced.promise;
    }
    return "test-token";
  });
  for (const route of [
    workflowsCollectionContract.composer,
    workflowsCollectionContract.recent,
  ]) {
    context.mocks.http.get("*" + route.path, ({ request }) => {
      if (request.headers.get("authorization") === "Bearer renewed") {
        reads.push(route.path);
        return HttpResponse.json(
          route === workflowsCollectionContract.composer
            ? [alpha, zulu]
            : { workflowIds: [zulu.id] },
        );
      }
      requests.push(route.path);
      if (requests.length === 2) {
        both.resolve();
      }
      return denied();
    });
  }
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "/");
  await Promise.all([started.promise, both.promise]);
  forced.resolve("renewed");
  await slashChoice("zulu");
  expect(slashRows()[0]).toHaveTextContent("/zulu");
  expect(refreshes).toBe(1);
  expect(new Set(reads)).toStrictEqual(new Set(requests));
  expect(reads).toHaveLength(2);
});

async function runningChat() {
  const thread = continuityThread(967, 1, "Build in progress");
  const workspace = installContinuityWorkspace(context, {
    caseId: 967,
    threads: [thread],
  });
  const loaded = context.mocks.deferred<void>();
  const events = { events: { [thread.id]: [] }, notFoundThreads: [] };
  const unread = {
    threads: { [thread.id]: "unread" },
    unreadAt: { [thread.id]: thread.updatedAt },
  };
  let expired = false;
  const retried: string[] = [];
  const deniedReads: string[] = [];
  function read(
    request: Request,
    name: string,
    body: typeof events | typeof unread,
  ) {
    if (request.headers.get("authorization") === "Bearer renewed") {
      retried.push(name);
      return HttpResponse.json(body);
    }
    deniedReads.push(name);
    return denied();
  }
  context.mocks.http.post(
    "*" + chatThreadEventsContract.catchUp.path,
    ({ request }) => {
      if (expired) {
        return read(request, "sync", events);
      }
      if (!loaded.settled()) {
        loaded.resolve();
      }
      return HttpResponse.json(events);
    },
  );
  context.mocks.http.get(
    "*" + chatThreadsContract.indicators.path,
    ({ request }) => {
      if (expired) {
        return read(request, "indicators", unread);
      }
      return HttpResponse.json({
        threads: { [thread.id]: "active" },
        unreadAt: {},
      });
    },
  );
  await setupPage({ ...workspace.pageOptions, context, path: "/" });
  await loaded.promise;
  const link = () => {
    return threadLinkByTitle("Build in progress");
  };
  await waitFor(() => {
    expect(link()).toHaveAccessibleName("Build in progress Running");
  });
  expired = true;
  return {
    thread,
    user: workspace.pageOptions.auth.user,
    orgId: workspace.pageOptions.auth.organization?.activeOrg?.id,
    link,
    deniedReads,
    retried,
  };
}

async function expiredChatReads() {
  const refresh = context.mocks.deferred<string>();
  const scopes: (string | undefined)[] = [];
  mockedClerk.sessionGetToken.mockImplementation(async (options) => {
    if (options?.skipCache) {
      scopes.push(options.organizationId);
      return await refresh.promise;
    }
    return "test-token";
  });
  const chat = await runningChat();
  const { deniedReads, retried } = chat;
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  context.mocks.ably.trigger("chatRunFinished", { threadId: chat.thread.id });
  await waitFor(() => {
    expect(deniedReads.slice().sort()).toStrictEqual(["indicators", "sync"]);
    expect(scopes.length).toBeGreaterThan(0);
  });
  expect(scopes).toStrictEqual([chat.orgId]);
  return { chat, refresh, retried, scopes };
}

test("indicators and chat sync share one workspace refresh and replay each read once", async () => {
  const { chat, refresh, retried, scopes } = await expiredChatReads();
  refresh.resolve("renewed");
  await waitFor(() => {
    expect(chat.link()).toHaveAccessibleName("Build in progress Unread");
    expect(retried.slice().sort()).toStrictEqual(["indicators", "sync"]);
  });
  expect(scopes).toStrictEqual([chat.orgId]);
});

function missingSession() {
  return new ClerkAPIResponseError("Not found", {
    status: 404,
    data: [{ code: "session_not_found", message: "Not found" }],
  });
}

test.each(["renewed", "missing"])(
  "a workspace change discards a late %s session from both reads",
  async (outcome) => {
    const navigation = context.mocks.browser.locationReplace();
    const { refresh, retried } = await expiredChatReads();
    await act(() => {
      context.mocks.clerk().organization({
        activeOrg: { id: "org_other", name: "Another workspace" },
      });
      context.mocks.clerk().stateChanged();
      if (outcome === "renewed") {
        refresh.resolve("renewed");
      } else {
        refresh.reject(missingSession());
      }
    });
    expect(retried).toStrictEqual([]);
    expect(mockedClerk.client.reload).not.toHaveBeenCalled();
    expect(navigation.calls).toHaveLength(0);
  },
);

test("a missing session during a shared refresh leaves the workspace once", async () => {
  const navigation = context.mocks.browser.locationReplace();
  const { refresh, retried } = await expiredChatReads();
  mockedClerk.client.reload.mockResolvedValue({
    lastActiveSessionId: null,
    signedInSessions: [],
  });
  refresh.reject(missingSession());
  await waitFor(() => {
    expect(navigation.calls).toHaveLength(1);
  });
  expect(mockedClerk.client.reload).toHaveBeenCalledTimes(1);
  expect(mockedClerk.signOut).not.toHaveBeenCalled();
  expect(retried).toStrictEqual([]);
});

test("expired indicators wait past unrelated Clerk updates for a renewed token", async () => {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const chat = await runningChat();
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  await waitFor(() => {
    expect(reports).toMatchObject([{ error: { status: 401 } }]);
  });

  // A profile edit can notify listeners while the expired token is unchanged.
  mockNow(now() + 2000, context.signal);
  const clerk = context.mocks.clerk();
  const user = { ...chat.user, fullName: "Updated name" };
  await act(() => {
    clerk.user(user, { token: "test-token" });
    clerk.stateChanged();
  });
  expect(chat.link()).toHaveAccessibleName("Build in progress Running");
  expect(chat.deniedReads).toStrictEqual(["indicators"]);

  await act(() => {
    clerk.user(user, { token: "renewed" });
    clerk.stateChanged();
  });
  await waitFor(() => {
    expect(chat.link()).toHaveAccessibleName("Build in progress Unread");
  });
  expect(chat.retried).toStrictEqual(["indicators"]);
  expect(reports).toHaveLength(1);
});

function conversationWithPush() {
  vi.stubEnv("VITE_VAPID_PUBLIC_KEY_PREVIEW", "AQID");
  createChatLifecycleHelpers(context).mockPushBrowserSupport();
  conversation();
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  return reports;
}

test.each([true, false])(
  "overlapping send and push failures never replay with unchanged credentials (marked expiry: %s)",
  async (expired) => {
    const reports = conversationWithPush();
    const writes: string[] = [];
    const both = context.mocks.deferred<void>();
    for (const route of [
      chatEventsContract.send,
      pushSubscriptionsContract.register,
    ]) {
      context.mocks.http.post("*" + route.path, async () => {
        writes.push(route.path);
        if (writes.length === 2) {
          both.resolve();
        }
        await both.promise;
        return denied(expired);
      });
    }
    await setupPage({ context, path: RUN_PATH });
    const editor = await findComposerEditor();
    await fill(editor, "Delivery check");
    click(await findEnabledButton("Send"));
    const retry = await findEnabledButton("Retry sending message");
    await fill(editor, "Next draft");
    expect(editor).toHaveTextContent("Next draft");
    expect(writes.slice().sort()).toStrictEqual(
      [
        chatEventsContract.send.path,
        pushSubscriptionsContract.register.path,
      ].sort(),
    );
    const expected = expired ? 1 : 2;
    expect(reports).toHaveLength(expected);
    // A later, deliberate retry must be able to report its own failure.
    click(retry);
    await waitFor(() => {
      expect(reports).toHaveLength(expected + 1);
    });
    expect(editor).toHaveTextContent("Next draft");
  },
);

test.each(["user", "workspace"] as const)(
  "a delayed push permission grant cannot register for a different %s",
  async (change) => {
    const reports = conversationWithPush();
    const permission = context.mocks.deferred<NotificationPermission>();
    vi.mocked(Notification.requestPermission).mockReturnValue(
      permission.promise,
    );
    const registrations: string[] = [];
    context.mocks.api(
      pushSubscriptionsContract.register,
      ({ body, respond }) => {
        registrations.push(body.endpoint);
        return respond(201, { success: true });
      },
    );
    await setupPage({ context, path: RUN_PATH });
    await sendText("Start before the notification prompt closes");
    await screen.findByText("Thinking...");
    expect(Notification.requestPermission).toHaveBeenCalledOnce();

    // Clerk can expose the new member before the page finishes switching.
    changeClerkSession(change);
    await act(() => {
      vi.spyOn(Notification, "permission", "get").mockReturnValue("granted");
      permission.resolve("granted");
    });
    expect(registrations).toStrictEqual([]);
    expect(reports).toStrictEqual([]);
  },
);

test("a push denial after sign-out leaves the sent message intact without reporting an error", async () => {
  const reports = conversationWithPush();
  const pending = context.mocks.deferred<void>();
  const signedOut = context.mocks.deferred<void>();
  context.mocks.api(pushSubscriptionsContract.register, async ({ respond }) => {
    pending.resolve();
    await signedOut.promise;
    return respond(401, {
      error: { code: "UNAUTHORIZED", message: "Not authenticated" },
    });
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText("Check delivery");
  await pending.promise;
  await screen.findByText("Thinking...");
  await act(() => {
    context.mocks.clerk().sessionSignedOut(true);
    signedOut.resolve();
  });
  expect(screen.getByText("Check delivery")).toBeInTheDocument();
  expect(reports).toStrictEqual([]);
});

test.each([true, false])(
  "only marked push expiry can replay alongside a failed draft save (push expiry marked: %s)",
  async (pushExpired) => {
    const reports = conversationWithPush();
    const releasePush = context.mocks.deferred<void>();
    const pushTokens: (string | null)[] = [];
    const subscriptions = new Set<string>();
    const saves: { text: string; token: string | null }[] = [];
    context.mocks.http.post(
      "*" + pushSubscriptionsContract.register.path,
      async ({ request }) => {
        subscriptions.add(await request.text());
        pushTokens.push(request.headers.get("authorization"));
        if (pushTokens.length > 1) {
          return HttpResponse.json({ success: true }, { status: 201 });
        }
        await releasePush.promise;
        return denied(pushExpired);
      },
    );
    context.mocks.http.put(
      "*" + chatThreadDraftContract.sync.path,
      async ({ request }) => {
        const body = chatThreadDraftContract.sync.body.parse(
          await request.json(),
        );
        // Let the first message save and clear before failing the next draft.
        if (pushTokens.length > 0 && body.draftUserMessage !== null) {
          saves.push({
            text: draftPlainText(body.draftUserMessage),
            token: request.headers.get("authorization"),
          });
          if (saves.length === 1) {
            mockedClerk.sessionGetToken.mockResolvedValue("renewed");
            return denied();
          }
        }
        return HttpResponse.json(nextDraftReceipt(body.sync, body.sent), {
          status: 200,
        });
      },
    );
    await setupPage({ context, path: RUN_PATH });
    await sendText("Start the review");
    await waitFor(() => {
      expect(pushTokens).toStrictEqual(["Bearer test-token"]);
    });
    const editor = await findComposerEditor();
    await fill(editor, "Follow-up notes");
    const unauthorized = { error: { status: 401 } };
    await waitFor(() => {
      expect(reports).toMatchObject([unauthorized]);
    });
    expect(editor).toHaveTextContent("Follow-up notes");
    releasePush.resolve();

    await fill(editor, "Revised follow-up notes");
    await waitFor(() => {
      expect(saves).toStrictEqual([
        { text: "Follow-up notes", token: "Bearer test-token" },
        { text: "Revised follow-up notes", token: "Bearer renewed" },
      ]);
      expect(reports).toMatchObject(
        pushExpired ? [unauthorized] : [unauthorized, unauthorized],
      );
      expect(pushTokens).toStrictEqual(
        pushExpired
          ? ["Bearer test-token", "Bearer renewed"]
          : ["Bearer test-token"],
      );
    });
    expect(editor).toHaveTextContent("Revised follow-up notes");
    expect(subscriptions.size).toBe(1);
  },
);

test("an expired send retains the failed message for explicit retry without replacing newer edits", async () => {
  conversation();
  const sent: string[] = [];
  context.mocks.http.post(
    "*" + chatEventsContract.send.path,
    async ({ request }) => {
      sent.push(await request.text());
      mockedClerk.sessionGetToken.mockResolvedValue("renewed");
      return denied();
    },
  );
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  const message = "Compare both releases";
  await fill(editor, message);
  click(await findEnabledButton("Send"));
  await waitFor(() => {
    expect(sent).toHaveLength(1);
    expect(sent[0]).toContain(message);
  });
  const retry = await findEnabledButton("Retry sending message");
  expect(screen.getAllByText(message)).toHaveLength(1);
  await fill(editor, "Next draft");
  expect(sent).toHaveLength(1);
  click(retry);
  await waitFor(() => {
    expect(sent).toHaveLength(2);
  });
  expect(sent[1]).toBe(sent[0]);
  expect(editor).toHaveTextContent("Next draft");
});

test("the read-only catch-up POST reuses the same cursors and pinned workspace", async () => {
  const chat = continuityThread(956, 1, "Delayed event sync");
  const ws = installContinuityWorkspace(context, {
    caseId: 956,
    threads: [chat],
  });
  const { auth } = ws.pageOptions;
  const orgId = auth.organization?.activeOrg?.id;
  const bodies: string[] = [];
  const tokens: (string | null)[] = [];
  const renewed = context.mocks.deferred<void>();
  context.mocks.http.post(
    "*" + chatThreadEventsContract.catchUp.path,
    async ({ request }) => {
      bodies.push(await request.text());
      tokens.push(request.headers.get("authorization"));
      if (tokens.length === 1) {
        mockedClerk.sessionGetToken.mockImplementation((options) => {
          return Promise.resolve(
            options?.skipCache && options.organizationId === orgId
              ? "renewed"
              : "test-token",
          );
        });
        return denied();
      }
      if (!renewed.settled()) {
        renewed.resolve();
      }
      return HttpResponse.json({
        events: { [chat.id]: [] },
        notFoundThreads: [],
      });
    },
  );
  await setupPage({ ...ws.pageOptions, context, path: "/chats/" + chat.id });
  context.mocks.ably.triggerOnChannel(
    `user-org:${auth.user.id}:${orgId}`,
    "chatThreadMessageCreated:" + chat.id,
    { threadId: chat.id },
  );
  await renewed.promise;
  expect(bodies[0]).toContain(chat.id);
  expect(bodies[1]).toBe(bodies[0]);
  expect(tokens).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("a later Clerk update releases expired workflow reads without reloading successful ones", async () => {
  conversation();
  const alpha = composerWorkflow("alpha", null);
  const zulu = composerWorkflow("zulu", null);
  const seen: string[] = [];
  const failed = context.mocks.deferred<void>();
  context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, [alpha, zulu]);
  });
  context.mocks.http.get(
    "*" + workflowsCollectionContract.recent.path,
    ({ request }) => {
      const auth = request.headers.get("authorization") ?? "";
      seen.push(auth);
      if (auth === "Bearer renewed") {
        return HttpResponse.json({ workflowIds: [zulu.id] });
      }
      if (!failed.settled()) {
        failed.resolve();
      }
      return denied();
    },
  );
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "/");
  await failed.promise;
  await slashChoice("alpha");
  expect(slashRows()[0]).toHaveTextContent("/alpha");
  await fill(editor, "More text");
  expect(seen).toStrictEqual(["Bearer test-token"]);
  mockedClerk.sessionGetToken.mockResolvedValue("renewed");
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  await fill(editor, "");
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(seen).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
  await waitFor(() => {
    expect(slashRows()[0]).toHaveTextContent("/zulu");
  });
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  await fill(editor, "");
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(seen).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
});

test("a later Clerk update preserves a workflow promoted after an expired history read", async () => {
  conversation();
  const alpha = composerWorkflow("alpha", null);
  const zulu = composerWorkflow("zulu", null);
  const attempted = context.mocks.deferred<void>();
  context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, [alpha, zulu]);
  });
  context.mocks.http.get(
    "*" + workflowsCollectionContract.recent.path,
    ({ request }) => {
      return request.headers.get("authorization") === "Bearer renewed"
        ? HttpResponse.json({ workflowIds: [alpha.id] })
        : denied();
    },
  );
  context.mocks.api(
    workflowsCollectionContract.recordRecentUse,
    ({ respond }) => {
      attempted.resolve();
      return respond(500, {
        error: {
          code: "INTERNAL_SERVER_ERROR",
          message: "Recency unavailable",
        },
      });
    },
  );
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "/");
  await slashChoice("alpha");
  expect(slashRows()[0]).toHaveTextContent("/alpha");
  await fill(editor, "/zulu");
  click(await findEnabledButton("Send"));
  await attempted.promise;
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(slashRows()[0]).toHaveTextContent("/zulu");
  await fill(editor, "");
  mockedClerk.sessionGetToken.mockResolvedValue("renewed");
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  await fill(editor, "/");
  await slashChoice("zulu");
  expect(slashRows()[0]).toHaveTextContent("/zulu");
});

test("a failed SDK refresh preserves the original denial and a later session update frees the indicator cache", async () => {
  conversation();
  const tokens: (string | null)[] = [];
  context.mocks.http.get(
    "*" + chatThreadsContract.indicators.path,
    ({ request }) => {
      tokens.push(request.headers.get("authorization"));
      if (request.headers.get("authorization") === "Bearer renewed") {
        return HttpResponse.json({ threads: {}, unreadAt: {} });
      }
      mockedClerk.sessionGetToken.mockImplementation((options) => {
        if (options?.skipCache) {
          return Promise.reject(new Error("Offline"));
        }
        return Promise.resolve("test-token");
      });
      return denied();
    },
  );
  const page = await startPage({ context, path: RUN_PATH });
  await expect(page.ready).rejects.toMatchObject({ status: 401 });
  expect(tokens).toStrictEqual(["Bearer test-token"]);
  mockedClerk.sessionGetToken.mockResolvedValue("renewed");
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  await waitFor(() => {
    expect(tokens).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
  });
  await screen.findByText("Release checks completed");
});

test("an expired draft save preserves the editor and only a new edit issues another save", async () => {
  conversation();
  const writes: string[] = [];
  context.mocks.http.put(
    "*" + chatThreadDraftContract.sync.path,
    async ({ request }) => {
      const raw = await request.text();
      writes.push(raw);
      if (writes.length === 1) {
        mockedClerk.sessionGetToken.mockResolvedValue("renewed");
        return denied();
      }
      const body = chatThreadDraftContract.sync.body.parse(JSON.parse(raw));
      return HttpResponse.json(nextDraftReceipt(body.sync, body.sent), {
        status: 200,
      });
    },
  );
  await setupPage({ context, path: RUN_PATH });
  const editor = await findComposerEditor();
  await fill(editor, "Initial notes");
  await waitFor(() => {
    expect(writes[0]).toContain("Initial notes");
  });
  expect(editor).toHaveTextContent("Initial notes");
  await fill(editor, "Revised notes");
  await waitFor(() => {
    expect(writes[1]).toContain("Revised notes");
  });
  expect(writes).toHaveLength(2);
  expect(editor).toHaveTextContent("Revised notes");
});

test("artifact directory sync recovers on an expired session and renders the updated artifact", async () => {
  mockArtifactCatalogViewport();
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const initial = artifact({
    id: "a0000000-0000-4000-a000-000000000901",
    title: "Initial brief.txt",
  });
  const updated = artifact({
    id: "a0000000-0000-4000-a000-000000000902",
    title: "Recovered release notes.txt",
  });
  const tokens: (string | null)[] = [];
  let expireNext = false;
  context.mocks.http.get(
    "*" + artifactSyncContract.read.path,
    ({ request }) => {
      if (!expireNext) {
        return HttpResponse.json(artifactSnapshot([initial]));
      }
      tokens.push(request.headers.get("authorization"));
      if (tokens.length === 1) {
        mockedClerk.sessionGetToken.mockImplementation((options) => {
          return Promise.resolve(options?.skipCache ? "renewed" : "test-token");
        });
        return denied();
      }
      return HttpResponse.json(artifactSnapshot([initial, updated]));
    },
  );
  await setupPage({ context, path: "/artifacts" });
  await expect(
    screen.findByText("Initial brief.txt"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription(artifactChangedTopic),
    ).toBeTruthy();
  });
  expireNext = true;
  context.mocks.ably.trigger(artifactChangedTopic);
  await expect(
    screen.findByText("Recovered release notes.txt"),
  ).resolves.toBeInTheDocument();
  expect(tokens).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
  expect(reports).toStrictEqual([]);
});
