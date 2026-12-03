import { utils as compoundUtils, write as writeCompoundFile } from "cfb";
import { HttpResponse } from "msw";
import { getRequestListener } from "@hono/node-server";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/contracts/artifact-google-drive";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { hostRoutes } from "../host";
import { artifactReferenceRoutes } from "../artifact-references";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import {
  GOOGLE_WORKSPACE_MIME_TYPES,
  type GoogleDriveUploadMode,
} from "@okouai/core/google-workspace-conversion";
import { chatThreadsArtifactsSyncRoutes } from "../chat-threads-artifacts-sync";
import {
  chatThreadConnectorSelectionContract,
  chatThreadsContract,
  chatThreadUsageContract,
  type ChatEvent,
  type ChatEventUsagePayload,
  type ChatThreadArtifactGoogleDriveSync,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";
import AdmZip from "adm-zip";
import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { createApp } from "../../../app-factory";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now, withMockNowForTest } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { webFileUrlRoutes } from "../web-file-url";
import {
  createBddApi,
  expectApiError,
  type ApiTestUser,
} from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveArtifactUpload,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
  mockGoogleWorkspaceReadback,
} from "./helpers/api-bdd-connectors";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { chatEventDisplayText } from "./helpers/chat-event";
import { readThreadMessagesAfterBackgroundWork } from "./helpers/chat-events-fixture";
import {
  docsImportFixture,
  uploadedDocsText,
} from "./helpers/docs-import-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicComputerUseHosts } from "./helpers/public-computer-use-hosts";
import { createPublicConnectorActor } from "./helpers/public-connector-actor";
import { createPublicFirewallFixture } from "./helpers/public-firewall-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
const TEST_APP_ROUTES = Object.freeze([...chatThreadRoutes]);

/**
 * CHAT-01 / CHAT-03: chat thread lifecycle beyond the mutation chain that
 * lives in chat-files.bdd.test.ts — event snapshots and read state, thread
 * detail model pins, create/delete cascades, search, thread artifacts with
 * Google Drive sync status.
 *
 * Most Given state is constructed through public APIs (Stripe-webhook
 * entitlement, personal model provider routes, Runner heartbeat/dispatch, sandbox
 * report webhooks, connector OAuth flows, and skills routes).
 * Targeted database checks are kept for migration and side-effect coverage
 * where the persisted row shape is the contract under test.
 */

const context = testContext();
const bdd = createBddApi(context);
const api = createRunsApi(context);
const chat = createChatFilesBddApi(context);
const webhooks = createWebhookCallbackApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const connectorsApi = createConnectorBddApi(context);
const routeMocks = createRouteMocks(context);
const DAY_MS = 24 * 60 * 60 * 1000;
function chatThreadConnectorSelectionsClient() {
  return setupApp({ context, routes: chatThreadRoutes })(
    chatThreadConnectorSelectionContract,
  );
}

function authHeaders(actor: ApiTestUser) {
  routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { authorization: "Bearer clerk-session" };
}

type UserMessage = Extract<
  ChatEvent,
  {
    eventType:
      | "input.prompt"
      | "input.automation"
      | "input.rejected"
      | "control.interrupt"
      | "control.revoke";
  }
>;
type AssistantMessage = Exclude<ChatEvent, UserMessage>;
type RunnerExecutionInput = Awaited<ReturnType<typeof api.executionInput>>;

interface EntitledChatActor {
  readonly actor: ApiTestUser;
  readonly runnerGroup: string;
  readonly providerId: string;
}

type EntitledChatActorWithoutRunner = Omit<EntitledChatActor, "runnerGroup">;

async function selectNativeClaudeModel(actor: ApiTestUser) {
  await api.updateUserModelPreference(actor, "claude-fable-5-1");
}

async function entitledChatActorWithoutRunner(): Promise<EntitledChatActorWithoutRunner> {
  const actor = bdd.user();
  chatCallbacks.acceptChatObjectStorage();
  api.acceptStorageDownloads();
  api.acceptTelemetryIngest();
  mockOptionalEnv("GCP_LLM_PROJECT_ID", undefined);
  chatCallbacks.disableVapid();
  await api.grantProEntitlement(actor);
  const { providerId } = await api.ensurePersonalSubscriptionModel(actor);
  // Thread lifecycle tests execute and complete a native-harness Run. Fable is
  // the permanently native Claude route now that Pi has no off switch.
  await selectNativeClaudeModel(actor);

  return { actor, providerId };
}

async function entitledChatActor(): Promise<EntitledChatActor> {
  const runnerGroup = await api.configureRunnerGroup();
  return {
    ...(await entitledChatActorWithoutRunner()),
    runnerGroup,
  };
}

async function sendChatRun(
  actor: ApiTestUser,
  body: {
    readonly prompt: string;
    readonly threadId?: string;
    readonly chatThreadSortEventId?: string;
    readonly model?: string | null;
  },
): Promise<{ readonly runId: string; readonly threadId: string }> {
  const { runId, threadId } = await chat.sendAndLaunch(actor, body);
  return { runId, threadId };
}

async function runExecution(
  runnerGroup: string,
  runId: string,
): Promise<{
  readonly execution: RunnerExecutionInput;
  readonly sandboxHeaders: { readonly authorization: string };
}> {
  await api.heartbeatRunner(runnerGroup);
  const execution = await api.executionInput(runId);
  return {
    execution,
    sandboxHeaders: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

/** Sandbox-scoped Okou token issued to the run, exposed via the execution environment. */
function okouTokenFromExecution(execution: RunnerExecutionInput): string {
  const token = execution.platformEnvironment.OKOU_TOKEN;
  if (!token || !token.startsWith("vm0_sandbox_")) {
    throw new Error(
      "Expected the execution platform environment to carry an OKOU_TOKEN",
    );
  }
  return token;
}

const waitForThreadMessages = readThreadMessagesAfterBackgroundWork.bind(
  null,
  chat,
);

async function waitForThreadEvents(
  actor: ApiTestUser,
  threadId: string,
  predicate: (events: readonly ChatEvent[]) => boolean,
) {
  let page: Awaited<ReturnType<typeof chat.listThreadEvents>> | undefined;
  await flushWaitUntilForTest();
  await expect(
    (async () => {
      page = await chat.listThreadEvents(actor, threadId);
      return predicate(page.events);
    })(),
  ).resolves.toBeTruthy();
  if (!page) {
    throw new Error(`Expected chat thread ${threadId} events to be readable`);
  }
  return page;
}

async function waitForRunStatus(
  actor: ApiTestUser,
  runId: string,
  status: "cancelled" | "completed" | "failed" | "pending" | "running",
): Promise<void> {
  await flushWaitUntilForTest();
  await expect(
    (async () => {
      const run = await api.readRun(actor, runId);
      return run.status;
    })(),
  ).resolves.toBe(status);
}

/**
 * Complete with native history and exitCode 0. Successful completion requires
 * the native session identity and output references.
 */
async function completeChatRunOk(
  runId: string,
  sandboxHeaders: { readonly authorization: string },
): Promise<void> {
  const stagedOutputEvents = chatCallbacks.consumeMockChatOutputEvents();
  if (stagedOutputEvents.length > 0) {
    await webhooks.requestAgentEvents(
      { runId, events: stagedOutputEvents },
      sandboxHeaders,
      [200],
    );
  }

  await webhooks.requestAgentComplete(
    {
      runId,
      exitCode: 0,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `bdd-cli-${runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
      ...(stagedOutputEvents.length === 0
        ? {}
        : {
            lastEventSequence: Math.max(
              ...stagedOutputEvents.map((event) => {
                return event.sequenceNumber;
              }),
            ),
          }),
    },
    sandboxHeaders,
    [200],
  );
}

async function cancelChatRun(actor: ApiTestUser, runId: string): Promise<void> {
  await api.requestCancelRun(actor, runId, [200]);
  await waitForRunStatus(actor, runId, "cancelled");
}

function assistantMessages(messages: readonly ChatEvent[]): AssistantMessage[] {
  return messages.filter((message): message is AssistantMessage => {
    return !isUserMessage(message);
  });
}

function userMessages(messages: readonly ChatEvent[]): UserMessage[] {
  return messages.filter(isUserMessage);
}

function isUserMessage(message: ChatEvent): message is UserMessage {
  switch (message.eventType) {
    case "input.prompt":
    case "input.automation":
    case "input.rejected":
    case "control.interrupt":
    case "control.revoke": {
      return true;
    }
    default: {
      return false;
    }
  }
}

async function settledUsageForRun(
  actor: ApiTestUser,
  threadId: string,
  runId: string,
): Promise<ChatEventUsagePayload | undefined> {
  const response = await accept(
    setupApp({ context, routes: chatThreadRoutes })(
      chatThreadUsageContract,
    ).read({
      headers: authHeaders(actor),
      params: { id: threadId },
      body: { runIds: [runId] },
    }),
    [200],
  );
  return response.body.runs.find((run) => {
    return run.runId === runId;
  })?.usage;
}

function stateFromAuthorizationUrl(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected connector authorization URL to include state");
  }
  return state;
}

async function threadEventPage(actor: ApiTestUser, sinceSeqId?: number) {
  const response = await chat.requestThreadEvents(
    actor,
    sinceSeqId === undefined ? {} : { sinceSeqId },
    [200],
  );
  expect(response.status).toBe(200);
  if (response.status !== 200) {
    throw new Error("Expected chat thread events to load");
  }
  return response.body;
}

async function expectExpiredThreadEventCursor(
  actor: ApiTestUser,
  sinceSeqId: number,
): Promise<void> {
  const response = await chat.requestThreadEvents(actor, { sinceSeqId }, [410]);
  expect(response.body).toStrictEqual({
    error: {
      message: "Chat thread events cursor has expired",
      code: "CHAT_THREAD_EVENTS_EXPIRED",
    },
  });
}

async function allThreadEvents(actor: ApiTestUser) {
  return (await threadEventPage(actor)).events;
}

async function driveStatus(
  actor: ApiTestUser,
  publicationId: string,
  chatThreadId: string,
) {
  const client = setupApp({ context, routes: artifactReferenceRoutes })(
    artifactReferencesContract,
  );
  return (
    await accept(
      client.driveStatus({
        headers: authHeaders(actor),
        params: { publicationId },
        query: { chatThreadId },
      }),
      [200],
    )
  ).body;
}

async function expectDriveStatusForFiles(
  actor: ApiTestUser,
  threadId: string,
  fileIds: readonly string[],
  expected: ChatThreadArtifactGoogleDriveSync,
): Promise<void> {
  for (const fileId of fileIds) {
    const status = await driveStatus(actor, fileId, threadId);
    expect(status.googleDriveSync).toStrictEqual(expected);
  }
}

/** Cheapest visible message writer: the no-credit send persists a searchable
 * user row plus a non-searchable output.error without creating a run. */
type NoCreditMessageBody = {
  readonly threadId?: string;
  readonly prompt: string;
  readonly userMessage?: UserMessageInputDocument;
};

async function sendNoCreditMessageResult(
  actor: ApiTestUser,
  body: NoCreditMessageBody,
): Promise<{ readonly threadId: string; readonly createdAt: number }> {
  // An unconfigured Auto workspace has no credits and needs no personal
  // subscription fixture to persist a rejected message for search assertions.
  const sent = await chat.requestSendEvent(actor, body, [201]);
  if (sent.status !== 201 || sent.body.createdAt === undefined) {
    throw new Error("Expected a no-credit send without a run");
  }
  const createdAt = Date.parse(sent.body.createdAt);
  if (!Number.isFinite(createdAt)) {
    throw new Error("Expected the no-credit send to return a timestamp");
  }
  // The background pick rejects the input for insufficient credits.
  await flushWaitUntilForTest();
  return { threadId: sent.body.threadId, createdAt };
}

async function sendNoCreditMessage(
  actor: ApiTestUser,
  body: NoCreditMessageBody,
): Promise<string> {
  return (await sendNoCreditMessageResult(actor, body)).threadId;
}

/**
 * Runs a full chat run (send, Runner execution, output publication + completion) so the
 * thread gains its run-finished marker through the production callback path.
 */
async function completeChatRunInThread(
  actor: ApiTestUser,
  args: {
    readonly threadId?: string;
    readonly prompt: string;
  },
): Promise<{ readonly runId: string; readonly threadId: string }> {
  const run = await sendChatRun(actor, {
    ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
    prompt: args.prompt,
  });
  const { sandboxToken } = await api.executionInput(run.runId);
  const sandboxHeaders = { authorization: `Bearer ${sandboxToken}` };
  chatCallbacks.mockChatOutputEvents([]);
  await completeChatRunOk(run.runId, sandboxHeaders);
  await flushWaitUntilForTest();
  await waitForThreadEvents(actor, run.threadId, (events) => {
    return events.some((event) => {
      return event.runId === run.runId && event.eventType === "run.completed";
    });
  });
  return run;
}

describe("CHAT-01 thread detail, create, and delete cascades", () => {
  it("rejects unauthenticated Clerk bearers", async () => {
    const app = createApp({ signal: context.signal, routes: TEST_APP_ROUTES });

    // A bearer that Clerk reports as unauthenticated is a plain 401, not a
    // crash on the session fall-through branch.
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const unauthenticated = await app.request("/api/chat-threads/snapshot", {
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(unauthenticated.status).toBe(401);
    const unauthenticatedBody = (await unauthenticated.json()) as {
      readonly error: { readonly code: string };
    };
    expect(unauthenticatedBody.error.code).toBe("UNAUTHORIZED");
  });

  it("allows execution agent tokens to sync their owner's snapshots and events", async () => {
    const owned = await publicChatActor(context);
    await owned.run(async () => {
      const { actor } = owned;
      const run = await owned.sendChatRun(actor, {
        prompt: "Read chat snapshots",
      });
      const execution = await owned.runExecution(run.runId);
      const apiClient = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      );
      const okouHeaders = {
        authorization: `Bearer ${okouTokenFromExecution(execution.execution)}`,
      };
      const snapshot = await accept(
        apiClient.snapshot({ headers: okouHeaders }),
        [200],
      );
      expect(snapshot.body).toStrictEqual({
        chatThreads: [],
        latestEventId: null,
        latestSeqId: null,
      });
      const events = await accept(
        apiClient.events({ headers: okouHeaders, query: {} }),
        [200],
      );
      expect(events.body.events).toContainEqual(
        expect.objectContaining({
          kind: "created",
          chatThreadId: run.threadId,
        }),
      );
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const sessionHeaders = { authorization: "Bearer clerk-session" };
      const ownerSnapshot = await accept(
        apiClient.snapshot({ headers: sessionHeaders }),
        [200],
      );
      const ownerEvents = await accept(
        apiClient.events({ headers: sessionHeaders, query: {} }),
        [200],
      );
      expect(snapshot.body).toStrictEqual(ownerSnapshot.body);
      expect(events.body).toStrictEqual(ownerEvents.body);
    });
  });

  it("requires a signed-in organization member to create a thread", async () => {
    const unauthenticated = await chat.requestCreateThread(
      null,
      { title: "no session" },
      [401],
    );
    expectApiError(unauthenticated.body);
    expect(unauthenticated.body.error.code).toBe("UNAUTHORIZED");

    const outsider = bdd.user();
    const actor = bdd.user();
    const created = await chat.requestCreateThread(
      actor,
      { title: "Member chat" },
      [201],
    );
    expect(created.status).toBe(201);

    const orgless = bdd.user({ orgId: null });
    const noOrg = await chat.requestCreateThread(
      orgless,
      { title: "no org" },
      [401],
    );
    expectApiError(noOrg.body);
    expect(noOrg.body.error.code).toBe("UNAUTHORIZED");

    await expect(allThreadEvents(outsider)).resolves.toStrictEqual([]);
  });

  it("returns chat thread snapshot and lifecycle events with cursor expiry", async () => {
    const actor = bdd.user();
    await api.ensurePersonalSubscriptionModel(actor);
    const createEventId = randomUUID();
    const renameEventId = randomUUID();
    const modelSelectionEventId = randomUUID();

    const emptySnapshot = await chat.getThreadSnapshot(actor);
    expect(emptySnapshot).toStrictEqual({
      chatThreads: [],
      latestEventId: null,
      latestSeqId: null,
    });

    const thread = await chat.createThread(actor, {
      title: "Initial event title",
      eventId: createEventId,
    });
    await chat.renameThread(
      actor,
      thread.id,
      "Renamed event title",
      renameEventId,
    );
    await chat.updateThreadModelSelection(
      actor,
      thread.id,
      "claude-sonnet-5-5",
      {
        eventId: modelSelectionEventId,
      },
    );

    const allEvents = await chat.requestThreadEvents(actor, {}, [200]);
    expect(allEvents.status).toBe(200);
    if (allEvents.status !== 200) {
      throw new Error("Expected chat thread events to load");
    }
    expect(allEvents.body.hasMore).toBeFalsy();
    expect(allEvents.body.events).toHaveLength(4);
    expect(
      allEvents.body.events.map((event) => {
        return event.seqId;
      }),
    ).toStrictEqual([1, 2, 3, 4]);
    expect(allEvents.body.events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: createEventId,
          kind: "created",
          chatThreadId: thread.id,
          title: "Initial event title",
          createdAt: expect.any(String),
        }),
        expect.objectContaining({
          id: renameEventId,
          kind: "renamed",
          chatThreadId: thread.id,
          title: "Renamed event title",
          createdAt: expect.any(String),
        }),
        expect.objectContaining({
          id: modelSelectionEventId,
          kind: "model_selection_updated",
          chatThreadId: thread.id,
          title: null,
          selectedModel: "claude-sonnet-5-5",
          createdAt: expect.any(String),
        }),
        expect.objectContaining({
          kind: "service_tier_updated",
          chatThreadId: thread.id,
          serviceTier: null,
          createdAt: expect.any(String),
        }),
      ]),
    );

    const modelSelectionEvent = allEvents.body.events.find((event) => {
      return event.id === modelSelectionEventId;
    });
    const serviceTierEvent = allEvents.body.events.find((event) => {
      return event.kind === "service_tier_updated";
    });
    if (
      !modelSelectionEvent ||
      modelSelectionEvent.seqId === undefined ||
      !serviceTierEvent ||
      serviceTierEvent.seqId === undefined
    ) {
      throw new Error("Expected model selection event pair");
    }
    expect(serviceTierEvent.createdAt).toBe(modelSelectionEvent.createdAt);
    expect(serviceTierEvent.seqId).toBe(modelSelectionEvent.seqId + 1);
    const afterCollidingTimestamp = await chat.requestThreadEvents(
      actor,
      { sinceSeqId: modelSelectionEvent.seqId },
      [200],
    );
    expect(afterCollidingTimestamp.status).toBe(200);
    if (afterCollidingTimestamp.status !== 200) {
      throw new Error("Expected colliding timestamp cursor page to load");
    }
    expect(afterCollidingTimestamp.body.events).toStrictEqual([
      serviceTierEvent,
    ]);

    const createEvent = allEvents.body.events.find((event) => {
      return event.id === createEventId;
    });
    if (!createEvent) {
      throw new Error("Expected created thread event");
    }

    const afterCreate = await chat.requestThreadEvents(
      actor,
      { sinceSeqId: createEvent.seqId },
      [200],
    );
    expect(afterCreate.status).toBe(200);
    if (afterCreate.status !== 200) {
      throw new Error("Expected chat thread events after cursor to load");
    }
    expect(afterCreate.body.events).toHaveLength(3);
    expect(afterCreate.body.events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ id: renameEventId }),
        expect.objectContaining({ id: modelSelectionEventId }),
        expect.objectContaining({ kind: "service_tier_updated" }),
      ]),
    );

    const expired = await chat.requestThreadEvents(
      actor,
      { sinceSeqId: 999_999 },
      [410],
    );
    expect(expired.body).toStrictEqual({
      error: {
        message: "Chat thread events cursor has expired",
        code: "CHAT_THREAD_EVENTS_EXPIRED",
      },
    });
  });

  it("keeps no-snapshot cursors anchored to real scoped rows", async () => {
    const actor = bdd.user();
    await api.ensurePersonalSubscriptionModel(actor);
    const firstEventId = randomUUID();
    const thread = await chat.createThread(actor, {
      title: "No-snapshot cursor thread",
      eventId: firstEventId,
    });
    const [firstEvent] = await allThreadEvents(actor);
    if (!firstEvent || firstEvent.id !== firstEventId) {
      throw new Error("Expected the initial chat-thread lifecycle event");
    }

    await expect(
      threadEventPage(actor, firstEvent.seqId),
    ).resolves.toStrictEqual({ events: [], hasMore: false });

    // Reusing the event ID commits the reserved sequence without inserting a
    // second event, matching an allocation gap from a failed/idempotent write.
    await chat.renameThread(
      actor,
      thread.id,
      "Reserve a lifecycle event gap",
      firstEventId,
    );
    await expectExpiredThreadEventCursor(actor, firstEvent.seqId + 1);
  });

  it("preserves member threads across sidebar event replay", async () => {
    const actor = bdd.user();
    await api.ensurePersonalSubscriptionModel(actor);

    const removedThreads = await Promise.all(
      ["First deleted thread", "Second deleted thread"].map(async (title) => {
        return await chat.createThread(actor, {
          title,
        });
      }),
    );
    const keptThread = await chat.createThread(actor, {
      title: "Retained sidebar thread",
    });
    const initialEvents = await allThreadEvents(actor);
    const before = {
      chatThreads: replayChatThreadEvents([], initialEvents),
      latestSeqId: initialEvents.at(-1)?.seqId,
    };
    expect(before.chatThreads).toHaveLength(3);
    if (before.latestSeqId === undefined) {
      throw new Error("Expected a sidebar lifecycle cursor");
    }

    chat.mockObjectStorageObjectsExist();
    // The App renders its list from the snapshot plus this external event API.
    const tail = await threadEventPage(actor, before.latestSeqId);
    expect(tail.events).toStrictEqual([]);
    expect(tail.hasMore).toBeFalsy();
    expect(
      new Set(
        before.chatThreads.map((thread) => {
          return thread.id;
        }),
      ),
    ).toStrictEqual(
      new Set(
        [...removedThreads, keptThread].map((thread) => {
          return thread.id;
        }),
      ),
    );
    for (const thread of removedThreads) {
      expect(
        (await chat.requestReadThread(actor, thread.id, [200])).status,
      ).toBe(200);
    }
  });

  it("touches thread sort from existing direct user sends and run-finished markers", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    const directSendSortEventId = randomUUID();
    const thread = await chat.createThread(actor, {
      title: "Existing sort touch thread",
    });
    await flushWaitUntilForTest();
    context.mocks.ably.publish.mockClear();
    const eventsAtRefresh: Awaited<ReturnType<typeof allThreadEvents>>[] = [];
    context.mocks.ably.publish.mockImplementation(async (topic) => {
      if (topic === "threadListChanged") {
        eventsAtRefresh.push(await allThreadEvents(actor));
      }
    });

    const run = await sendChatRun(actor, {
      threadId: thread.id,
      prompt: "move this thread when I send it",
      chatThreadSortEventId: directSendSortEventId,
    });
    await waitForThreadMessages(actor, run.threadId, (messages) => {
      return userMessages(messages).some((message) => {
        return (
          chatEventDisplayText(message) === "move this thread when I send it"
        );
      });
    });
    await flushWaitUntilForTest();
    expect(
      context.mocks.ably.publish.mock.calls.filter(([topic]) => {
        return topic === `chatThreadMessageCreated:${thread.id}`;
      }),
    ).toHaveLength(1);
    expect(eventsAtRefresh).toHaveLength(1);
    expect(eventsAtRefresh[0]).toContainEqual(
      expect.objectContaining({
        id: directSendSortEventId,
        chatThreadId: thread.id,
        kind: "sort_touched",
      }),
    );
    context.mocks.ably.publish.mockResolvedValue(undefined);

    let sortTouches = (await allThreadEvents(actor)).filter((event) => {
      return (
        event.chatThreadId === run.threadId && event.kind === "sort_touched"
      );
    });
    expect(sortTouches).toHaveLength(1);
    expect(sortTouches[0]?.id).toBe(directSendSortEventId);

    const execution = await runExecution(runnerGroup, run.runId);
    await completeChatRunOk(run.runId, execution.sandboxHeaders);
    await waitForThreadMessages(actor, run.threadId, (messages) => {
      return assistantMessages(messages).some((message) => {
        return (
          message.eventType === "run.completed" &&
          message.runId === run.runId &&
          message.runLifecycleEvent === "completed"
        );
      });
    });
    await flushWaitUntilForTest();

    sortTouches = (await allThreadEvents(actor)).filter((event) => {
      return (
        event.chatThreadId === run.threadId && event.kind === "sort_touched"
      );
    });
    expect(sortTouches).toHaveLength(2);
  }, 90_000);
  it("rejects explicit thread models without the member's subscription", async () => {
    const { actor } = await entitledChatActor();
    await api.updateUserModelPreference(actor, "claude-opus-5-5");

    const rejectedThreadId = randomUUID();
    const rejectedCreate = await chat.requestCreateThread(
      actor,
      {
        clientThreadId: rejectedThreadId,
        model: "gpt-6-astra",
      },
      [400],
    );
    expectApiError(rejectedCreate.body);
    expect(rejectedCreate.body.error.message).toBe(
      "Select Auto or a model from your connected personal subscription",
    );
    await chat.requestReadThread(actor, rejectedThreadId, [404]);

    const thread = await chat.createThread(actor, {
      model: "claude-opus-5-5",
    });
    const rejectedUpdate = await chat.requestUpdateThreadModelSelection(
      actor,
      thread.id,
      "gpt-6-astra",
      [400],
    );
    expectApiError(rejectedUpdate.body);
    expect(rejectedUpdate.body.error.message).toBe(
      "Select Auto or a model from your connected personal subscription",
    );
  }, 90_000);

  it("rejects the internal Auto run model as a thread selection", async () => {
    const { actor } = await entitledChatActorWithoutRunner();

    const rejectedThreadId = randomUUID();
    const rejectedCreate = await chat.requestCreateThread(
      actor,
      { clientThreadId: rejectedThreadId, model: "okou-1.0" },
      [400],
    );
    expectApiError(rejectedCreate.body);
    await chat.requestReadThread(actor, rejectedThreadId, [404]);

    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    const rejectedUpdate = await chat.requestUpdateThreadModelSelection(
      actor,
      thread.id,
      "okou-1.0",
      [400],
    );
    expectApiError(rejectedUpdate.body);
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({ selectedModel: "claude-fable-5-1" });
  }, 90_000);

  it("creates a thread without a model as Auto when the member has no preference", async () => {
    const actor = bdd.user();
    const eventId = randomUUID();
    const created = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({
        headers: authHeaders(actor),
        body: { eventId },
      }),
      [201],
    );
    expect(created.body.selectedModel).toBe("auto");
    await expect(
      chat.readThreadMetadata(actor, created.body.id),
    ).resolves.toMatchObject({ selectedModel: "auto" });
    await expect(allThreadEvents(actor)).resolves.toContainEqual(
      expect.objectContaining({
        id: eventId,
        kind: "created",
        chatThreadId: created.body.id,
        selectedModel: "auto",
      }),
    );
  });

  it.each([null, "auto"])(
    "stores canonical Auto intent %s for limited-free-1 workspaces",
    async (model) => {
      const fixture = createPublicFirewallFixture(context);
      await fixture.run(async () => {
        await api.configureRunnerGroup();
        chatCallbacks.acceptChatObjectStorage();
        api.acceptStorageDownloads();
        api.acceptTelemetryIngest();
        mockOptionalEnv("OPENROUTER_API_KEY", undefined);
        chatCallbacks.disableVapid();
        const actor = fixture.actor;
        const subscription = await fixture.fund();
        await api.ensurePersonalSubscriptionModel(actor);
        await selectNativeClaudeModel(actor);

        const billingStatus = await api.readBillingStatus(actor);
        await createWebhookCallbackApi(context).postStripeEvent(
          {
            type: "customer.subscription.deleted",
            data: {
              object: {
                id: subscription.subscriptionId,
                customer: subscription.customerId,
                status: "canceled",
                metadata: {},
                items: { data: [{ price: { id: "price_bdd_pro" } }] },
              },
            },
          },
          [200],
        );
        await flushWaitUntilForTest();
        await expect(api.readBillingStatus(actor)).resolves.toMatchObject({
          tier: "limited-free-1",
          status: "active",
          credits: billingStatus.credits,
        });
        const thread = await chat.createThread(actor, {
          model,
          title: "limited free model pin",
        });
        expect(thread.title).toBe("limited free model pin");
        await chat.updateThreadModelSelection(actor, thread.id, model);
        await expect(
          chat.readThreadMetadata(actor, thread.id),
        ).resolves.toMatchObject({ selectedModel: "auto" });
      });
    },
    90_000,
  );

  it("updates the Computer Use host binding on a chat thread", async () => {
    const hosts = createPublicComputerUseHosts(context);
    const owned = createPublicConnectorActor(context, {
      beforeWorkspaceCleanup: hosts.cleanup,
    });
    const { actor } = owned;
    await owned.run(() => {
      return bdd.completeOnboarding(actor);
    });
    await owned.run(() => {
      return api.ensurePersonalSubscriptionModel(actor);
    });

    const thread = await owned.run(() => {
      return chat.createThread(actor, {
        title: "Computer Use",
      });
    });

    const host = await hosts.start(actor, owned.run);
    await owned.run(() => {
      return chat.updateThreadComputerUseHost(actor, thread.id, host.hostId);
    });

    const missingHost = await owned.run(() => {
      return chat.requestUpdateThreadComputerUseHost(
        actor,
        thread.id,
        randomUUID(),
        [404],
      );
    });
    expectApiError(missingHost.body);
    expect(missingHost.body.error.message).toBe("Computer-use host not found");

    const peer = bdd.user({ orgId: actor.orgId });
    const peerUpdate = await owned.run(() => {
      return chat.requestUpdateThreadComputerUseHost(
        peer,
        thread.id,
        host.hostId,
        [404],
      );
    });
    expectApiError(peerUpdate.body);
    expect(peerUpdate.body.error.message).toBe("Chat thread not found");

    await owned.run(() => {
      return chat.updateThreadComputerUseHost(actor, thread.id, null);
    });

    const hostEvents = (
      await owned.run(() => {
        return allThreadEvents(actor);
      })
    ).filter((event) => {
      return (
        event.chatThreadId === thread.id &&
        event.kind === "computer_use_host_updated"
      );
    });
    expect(hostEvents).toHaveLength(2);
    expect(
      hostEvents.map((event) => {
        return event.computerUseHostId;
      }),
    ).toStrictEqual([host.hostId, null]);

    const missingThread = await owned.run(() => {
      return chat.requestUpdateThreadComputerUseHost(
        actor,
        randomUUID(),
        null,
        [404],
      );
    });
    expectApiError(missingThread.body);
    expect(missingThread.body.error.message).toBe("Chat thread not found");
  });

  it("cancels in-flight runs and cascades schedules when a thread is deleted", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    const peer = bdd.user({ orgId: actor.orgId });

    const unauthenticated = await chat.requestDeleteThread(
      null,
      randomUUID(),
      [401],
    );
    expectApiError(unauthenticated.body);
    expect(unauthenticated.body.error.code).toBe("UNAUTHORIZED");

    const unknown = await chat.requestDeleteThread(actor, randomUUID(), [404]);
    expectApiError(unknown.body);
    expect(unknown.body.error).toStrictEqual({
      message: "Chat thread not found",
      code: "NOT_FOUND",
    });

    // Main thread with a running Run.
    const main = await sendChatRun(actor, {
      prompt: "delete cascade anchor",
    });
    await api.heartbeatRunner(runnerGroup);
    await api.executionInput(main.runId);

    await expect(chat.listActiveChatThreadIds(actor)).resolves.toContain(
      main.threadId,
    );

    // A sibling thread whose run completes: terminal transition drops the
    // active-thread flag.
    const sibling = await sendChatRun(actor, {
      prompt: "sibling thread completes",
    });
    const siblingExecution = await runExecution(runnerGroup, sibling.runId);
    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(sibling.runId, siblingExecution.sandboxHeaders);

    await expect(chat.listActiveChatThreadIds(actor)).resolves.not.toContain(
      sibling.threadId,
    );

    // A third thread with its own pending run must survive the delete.
    const other = await sendChatRun(actor, {
      prompt: "other thread stays active",
    });

    const peerDelete = await chat.requestDeleteThread(
      peer,
      main.threadId,
      [404],
    );
    expectApiError(peerDelete.body);
    expect(peerDelete.body.error.code).toBe("NOT_FOUND");
    await expect(chat.readThread(actor, main.threadId)).resolves.toStrictEqual({
      lastReadAt: null,
      cancellationRecoveryPending: false,
    });

    context.mocks.ably.publish.mockClear();
    const deleted = await chat.requestDeleteThread(actor, main.threadId, [204]);
    expect(deleted.body).toBeUndefined();
    await flushWaitUntilForTest();
    expect(context.mocks.ably.publish).toHaveBeenCalledWith("cancel", {
      runId: main.runId,
      mode: "hard",
    });

    expect((await api.readRun(actor, main.runId)).status).toBe("cancelled");
    expect((await api.readRun(actor, sibling.runId)).status).toBe("completed");
    expect((await api.readRun(actor, other.runId)).status).toBe("running");

    const goneRead = await chat.requestReadThread(actor, main.threadId, [404]);
    expectApiError(goneRead.body);
    await expect(allThreadEvents(actor)).resolves.toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          kind: "deleted",
          chatThreadId: main.threadId,
        }),
      ]),
    );

    await cancelChatRun(actor, other.runId);
  }, 120_000);
});

describe("CHAT-01 chat thread read state", () => {
  it("lists unread agent and thread indicators", async () => {
    const { actor: owner, runnerGroup } = await entitledChatActor();

    const unauthenticated = await chat.requestIndicators(null, [401]);
    expectApiError(unauthenticated.body);
    expect(unauthenticated.body.error.code).toBe("UNAUTHORIZED");
    const orgless = await chat.requestIndicators(
      bdd.user({ orgId: null }),
      [401],
    );
    expectApiError(orgless.body);
    expect(orgless.body.error.code).toBe("UNAUTHORIZED");

    const peer = bdd.user({ orgId: owner.orgId });
    await bdd.completeOnboarding(peer);
    if (!peer.orgId) {
      throw new Error("Expected an organization-scoped peer");
    }

    await api.ensurePersonalSubscriptionModel(peer);
    await selectNativeClaudeModel(peer);

    const peerRun = await completeChatRunInThread(peer, {
      prompt: "peer unread thread stays isolated",
    });

    const sameUserOtherOrg = bdd.user({ userId: owner.userId });
    await api.grantProEntitlement(sameUserOtherOrg);
    await api.ensurePersonalSubscriptionModel(sameUserOtherOrg);
    await selectNativeClaudeModel(sameUserOtherOrg);

    const otherOrgRun = await completeChatRunInThread(sameUserOtherOrg, {
      prompt: "other org unread thread stays isolated",
    });

    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual(
      [],
    );
    await expect(chat.listUnreadChatThreadIds(peer)).resolves.toStrictEqual([
      peerRun.threadId,
    ]);
    await expect(
      chat.listUnreadChatThreadIds(sameUserOtherOrg),
    ).resolves.toStrictEqual([otherOrgRun.threadId]);

    // An active Run keeps its thread out of the unread aggregate
    // until it completes and leaves a run-finished marker.
    const activeRun = await sendChatRun(owner, {
      prompt: "unread aggregate with active run",
    });
    const activeExecution = await runExecution(runnerGroup, activeRun.runId);
    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual(
      [],
    );

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(activeRun.runId, activeExecution.sandboxHeaders);
    await flushWaitUntilForTest();
    await waitForThreadEvents(owner, activeRun.threadId, (events) => {
      return events.some((event) => {
        return (
          event.runId === activeRun.runId && event.eventType === "run.completed"
        );
      });
    });
    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual([
      activeRun.threadId,
    ]);
    context.mocks.ably.publish.mockClear();
    context.mocks.ably.channelGet.mockClear();
    const firstRead = await chat.markThreadRead(owner, activeRun.threadId);
    expect(context.mocks.ably.channelGet.mock.calls).toStrictEqual([
      [`user-org:${owner.userId}:${owner.orgId}`],
    ]);
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "chatThreadReadCursorUpdated",
      {
        threadId: activeRun.threadId,
        lastReadAt: firstRead.lastReadAt,
      },
    );
    context.mocks.ably.publish.mockClear();
    const repeatedRead = await chat.markThreadRead(owner, activeRun.threadId);
    expect(repeatedRead.lastReadAt).toBe(firstRead.lastReadAt);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();
    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual(
      [],
    );

    const runA = await completeChatRunInThread(owner, {
      prompt: "unread aggregate A",
    });
    const runB = await completeChatRunInThread(owner, {
      prompt: "unread aggregate B",
    });

    expect(new Set(await chat.listUnreadChatThreadIds(owner))).toStrictEqual(
      new Set([runA.threadId, runB.threadId]),
    );

    await chat.markThreadRead(owner, runA.threadId);
    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual([
      runB.threadId,
    ]);

    await chat.markThreadRead(owner, runB.threadId);
    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual(
      [],
    );
  }, 120_000);

  it("does not let a muted thread hide another unread thread under the same agent", async () => {
    const { actor } = await entitledChatActor();
    const muted = await completeChatRunInThread(actor, {
      prompt: "Muted unread task",
    });
    const other = await completeChatRunInThread(actor, {
      prompt: "Unmuted unread task",
    });
    await chat.requestSetThreadMuted(actor, muted.threadId, true, [204]);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      other.threadId,
    ]);
    await chat.markThreadRead(actor, other.threadId);
    await chat.requestSetThreadMuted(actor, muted.threadId, false, [204]);
    await expect(chat.listUnreadChatThreadIds(actor)).resolves.toStrictEqual([
      muted.threadId,
    ]);
  });

  it("lists active thread ids without hiding the agent's unread state", async () => {
    const { actor: owner, runnerGroup } = await entitledChatActor();
    const peer = bdd.user({ orgId: owner.orgId });
    await bdd.completeOnboarding(peer);
    const sameUserOtherOrg = bdd.user({ userId: owner.userId });
    await api.grantProEntitlement(sameUserOtherOrg);
    await api.ensurePersonalSubscriptionModel(sameUserOtherOrg);
    await api.ensurePersonalSubscriptionModel(peer, {
      model: "claude-fable-5-1",
    });

    // A completed run's thread must not appear in the active list. Run it
    // first so the pro-tier concurrency slots stay free for the runs below.
    const completedRun = await completeChatRunInThread(owner, {
      prompt: "terminal completed thread",
    });

    // Peer-user and cross-org active runs must not leak into the owner list.
    await sendChatRun(peer, {
      prompt: "peer active thread",
    });
    await sendChatRun(sameUserOtherOrg, {
      prompt: "other org active thread",
    });

    // Owner: one running Run and one send over the org concurrency
    // cap, which admits as a queued run.
    const runningRun = await sendChatRun(owner, {
      prompt: "active running thread",
    });
    const runningExecution = await runExecution(runnerGroup, runningRun.runId);
    const queuedRun = await sendChatRun(owner, {
      prompt: "active queued thread",
    });

    expect(new Set(await chat.listActiveChatThreadIds(owner))).toStrictEqual(
      new Set([runningRun.threadId, queuedRun.threadId]),
    );
    await expect(chat.listIndicators(owner)).resolves.toStrictEqual({
      threads: {
        [completedRun.threadId]: "unread",
        [runningRun.threadId]: "active",
        [queuedRun.threadId]: "active",
      },
      unreadAt: { [completedRun.threadId]: expect.any(String) },
    });

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(runningRun.runId, runningExecution.sandboxHeaders);
    await flushWaitUntilForTest();
    await waitForThreadEvents(owner, runningRun.threadId, (events) => {
      return events.some((event) => {
        return (
          event.runId === runningRun.runId &&
          event.eventType === "run.completed"
        );
      });
    });

    expect(new Set(await chat.listActiveChatThreadIds(owner))).toStrictEqual(
      new Set([queuedRun.threadId]),
    );
    await expect(chat.listIndicators(owner)).resolves.toStrictEqual({
      threads: {
        [completedRun.threadId]: "unread",
        [runningRun.threadId]: "unread",
        [queuedRun.threadId]: "active",
      },
      unreadAt: {
        [completedRun.threadId]: expect.any(String),
        [runningRun.threadId]: expect.any(String),
      },
    });
  }, 120_000);

  it("limits unified unread indicators to seven days without limiting active threads", async () => {
    const { actor } = await entitledChatActor();
    const currentTime = now();

    await withMockNowForTest(currentTime, async () => {
      mockNow(currentTime - 7 * DAY_MS - 1);
      await completeChatRunInThread(actor, {
        prompt: "expired unread indicator",
      });

      mockNow(currentTime);
      const recentRun = await completeChatRunInThread(actor, {
        prompt: "recent unread indicator",
      });

      mockNow(currentTime - 7 * DAY_MS - 1);
      const activeRun = await sendChatRun(actor, {
        prompt: "old active indicator",
      });

      mockNow(currentTime);
      await expect(chat.listIndicators(actor)).resolves.toStrictEqual({
        threads: {
          [recentRun.threadId]: "unread",
          [activeRun.threadId]: "active",
        },
        unreadAt: { [recentRun.threadId]: expect.any(String) },
      });
    });
  }, 120_000);

  it("returns the 50 newest unread indicators across the organization", async () => {
    const { actor } = await entitledChatActor();

    const firstCompletedAt = now() - 60_000;

    await withMockNowForTest(firstCompletedAt, async () => {
      const runs: { readonly runId: string; readonly threadId: string }[] = [];
      for (let index = 0; index < 51; index += 1) {
        mockNow(firstCompletedAt + index * 1000);
        runs.push(
          await completeChatRunInThread(actor, {
            prompt: `bounded unread indicator ${index}`,
          }),
        );
      }

      mockNow(firstCompletedAt + 60_000);
      const indicators = await chat.listIndicators(actor);
      if (!indicators.unreadAt) {
        throw new Error("Expected unread timestamps from the current API");
      }
      expect(Object.keys(indicators.threads)).toHaveLength(50);
      expect(Object.keys(indicators.unreadAt)).toHaveLength(50);
      for (const run of runs.slice(1)) {
        expect(indicators.threads[run.threadId]).toBe("unread");
        expect(indicators.unreadAt[run.threadId]).toStrictEqual(
          expect.any(String),
        );
      }
    });
  }, 240_000);

  it("marks all unread chat threads for the current member", async () => {
    const { actor: owner } = await entitledChatActor();

    const firstRunA = await completeChatRunInThread(owner, {
      prompt: "mark all read A one",
    });
    const secondRunA = await completeChatRunInThread(owner, {
      prompt: "mark all read A two",
    });
    const runB = await completeChatRunInThread(owner, {
      prompt: "mark all read B",
    });

    expect(new Set(await chat.listUnreadChatThreadIds(owner))).toStrictEqual(
      new Set([firstRunA.threadId, secondRunA.threadId, runB.threadId]),
    );

    context.mocks.ably.publish.mockClear();
    context.mocks.ably.channelGet.mockClear();
    await chat.markAllThreadsRead(owner);
    expect(context.mocks.ably.channelGet.mock.calls).toStrictEqual([
      [`user-org:${owner.userId}:${owner.orgId}`],
    ]);
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "chatIndicatorsChanged",
      null,
    );
    context.mocks.ably.publish.mockClear();
    await chat.markAllThreadsRead(owner);
    expect(context.mocks.ably.publish).not.toHaveBeenCalled();

    await expect(chat.listUnreadChatThreadIds(owner)).resolves.toStrictEqual(
      [],
    );
  }, 120_000);

  it("tails thread event rows after a sequence cursor", async () => {
    const owner = bdd.user();
    bdd.acceptStorageWrites();

    const threadId = await sendNoCreditMessage(owner, {
      prompt: "cursor round one",
    });
    await sendNoCreditMessage(owner, {
      threadId,
      prompt: "cursor round two",
    });

    const full = await chat.listThreadEvents(owner, threadId);
    expect(
      full.events.map((event) => {
        return [event.eventType, event.content] as const;
      }),
    ).toStrictEqual([
      ["input.prompt", null],
      ["input.rejected", null],
      ["output.error", expect.stringContaining("Insufficient credits")],
      ["input.prompt", null],
      ["input.rejected", null],
      ["output.error", expect.stringContaining("Insufficient credits")],
    ]);
    expect(full.events.map(chatEventDisplayText)).toStrictEqual([
      "cursor round one",
      "cursor round one",
      expect.stringContaining("Insufficient credits"),
      "cursor round two",
      "cursor round two",
      expect.stringContaining("Insufficient credits"),
    ]);
    const seqIds = full.events.map((message) => {
      return message.seqId;
    });
    expect(seqIds).toStrictEqual(
      [...seqIds].sort((left, right) => {
        return left - right;
      }),
    );
    expect(new Set(seqIds).size).toBe(seqIds.length);
    const [
      firstQueuedUserMessage,
      ,
      firstAssistantMessage,
      secondQueuedUserMessage,
      secondReplacementMessage,
      secondAssistantMessage,
    ] = full.events;
    if (
      !firstQueuedUserMessage ||
      !firstAssistantMessage ||
      !secondQueuedUserMessage ||
      !secondReplacementMessage ||
      !secondAssistantMessage
    ) {
      throw new Error("Expected six messages across the two sends");
    }
    const firstQueuedUser = firstQueuedUserMessage.id;
    const secondQueuedUser = secondQueuedUserMessage.id;
    const secondReplacement = secondReplacementMessage.id;
    const secondAssistant = secondAssistantMessage.id;
    const firstAssistantSeqId = firstAssistantMessage.seqId;
    expect(full.events[1]).toMatchObject({
      eventType: "input.rejected",
      error: "insufficient_credits",
      revokesEventId: firstQueuedUser,
    });
    expect(full.events[4]).toMatchObject({
      eventType: "input.rejected",
      error: "insufficient_credits",
      revokesEventId: secondQueuedUser,
    });

    // Raw-row tailing is strictly after the cursor.
    const since = await chat.listThreadEvents(owner, threadId, {
      sinceEventId: firstAssistantMessage.id,
      sinceSeqId: firstAssistantSeqId,
    });
    expect(
      since.events.map((message) => {
        return message.id;
      }),
    ).toStrictEqual([secondQueuedUser, secondReplacement, secondAssistant]);
  }, 30_000);
});

describe("CHAT-03 run usage events", () => {
  it("reads zero-credit usage and omits runs without settled usage", async () => {
    const { actor, runnerGroup } = await entitledChatActor();

    const agentRun = await sendChatRun(actor, {
      prompt: "record zero-credit usage",
    });
    const { sandboxHeaders: okouSandboxHeaders } = await runExecution(
      runnerGroup,
      agentRun.runId,
    );
    await webhooks.requestAgentUsageEvent(
      {
        runId: agentRun.runId,
        events: [
          {
            idempotencyKey: randomUUID(),
            kind: "connector",
            provider: `missing-${randomUUID().slice(0, 8)}`,
            category: "api_request",
            quantity: 1,
          },
        ],
      },
      okouSandboxHeaders,
      [200],
    );
    await completeChatRunOk(agentRun.runId, okouSandboxHeaders);
    await flushWaitUntilForTest();

    await expect(
      settledUsageForRun(actor, agentRun.threadId, agentRun.runId),
    ).resolves.toMatchObject({
      version: 1,
      totalCredits: 0,
      breakdown: [
        {
          kind: "connector",
          credits: 0,
          providers: [expect.objectContaining({ credits: 0 })],
        },
      ],
    });

    // A run with no usage has no monetary receipt; it must not inherit another
    // run's amount merely because both belong to the same member.
    const quietRun = await sendChatRun(actor, {
      prompt: "complete without recording usage",
    });
    const { sandboxHeaders: quietSandboxHeaders } = await runExecution(
      runnerGroup,
      quietRun.runId,
    );
    await completeChatRunOk(quietRun.runId, quietSandboxHeaders);
    await flushWaitUntilForTest();
    await expect(
      settledUsageForRun(actor, quietRun.threadId, quietRun.runId),
    ).resolves.toBeUndefined();
    await expect(
      settledUsageForRun(actor, quietRun.threadId, agentRun.runId),
    ).resolves.toBeUndefined();
  }, 60_000);
});

describe("CHAT-01 chat search", () => {
  it("rejects search without an org session or the chat-event:read capability", async () => {
    const unauthenticated = await chat.requestSearchChat(
      null,
      "hello",
      {},
      [401],
    );
    expectApiError(unauthenticated.body);
    expect(unauthenticated.body.error.code).toBe("UNAUTHORIZED");

    const orgless = await chat.requestSearchChat(
      bdd.user({ orgId: null }),
      "hello",
      {},
      [401],
    );
    expectApiError(orgless.body);
    expect(orgless.body.error.code).toBe("UNAUTHORIZED");

    const owned = await publicChatActor(context);
    const source = await owned.sendChatRun(owned.actor, {
      prompt: "check sandbox search authorization",
    });
    const { execution } = await owned.runExecution(source.runId);
    await owned.run(async () => {
      const sandboxBearer = execution.sandboxToken;
      const forbidden = await chat.searchChatWithBearer(
        `Bearer ${sandboxBearer}`,
        "hello",
        [403],
      );
      expectApiError(forbidden.body);
      expect(forbidden.body.error.code).toBe("FORBIDDEN");
      expect(forbidden.body.error.message).toContain("chat-event:read");
    });
  });
});

describe("CHAT-03 thread artifacts and google drive status", () => {
  it.each(["hosted-site", "presentation-html"] as const)(
    "exports a hosted %s as an owned bundle to Google Drive",
    async (artifactKind) => {
      const owned = await publicChatActor(context);
      const { actor } = owned;
      mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
      const run = await owned.sendChatRun(actor, {
        prompt: "Create a hosted HTML artifact",
      });
      const execution = await owned.runExecution(run.runId);
      const objectStore = chatCallbacks.acceptChatObjectStorage();
      installHostedUploadTransport(context, objectStore);
      const index =
        '<!doctype html><link rel="stylesheet" href="/assets/style-5e0c7a94.css"><h1>Private report</h1>';
      const css = "h1 { color: green }";
      const bearer = `Bearer ${okouTokenFromExecution(execution.execution)}`;
      const prepared = await chat.prepareHostedSiteWithBearer(bearer, {
        site: `private-drive-${randomUUID().slice(0, 8)}`,
        title: "Private drive",
        artifactKind,
        spaFallback: false,
        files: [
          hostedTextFile("/index.html", index),
          hostedTextFile("/assets/style-5e0c7a94.css", css),
        ],
      });
      await uploadHostedTextFiles(prepared, {
        "/index.html": index,
        "/assets/style-5e0c7a94.css": css,
      });
      await chat.completeHostedSiteWithBearer(bearer, prepared.deploymentId);
      const catalog = await chat.listArtifactCatalog(actor, {
        chatThreadId: run.threadId,
      });
      const artifact = catalog.artifacts[0];
      if (!artifact) {
        throw new Error("Expected hosted artifact with a catalog id");
      }
      mockGoogleDriveConnectorOAuth();
      const start = await connectorsApi.startOauth(
        actor,
        "google-drive",
        "oauth",
      );
      await connectorsApi.completeOauthCallback("google-drive", {
        code: "drive-ok",
        state: stateFromAuthorizationUrl(start.authorizationUrl),
      });
      const upload = mockGoogleDriveArtifactUpload({
        id: "private-drive-file",
        name: "private-report.zip",
      });
      const synced = await chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifact.id,
        { chatThreadId: run.threadId, mode: "original" },
        [200],
      );
      expect(synced.body).toMatchObject({ id: "private-drive-file" });
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(
        "artifact:changed",
        { artifactId: artifact.id },
      );
      expect(upload.contentTypeHeaders).toStrictEqual(["application/zip"]);
      expect(upload.contentRangeHeaders[0]).toMatch(/^bytes 0-\d+\/\d+$/u);
      const zip = new AdmZip(Buffer.from(upload.bodies[0]!));
      expect(
        zip
          .getEntries()
          .map((entry) => {
            return entry.entryName;
          })
          .sort(),
      ).toStrictEqual(["assets/style-5e0c7a94.css", "index.html"]);
      expect(zip.readAsText("index.html")).toBe(index);
      expect(zip.readAsText("assets/style-5e0c7a94.css")).toBe(css);
      expect(
        objectStore.puts.filter((put) => {
          return put.key.startsWith("artifacts/");
        }),
      ).toStrictEqual([]);
    },
  );

  // The reported defect: a public deck is neither owner-private nor a
  // `hosted-site`, so the old condition uploaded its entry document alone.
  it("exports a public presentation deck to Google Drive as an owned bundle", async () => {
    const owned = await publicChatActor(context);
    const { actor } = owned;
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const run = await owned.sendChatRun(actor, {
      prompt: "Create a public HTML deck",
    });
    const execution = await owned.runExecution(run.runId);
    const objectStore = chatCallbacks.acceptChatObjectStorage();
    installHostedUploadTransport(context, objectStore);
    const index =
      '<!doctype html><link rel="stylesheet" href="/assets/deck-8c4a2f60.css"><h1>Deck</h1>';
    const css = "h1 { color: teal }";
    const bearer = `Bearer ${okouTokenFromExecution(execution.execution)}`;
    const prepared = await chat.prepareHostedSiteWithBearer(bearer, {
      site: `public-deck-${randomUUID().slice(0, 8)}`,
      title: "Public deck",
      artifactKind: "presentation-html",
      spaFallback: false,
      files: [
        hostedTextFile("/index.html", index),
        hostedTextFile("/assets/deck-8c4a2f60.css", css),
      ],
    });
    await uploadHostedTextFiles(prepared, {
      "/index.html": index,
      "/assets/deck-8c4a2f60.css": css,
    });
    await chat.completeHostedSiteWithBearer(bearer, prepared.deploymentId);
    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run.threadId,
    });
    const artifact = catalog.artifacts[0];
    if (!artifact) {
      throw new Error("Expected a public hosted artifact with a catalog id");
    }
    mockGoogleDriveConnectorOAuth();
    const start = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-ok",
      state: stateFromAuthorizationUrl(start.authorizationUrl),
    });
    const upload = mockGoogleDriveArtifactUpload({
      id: "public-deck-drive-file",
      name: "deck.zip",
    });
    await chat.requestUploadArtifactToGoogleDrive(
      actor,
      artifact.id,
      { chatThreadId: run.threadId, mode: "original" },
      [200],
    );

    expect(upload.contentTypeHeaders).toStrictEqual(["application/zip"]);
    expect(upload.contentRangeHeaders[0]).toMatch(/^bytes 0-\d+\/\d+$/u);
    const zip = new AdmZip(Buffer.from(upload.bodies[0]!));
    expect(
      zip
        .getEntries()
        .map((entry) => {
          return entry.entryName;
        })
        .sort(),
    ).toStrictEqual(["assets/deck-8c4a2f60.css", "index.html"]);
    expect(zip.readAsText("index.html")).toBe(index);
    expect(zip.readAsText("assets/deck-8c4a2f60.css")).toBe(css);
  });

  it("exports a self-contained hosted page to Google Drive as that page", async () => {
    const owned = await publicChatActor(context);
    const { actor } = owned;
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const run = await owned.sendChatRun(actor, {
      prompt: "Create a self-contained HTML artifact",
    });
    const execution = await owned.runExecution(run.runId);
    const objectStore = chatCallbacks.acceptChatObjectStorage();
    installHostedUploadTransport(context, objectStore);
    const index =
      "<!doctype html><style>h1{color:green}</style><h1>Report</h1>";
    const bearer = `Bearer ${okouTokenFromExecution(execution.execution)}`;
    const prepared = await chat.prepareHostedSiteWithBearer(bearer, {
      site: `single-page-${randomUUID().slice(0, 8)}`,
      title: "Single page",
      artifactKind: "presentation-html",
      spaFallback: false,
      files: [hostedTextFile("/index.html", index)],
    });
    await uploadHostedTextFiles(prepared, { "/index.html": index });
    await chat.completeHostedSiteWithBearer(bearer, prepared.deploymentId);
    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run.threadId,
    });
    const artifact = catalog.artifacts[0];
    if (!artifact) {
      throw new Error("Expected a hosted artifact with a catalog id");
    }
    mockGoogleDriveConnectorOAuth();
    const start = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-ok",
      state: stateFromAuthorizationUrl(start.authorizationUrl),
    });
    const upload = mockGoogleDriveArtifactUpload({
      id: "single-page-drive-file",
      name: "report.html",
    });
    await chat.requestUploadArtifactToGoogleDrive(
      actor,
      artifact.id,
      { chatThreadId: run.threadId, mode: "original" },
      [200],
    );

    expect(upload.contentTypeHeaders[0]).toContain("text/html");
    expect(Buffer.from(upload.bodies[0]!).toString("utf8")).toBe(index);
  });

  it("groups run uploads and reports google drive sync status", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    const objectStore = chatCallbacks.acceptChatObjectStorage();
    const peer = bdd.user({ orgId: actor.orgId });

    const run = await sendChatRun(actor, {
      prompt: "produce thread artifacts",
    });
    const { execution: receivedExecution, sandboxHeaders } = await runExecution(
      runnerGroup,
      run.runId,
    );
    const runBearer = `Bearer ${okouTokenFromExecution(receivedExecution)}`;

    const unauthenticated = await chat.requestListThreadArtifacts(
      null,
      run.threadId,
      [401],
    );
    expectApiError(unauthenticated.body);
    const crossUser = await chat.requestListThreadArtifacts(
      peer,
      run.threadId,
      [404],
    );
    expectApiError(crossUser.body);
    expect(crossUser.body.error.code).toBe("NOT_FOUND");

    // Two uploads recorded under the run through its sandbox-scoped token.
    // The csv complete omits contentType so the route infers it from the key.
    const csvId = randomUUID();
    const pdfId = randomUUID();
    objectStore.addObject({
      bucket: "test-user-artifacts",
      key: `artifacts/${actor.userId}/${csvId}/data.csv`,
      size: 2048,
    });
    objectStore.addObject({
      bucket: "test-user-artifacts",
      key: `artifacts/${actor.userId}/${pdfId}/report.pdf`,
      size: 512,
    });
    await chat.completeUploadWithBearer(runBearer, { id: csvId }, [200]);
    await chat.completeUploadWithBearer(runBearer, { id: pdfId }, [200]);

    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run.threadId,
    });
    expect(catalog.artifacts).toHaveLength(2);
    expect(
      catalog.artifacts
        .map((item) => {
          return item.title;
        })
        .sort(),
    ).toStrictEqual(["data.csv", "report.pdf"]);
    await expectDriveStatusForFiles(actor, run.threadId, [csvId, pdfId], {
      status: "disconnected",
      recovery: { action: "connect" },
    });

    // Uploading requires a Drive account enabled in this Chat.
    const noConnector = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      await chat.resolveCatalogArtifactId(actor, run.threadId, csvId),
      { chatThreadId: run.threadId, mode: "original" },
      [400],
    );
    expectApiError(noConnector.body);
    expect(noConnector.body.error.message).toBe(
      "Google Drive account is unavailable in this Chat",
    );

    // Connect Google Drive through the public OAuth routes.
    mockGoogleDriveConnectorOAuth();
    const start = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-ok",
      state: stateFromAuthorizationUrl(start.authorizationUrl),
    });
    const connected = await connectorsApi.readDefaultBuiltinAccount(
      actor,
      "google-drive",
    );
    expect(connected.connectionStatus).toBe("connected");

    const access = createChatConnectorAccessApi(context);
    const selection = {
      target: { kind: "builtin", connectorSlug: "google-drive" },
      connectionId: connected.id,
    } as const;
    await access.setPolicy(actor, selection, false);
    await expectDriveStatusForFiles(actor, run.threadId, [csvId, pdfId], {
      status: "disconnected",
      recovery: { action: "unavailable" },
    });
    const disabledInChat = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      await chat.resolveCatalogArtifactId(actor, run.threadId, csvId),
      { chatThreadId: run.threadId, mode: "original" },
      [400],
    );
    expectApiError(disabledInChat.body);
    expect(disabledInChat.body.error.message).toBe(
      "Google Drive account is unavailable in this Chat",
    );

    const unknownArtifact = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      randomUUID(),
      { chatThreadId: run.threadId, mode: "original" },
      [404],
    );
    expectApiError(unknownArtifact.body);
    expect(unknownArtifact.body.error.message).toBe("Artifact file not found");

    await access.setPolicy(actor, selection, true);

    const uploadRecorder = mockGoogleDriveArtifactUpload({
      id: "drive-uploaded-file",
      name: "data.csv",
      webViewLink: "https://drive.google.com/file/d/drive-uploaded-file/view",
    });
    const synced = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      await chat.resolveCatalogArtifactId(actor, run.threadId, csvId),
      { chatThreadId: run.threadId, mode: "original" },
      [200],
    );
    expect(synced.body).toStrictEqual({
      id: "drive-uploaded-file",
      name: "data.csv",
      webViewLink: "https://drive.google.com/file/d/drive-uploaded-file/view",
    });
    expect(uploadRecorder.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-ok",
    ]);
    expect(uploadRecorder.folderQueries).toHaveLength(2);
    // The session carries the metadata; the content request carries the bytes.
    expect(uploadRecorder.metadata[0]).toContain('"name":"data.csv"');
    expect(uploadRecorder.contentTypeHeaders[0]).toBe("text/csv");
    expect(uploadRecorder.contentLengthHeaders).toStrictEqual([null]);

    // Drive lists one mirrored file: csv synced, pdf not synced.
    const listRecorder = mockGoogleDriveFilesList(() => {
      return {
        status: 200,
        files: [
          {
            id: "drive-file-1",
            name: "data.csv",
            webViewLink: "https://drive.google.com/file/d/drive-file-1/view",
            appProperties: {
              vm0Artifact: "true",
              vm0ThreadId: run.threadId,
              vm0FileId: csvId,
            },
          },
        ],
      };
    });
    // Retired GET /api/chat-threads/:threadId/artifacts returns zero-DB empty stub.
    const retiredStub = await chat.listThreadArtifacts(actor, run.threadId);
    expect(retiredStub.runs).toStrictEqual([]);
    expect(listRecorder.queries).toHaveLength(0);

    const csvStatus = await driveStatus(actor, csvId, run.threadId);
    expect(csvStatus.googleDriveSync).toStrictEqual({
      status: "synced",
      id: "drive-file-1",
      name: "data.csv",
      originalUploaded: true,
      webViewLink: "https://drive.google.com/file/d/drive-file-1/view",
    });
    const pdfStatus = await driveStatus(actor, pdfId, run.threadId);
    expect(pdfStatus.googleDriveSync).toStrictEqual({ status: "not_synced" });
    expect(listRecorder.queries[0]).toContain("vm0Artifact");
    expect(listRecorder.queries[0]).toContain(csvId);

    // A successful refresh is persisted, so the next poll uses the refreshed
    // access token without another token request.
    const successfulRefresh = mockGoogleDriveConnectorOAuth({
      refreshOutcome: {
        type: "ok",
        accessToken: "drive-access-refreshed",
      },
    });
    const refreshedList = mockGoogleDriveFilesList((request) => {
      if (
        request.headers.get("authorization") !== "Bearer drive-access-refreshed"
      ) {
        return { status: 401 };
      }
      return {
        status: 200,
        files: [
          {
            id: "drive-file-refreshed",
            name: "data.csv",
            appProperties: {
              vm0Artifact: "true",
              vm0ThreadId: run.threadId,
              vm0FileId: csvId,
            },
          },
        ],
      };
    });
    const afterRefresh = await driveStatus(actor, csvId, run.threadId);
    expect(afterRefresh.googleDriveSync).toMatchObject({
      status: "synced",
      id: "drive-file-refreshed",
    });
    await driveStatus(actor, csvId, run.threadId);
    expect(successfulRefresh.refreshBodies).toHaveLength(1);
    expect(refreshedList.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-ok",
      "Bearer drive-access-refreshed",
      "Bearer drive-access-refreshed",
    ]);

    // Upload refresh must publish its token before retrying the provider.
    mockGoogleDriveConnectorOAuth({
      refreshOutcome: { type: "ok", accessToken: "drive-upload-refreshed" },
    });
    mockGoogleDriveArtifactUpload({
      id: "drive-upload-after-refresh",
      name: "data.csv",
    });
    mockGoogleDriveFilesList((request) => {
      if (
        request.headers.get("authorization") !== "Bearer drive-upload-refreshed"
      ) {
        return { status: 401 };
      }
      return {
        status: 200,
        files: [{ id: "drive-folder", name: "artifacts" }],
      };
    });
    const refreshedUpload = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      await chat.resolveCatalogArtifactId(actor, run.threadId, csvId),
      { chatThreadId: run.threadId, mode: "original" },
      [200],
    );
    expect(refreshedUpload.body).toMatchObject({
      id: "drive-upload-after-refresh",
    });
    mockGoogleDriveConnectorOAuth();
    mockGoogleDriveFilesList((request) => {
      if (
        request.headers.get("authorization") !== "Bearer drive-upload-refreshed"
      ) {
        return { status: 401 };
      }
      return {
        status: 200,
        files: [
          {
            id: "drive-upload-after-refresh",
            name: "data.csv",
            appProperties: {
              vm0Artifact: "true",
              vm0ThreadId: run.threadId,
              vm0FileId: csvId,
            },
          },
        ],
      };
    });
    const afterUploadRefresh = await driveStatus(actor, csvId, run.threadId);
    expect(afterUploadRefresh.googleDriveSync).toMatchObject({
      status: "synced",
      id: "drive-upload-after-refresh",
    });

    // Transient OAuth failures remain connected and retry on later polls.
    const transientRefresh = mockGoogleDriveConnectorOAuth({
      refreshOutcome: { type: "server-error" },
    });
    mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const transientStatus = await driveStatus(actor, csvId, run.threadId);
      expect(transientStatus.googleDriveSync).toStrictEqual({
        status: "unknown",
      });
    }
    expect(transientRefresh.refreshBodies).toHaveLength(2);
    await expect(
      connectorsApi.readDefaultBuiltinAccount(actor, "google-drive"),
    ).resolves.toMatchObject({ connectionStatus: "connected" });

    // A terminal failure is persisted and immediately becomes disconnected.
    const terminalRefresh = mockGoogleDriveConnectorOAuth();
    const terminalList = mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    await expectDriveStatusForFiles(actor, run.threadId, [csvId], {
      status: "disconnected",
      recovery: { action: "reconnect", connectionId: connected.id },
    });
    await expect(
      connectorsApi.readDefaultBuiltinAccount(actor, "google-drive"),
    ).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });
    await expectDriveStatusForFiles(actor, run.threadId, [csvId], {
      status: "disconnected",
      recovery: { action: "reconnect", connectionId: connected.id },
    });
    expect(terminalRefresh.refreshBodies).toHaveLength(1);
    expect(terminalList.authorizationHeaders).toHaveLength(1);

    // Reconnecting clears the terminal state and restores normal status.
    const reconnectStart = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
      { intent: "reconnect", connectionId: connected.id },
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-reconnected",
      state: stateFromAuthorizationUrl(reconnectStart.authorizationUrl),
    });
    await expect(
      connectorsApi.readDefaultBuiltinAccount(actor, "google-drive"),
    ).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
    mockGoogleDriveFilesList((request) => {
      if (
        request.headers.get("authorization") !==
        "Bearer drive-access-drive-reconnected"
      ) {
        return { status: 401 };
      }
      return {
        status: 200,
        files: [
          {
            id: "drive-file-reconnected",
            name: "data.csv",
            appProperties: {
              vm0Artifact: "true",
              vm0ThreadId: run.threadId,
              vm0FileId: csvId,
            },
          },
        ],
      };
    });
    const reconnectedStatus = await driveStatus(actor, csvId, run.threadId);
    expect(reconnectedStatus.googleDriveSync).toMatchObject({
      status: "synced",
      id: "drive-file-reconnected",
    });

    // Google session-control expiry retains its precise reconnect reason.
    const sessionExpiredRefresh = mockGoogleDriveConnectorOAuth({
      refreshOutcome: {
        type: "invalid-grant",
        errorSubtype: "invalid_rapt",
      },
    });
    mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    await expectDriveStatusForFiles(actor, run.threadId, [csvId], {
      status: "disconnected",
      recovery: { action: "reconnect", connectionId: connected.id },
    });
    expect(sessionExpiredRefresh.refreshBodies).toHaveLength(1);
    await expect(
      connectorsApi.readDefaultBuiltinAccount(actor, "google-drive"),
    ).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "provider_session_expired",
    });

    // Unknown subtypes stay terminal without inventing a reconnect reason.
    const unknownSubtypeRefresh = mockGoogleDriveConnectorOAuth({
      refreshOutcome: {
        type: "invalid-grant",
        errorSubtype: "unknown_subtype",
      },
    });
    const secondReconnectStart = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
      { intent: "reconnect", connectionId: connected.id },
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-reconnected-again",
      state: stateFromAuthorizationUrl(secondReconnectStart.authorizationUrl),
    });
    await expectDriveStatusForFiles(actor, run.threadId, [csvId], {
      status: "disconnected",
      recovery: { action: "reconnect", connectionId: connected.id },
    });
    expect(unknownSubtypeRefresh.refreshBodies).toHaveLength(1);
    await expect(
      connectorsApi.readDefaultBuiltinAccount(actor, "google-drive"),
    ).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: null,
    });

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(run.runId, sandboxHeaders);
  }, 120_000);

  async function setupWorkspaceSync(source: {
    readonly filename: string;
    readonly body: Buffer;
  }) {
    const { actor, runnerGroup } = await entitledChatActor();
    const objectStore = chatCallbacks.acceptChatObjectStorage();

    const run = await sendChatRun(actor, {
      prompt: "produce an artifact",
    });
    const { execution: receivedExecution, sandboxHeaders } = await runExecution(
      runnerGroup,
      run.runId,
    );
    const deckId = randomUUID();
    objectStore.addObject({
      bucket: "test-user-artifacts",
      key: `artifacts/${actor.userId}/${deckId}/${source.filename}`,
      size: source.body.byteLength,
      body: source.body,
    });
    await chat.completeUploadWithBearer(
      `Bearer ${okouTokenFromExecution(receivedExecution)}`,
      { id: deckId },
      [200],
    );

    mockGoogleDriveConnectorOAuth();
    const start = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-ok",
      state: stateFromAuthorizationUrl(start.authorizationUrl),
    });
    return { actor, deckId, run, sandboxHeaders };
  }

  async function workspaceSource(filename: string, body: Buffer) {
    const prepared = await setupWorkspaceSync({ filename, body });
    mockGoogleDriveFilesList(() => {
      return { status: 200, files: [] };
    });
    const catalog = await chat.listArtifactCatalog(prepared.actor, {
      chatThreadId: prepared.run.threadId,
    });
    const artifactId = catalog.artifacts[0]?.id;
    if (!artifactId) {
      throw new Error("Expected a canonical artifact from public upload");
    }
    const client = setupApp({
      context,
      routes: chatThreadsArtifactsSyncRoutes,
    })(artifactGoogleDriveContract);
    return {
      ...prepared,
      upload: (mode: GoogleDriveUploadMode = "original") => {
        return accept(
          client.uploadFromChat({
            headers: authHeaders(prepared.actor),
            params: { artifactId },
            body: {
              chatThreadId: prepared.run.threadId,
              mode,
            },
          }),
          [200, 400],
        );
      },
      finish: async () => {
        chatCallbacks.mockChatOutputEvents([]);
        await completeChatRunOk(prepared.run.runId, prepared.sandboxHeaders);
      },
    };
  }

  function officeSource(kind: "docx" | "xlsx" | "pptx"): Buffer {
    const zip = new AdmZip();
    const source = {
      docx: {
        main: "word/document.xml",
        mime: "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml",
        xml: '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Hello</w:t></w:r></w:p></w:body></w:document>',
      },
      xlsx: {
        main: "xl/workbook.xml",
        mime: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml",
        xml: '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheets><sheet name="Data" sheetId="1"/></sheets></workbook>',
      },
      pptx: {
        main: "ppt/presentation.xml",
        mime: "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml",
        xml: '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:sldSz cx="12192000" cy="6858000"/></p:presentation>',
      },
    }[kind];
    zip.addFile(
      "[Content_Types].xml",
      Buffer.from(
        `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Override PartName="/${source.main}" ContentType="${source.mime}"/></Types>`,
      ),
    );
    zip.addFile(source.main, Buffer.from(source.xml));
    return zip.toBuffer();
  }

  function legacyOfficeSource(extension: "doc" | "xls"): Buffer {
    const container = compoundUtils.cfb_new();
    compoundUtils.cfb_add(
      container,
      extension === "doc" ? "WordDocument" : "Workbook",
      Buffer.alloc(32),
    );
    const bytes: unknown = writeCompoundFile(container, { type: "buffer" });
    if (!Buffer.isBuffer(bytes)) {
      throw new Error("Expected binary Office fixture");
    }
    return Buffer.from(bytes);
  }

  function openDocumentSource(extension: "odt" | "ods"): Buffer {
    const zip = new AdmZip();
    zip.addFile(
      "mimetype",
      Buffer.from(
        `application/vnd.oasis.opendocument.${extension === "odt" ? "text" : "spreadsheet"}`,
      ),
    );
    zip.addFile(
      "content.xml",
      Buffer.from(
        '<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"><office:body/></office:document-content>',
      ),
    );
    return zip.toBuffer();
  }

  it.each([
    {
      filename: "report.doc",
      source: () => {
        return legacyOfficeSource("doc");
      },
      target: "document",
      sourceMime: "application/msword",
    },
    {
      filename: "table.xls",
      source: () => {
        return legacyOfficeSource("xls");
      },
      target: "spreadsheet",
      sourceMime: "application/vnd.ms-excel",
    },
    {
      filename: "report.odt",
      source: () => {
        return openDocumentSource("odt");
      },
      target: "document",
      sourceMime: "application/vnd.oasis.opendocument.text",
    },
    {
      filename: "table.ods",
      source: () => {
        return openDocumentSource("ods");
      },
      target: "spreadsheet",
      sourceMime: "application/vnd.oasis.opendocument.spreadsheet",
    },
    {
      filename: "report.docx",
      source: () => {
        return officeSource("docx");
      },
      target: "document",
      sourceMime:
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    },
    {
      filename: "report.md",
      source: () => {
        return Buffer.from(
          "# Heading\n\n**Bold** and [a link](https://example.com)\n",
        );
      },
      target: "document",
      sourceMime: "text/markdown",
    },
    {
      filename: "report.txt",
      source: () => {
        return Buffer.from("Hello document");
      },
      target: "document",
      sourceMime: "text/plain",
    },
    {
      filename: "report.rtf",
      source: () => {
        return Buffer.from(String.raw`{\rtf1 Hello}`);
      },
      target: "document",
      sourceMime: "application/rtf",
    },
    {
      filename: "table.xlsx",
      source: () => {
        return officeSource("xlsx");
      },
      target: "spreadsheet",
      sourceMime:
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    },
  ] as const)(
    "workspace conversion preserves the $filename source and verifies the native result",
    async ({ filename, source, target, sourceMime }) => {
      const bytes = source();
      const fixture = await workspaceSource(filename, bytes);
      const native = {
        id: "native-file",
        name: filename.replace(/\.[^.]+$/u, ""),
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES[target],
        webViewLink: `https://docs.google.com/${target === "document" ? "document" : "spreadsheets"}/d/native-file/edit`,
      };
      const upload = mockGoogleDriveArtifactUpload(native);
      const readback = mockGoogleWorkspaceReadback(native);
      const response = await fixture.upload("google");
      expect(response.status).toBe(200);
      expect(response.body).toMatchObject(native);
      expect(upload.metadata[0]).toContain(`"mimeType":"${native.mimeType}"`);
      expect(upload.uploadContentTypeHeaders).toStrictEqual([sourceMime]);
      expect(Buffer.from(upload.bodies[0]!)).toStrictEqual(bytes);
      expect(readback.readFileIds).toStrictEqual(["native-file"]);
      expect(readback.trashedFileIds).toStrictEqual([]);
      await fixture.finish();
    },
    120_000,
  );

  it("google docs conversion preserves Chinese and Latin font choices in Word text", async () => {
    const bytes = docsImportFixture();
    const fixture = await publicOfficeConversionSource(bytes, "docx");
    const native = {
      id: "native-doc",
      name: "bilingual",
      mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
    };
    const upload = mockGoogleDriveArtifactUpload(native);
    mockGoogleWorkspaceReadback(native);
    const response = await fixture.upload("google");
    expect(response.status).toBe(200);
    const prepared = Buffer.from(upload.bodies[0]!);
    const runs = uploadedDocsText(prepared);
    expect(
      runs
        .map((run) => {
          return run.text;
        })
        .join(""),
    ).toBe(
      uploadedDocsText(bytes)
        .map((run) => {
          return run.text;
        })
        .join(""),
    );
    for (const [text, font] of [
      ["合同（中文），", "Noto Serif SC"],
      ["尾款", "Noto Serif SC"],
      ["正文", "Noto Serif SC"],
      ["标题", "Noto Sans SC"],
      ["链接", "Noto Sans SC"],
      ["表格", "Noto Sans SC"],
      ["文本框", "Noto Serif SC"],
      ["页眉", "Noto Serif SC"],
      ["页脚", "Noto Serif SC"],
    ]) {
      expect(
        runs.find((run) => {
          return run.text === text;
        }),
      ).toMatchObject({
        fonts: { ascii: font, hAnsi: font, eastAsia: font, cs: font },
      });
    }
    for (const text of ["Hello ", "Inherited ", "Header ", "Footer "]) {
      expect(
        runs.find((run) => {
          return run.text === text;
        })?.fonts.ascii,
      ).toBe("Times New Roman");
    }
    expect(
      runs.find((run) => {
        return run.text === "Title ";
      })?.fonts.ascii,
    ).toBe("Arial");
    for (const text of [
      "Hello ",
      "合同（中文），",
      "& 2026 ",
      "尾款",
      "\t",
      "\n",
    ]) {
      expect(
        runs.find((run) => {
          return run.text === text;
        }),
      ).toMatchObject({ size: "24", color: "123456", bold: true });
    }
    expect(
      runs.find((run) => {
        return run.text === "链接";
      }),
    ).toMatchObject({ italic: true });
    expect(
      runs.find((run) => {
        return run.text === "Custom 自定义";
      })?.fonts,
    ).toStrictEqual({
      ascii: "Georgia",
      hAnsi: "Georgia",
      eastAsia: "Unlisted CJK",
    });
    expect(
      runs.find((run) => {
        return run.text === "Theme 主题";
      })?.fonts,
    ).toStrictEqual({
      asciiTheme: "minorHAnsi",
      hAnsiTheme: "minorHAnsi",
      eastAsiaTheme: "minorEastAsia",
    });
    expect(
      runs.find((run) => {
        return run.text === "条件字体";
      })?.fonts.eastAsia,
    ).toBeUndefined();
    const archive = new AdmZip(prepared);
    const document = archive.readAsText("word/document.xml");
    for (const property of [
      '<w:spacing w:after="120" w:line="276">',
      '<w:tblW w:w="5000" w:type="dxa">',
      '<w:pgSz w:w="11906" w:h="16838">',
      '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440">',
      '<w:hyperlink r:id="link" w:tooltip="First&#10;second">',
    ]) {
      expect(document).toContain(property);
    }
    expect(archive.readAsText("word/footer1.xml")).toContain(
      '<instrText xml:space="preserve"> PAGE </instrText>',
    );
    for (const part of [
      "[Content_Types].xml",
      "_rels/.rels",
      "word/_rels/document.xml.rels",
      "word/styles.xml",
    ]) {
      expect(archive.readFile(part)).toStrictEqual(
        new AdmZip(bytes).readFile(part),
      );
    }
    await expect(fixture.sourceBytes()).resolves.toStrictEqual(bytes);
  }, 120_000);

  it("google docs conversion accepts UTF-16 Word XML", async () => {
    const archive = new AdmZip(docsImportFixture());
    archive.addFile(
      "word/document.xml",
      Buffer.concat([
        Buffer.from([0xff, 0xfe]),
        Buffer.from(archive.readAsText("word/document.xml"), "utf16le"),
      ]),
    );
    const bytes = archive.toBuffer();
    const fixture = await publicOfficeConversionSource(bytes, "docx");
    const native = {
      id: "native-doc",
      name: "bilingual",
      mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
    };
    const upload = mockGoogleDriveArtifactUpload(native);
    mockGoogleWorkspaceReadback(native);
    expect((await fixture.upload("google")).status).toBe(200);
    expect(
      uploadedDocsText(upload.bodies[0]!).find((run) => {
        return run.text === "合同（中文），";
      })?.fonts.ascii,
    ).toBe("Noto Serif SC");
    await expect(fixture.sourceBytes()).resolves.toStrictEqual(bytes);
  }, 120_000);

  it("original uploads keep DOCX font declarations intact", async () => {
    const bytes = docsImportFixture();
    const fixture = await publicOfficeConversionSource(bytes, "docx");
    const upload = mockGoogleDriveArtifactUpload({
      id: "original-doc",
      name: "bilingual.docx",
    });
    expect((await fixture.upload("original")).status).toBe(200);
    expect(Buffer.from(upload.bodies[0]!)).toStrictEqual(bytes);
    await expect(fixture.sourceBytes()).resolves.toStrictEqual(bytes);
  }, 120_000);

  it.each(["DTD", "cyclic styles"])(
    "google docs conversion rejects %s before creating a Drive file",
    async (invalid) => {
      const archive = new AdmZip(docsImportFixture());
      if (invalid === "DTD") {
        archive.addFile(
          "word/document.xml",
          Buffer.from(
            `<!DOCTYPE document [<!ENTITY text "example">]>${archive.readAsText("word/document.xml")}`,
          ),
        );
      } else {
        archive.addFile(
          "word/styles.xml",
          Buffer.from(
            archive
              .readAsText("word/styles.xml")
              .replace(
                '<w:basedOn w:val="HeadingBase"/>',
                '<w:basedOn w:val="Heading"/>',
              ),
          ),
        );
      }
      const bytes = archive.toBuffer();
      const fixture = await publicOfficeConversionSource(bytes, "docx");
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: "bilingual.docx",
      });
      const response = await fixture.upload("google", [400]);
      expect(response.status).toBe(400);
      expectApiError(response.body);
      expect(upload.bodies).toHaveLength(0);
      await expect(fixture.sourceBytes()).resolves.toStrictEqual(bytes);
    },
    120_000,
  );

  it.each([
    { extension: "csv", delimiter: "," },
    { extension: "tsv", delimiter: "\t" },
  ])(
    "workspace conversion preserves $extension fields as literal text",
    async ({ extension, delimiter }) => {
      const bytes = Buffer.from(
        `\ufeff00123${delimiter}12345678901234567890${delimiter}=SUM(A1:A2)${delimiter}2026-01-02${delimiter}"line 1\nline 2"${delimiter}"a""b"${delimiter}a&b <c>\u00a0文${delimiter}_x0041_\r\n`,
      );
      const fixture = await workspaceSource(`table.${extension}`, bytes);
      const native = {
        id: "native-sheet",
        name: "table",
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES.spreadsheet,
      };
      const upload = mockGoogleDriveArtifactUpload(native);
      mockGoogleWorkspaceReadback(native);
      const response = await fixture.upload("google");
      expect(response.status).toBe(200);
      expect(response.body).toMatchObject({
        mimeType: native.mimeType,
        webViewLink: "https://docs.google.com/spreadsheets/d/native-sheet/edit",
      });
      expect(upload.uploadContentTypeHeaders).toStrictEqual([
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      ]);
      const workbook = new AdmZip(Buffer.from(upload.bodies[0]!));
      const sheet = workbook.readAsText("xl/worksheets/sheet1.xml");
      for (const value of [
        "00123",
        "12345678901234567890",
        "=SUM(A1:A2)",
        "2026-01-02",
        "line 1\nline 2",
        "a&quot;b",
        "a&amp;b &lt;c&gt;\u00a0文",
        "_x005F_x0041_",
      ]) {
        expect(sheet).toContain(`<t xml:space="preserve">${value}</t>`);
      }
      expect(sheet.match(/t="inlineStr"/gu)).toHaveLength(8);
      expect(sheet).not.toContain("<f>");
      await fixture.finish();
    },
    120_000,
  );

  it.each([
    {
      filename: "renamed.docx",
      bytes: () => {
        return officeSource("xlsx");
      },
      message: "does not match",
    },
    {
      filename: "script.py",
      bytes: () => {
        return Buffer.from("print('hello')");
      },
      message: "cannot be converted",
    },
    {
      filename: "table.csv",
      bytes: () => {
        return Buffer.from('"unfinished');
      },
      message: "unclosed quoted field",
    },
    {
      filename: "table.tsv",
      bytes: () => {
        return Buffer.from([0xff, 0xfe, 0x00, 0xd8]);
      },
      message: "UTF-8 text file",
    },
    {
      filename: "table.csv",
      bytes: () => {
        return Buffer.from("x".repeat(50_001));
      },
      message: "50,000",
    },
  ] as const)(
    "workspace conversion rejects invalid $filename before creating a Drive file",
    async ({ filename, bytes, message }) => {
      const fixture = await workspaceSource(filename, bytes());
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: filename,
      });
      const response = await fixture.upload("google");
      expect(response.status).toBe(400);
      expectApiError(response.body);
      expect(response.body.error.message).toContain(message);
      expect(upload.bodies).toHaveLength(0);
      await fixture.finish();
    },
    120_000,
  );

  it("original uploads preserve document source bytes", async () => {
    const bytes = Buffer.from("Hello");
    const fixture = await workspaceSource("report.txt", bytes);
    const upload = mockGoogleDriveArtifactUpload({
      id: "raw-file",
      name: "report.txt",
      mimeType: "text/plain",
    });
    const original = await fixture.upload();
    expect(original.status).toBe(200);
    expect(Buffer.from(upload.bodies[0]!)).toStrictEqual(bytes);
    expect(upload.metadata[0]).toContain('"mimeType":"text/plain"');
    await fixture.finish();
  }, 120_000);

  const pptxMime =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";

  async function publicOfficeConversionSource(
    bytes: Buffer,
    format: "docx" | "pptx" = "pptx",
    signal = context.signal,
  ) {
    const filename = format === "docx" ? "bilingual.docx" : "deck.pptx";
    const contentType =
      format === "docx"
        ? "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        : pptxMime;
    const owned = await publicChatActor(context);
    const { actor } = owned;
    const run = await owned.sendChatRun(actor, {
      prompt: "Create an Office document for Google conversion",
    });
    const { execution } = await owned.runExecution(run.runId);
    // Drive imports consume public-storage files. Use the supported org-less
    // upload producer, then publish with this user's real Run execution. Do not
    // fabricate a legacy object key or relax the private-artifact boundary.
    installSharedThreadStorage(context);
    const prepared = await owned.run(() => {
      return chat.prepareUpload(
        { ...actor, orgId: null },
        {
          filename,
          contentType,
          size: bytes.byteLength,
          purpose: "artifact",
        },
      );
    });
    if (!("uploadUrl" in prepared)) {
      throw new Error("Expected a single-part artifact upload");
    }
    const put = await owned.run(() => {
      return fetch(prepared.uploadUrl, {
        method: "PUT",
        headers: prepared.uploadHeaders,
        body: Uint8Array.from(bytes),
      });
    });
    expect(put.status).toBe(200);
    await owned.run(() => {
      return chat.completeUploadWithBearer(
        `Bearer ${okouTokenFromExecution(execution)}`,
        { id: prepared.id },
        [200],
      );
    });
    const artifactId = await owned.run(async () => {
      const catalog = await chat.listArtifactCatalog(actor, {
        chatThreadId: run.threadId,
      });
      expect(catalog.artifacts).toHaveLength(1);
      const detail = await chat.getArtifactCatalogEntry(
        actor,
        catalog.artifacts[0]!.id,
      );
      expect(detail).toMatchObject({
        kind: "file",
        file: {
          url: prepared.url,
          filename,
          contentType,
          size: bytes.byteLength,
        },
      });
      return detail.id;
    });
    mockGoogleDriveConnectorOAuth();
    const oauth = await owned.run(() => {
      return connectorsApi.startOauth(actor, "google-drive", "oauth");
    });
    await owned.run(() => {
      return connectorsApi.completeOauthCallback("google-drive", {
        code: "drive-office",
        state: stateFromAuthorizationUrl(oauth.authorizationUrl),
      });
    });
    const client = setupApp({
      context,
      routes: chatThreadsArtifactsSyncRoutes,
      signal,
    })(artifactGoogleDriveContract);
    const files = setupApp({ context, routes: webFileUrlRoutes })(
      webFilesContract,
    );
    return {
      actor,
      threadId: run.threadId,
      runId: run.runId,
      fileId: prepared.id,
      upload: (
        mode: GoogleDriveUploadMode,
        statuses: readonly (200 | 400 | 403)[] = [200],
      ) => {
        return owned.run(() => {
          return accept(
            client.uploadFromChat({
              headers: authHeaders(actor),
              params: { artifactId },
              body: { chatThreadId: run.threadId, mode },
            }),
            statuses,
          );
        });
      },
      driveAccount: () => {
        return owned.run(() => {
          return connectorsApi.readDefaultBuiltinAccount(actor, "google-drive");
        });
      },
      sourceBytes: () => {
        return owned.run(async () => {
          const download = await accept(
            files.fileUrl({
              headers: authHeaders(actor),
              query: { file_id: prepared.id },
            }),
            [200],
          );
          const content = await fetch(download.body.downloadUrl);
          return Buffer.from(await content.arrayBuffer());
        });
      },
    };
  }

  it("original uploads preserve PPTX source bytes", async () => {
    const bytes = officeSource("pptx");
    const fixture = await publicOfficeConversionSource(bytes);
    const original = {
      id: "original-deck",
      name: "deck.pptx",
      mimeType: pptxMime,
    };
    const uploaded = mockGoogleDriveArtifactUpload(original);
    const response = await fixture.upload("original");
    expect(response.status).toBe(200);
    expect(response.body).toMatchObject(original);
    // Drive's JSON session POST and raw PUT are distinct, not multipart MIME.
    expect(uploaded.metadata).toHaveLength(1);
    expect(uploaded.metadata[0]).toContain(`"mimeType":"${pptxMime}"`);
    expect(uploaded.uploadContentTypeHeaders).toStrictEqual([pptxMime]);
    expect(uploaded.contentTypeHeaders).toStrictEqual([pptxMime]);
    expect(uploaded.bodies).toHaveLength(1);
    expect(Buffer.from(uploaded.bodies[0]!)).toStrictEqual(bytes);
    expect(uploaded.contentRangeHeaders).toStrictEqual([
      `bytes 0-${String(bytes.byteLength - 1)}/${String(bytes.byteLength)}`,
    ]);
    await expect(fixture.sourceBytes()).resolves.toStrictEqual(bytes);
  }, 120_000);

  it("excludes historical unfinished Slides copies from Drive sync status", async () => {
    const { actor, threadId, runId, fileId } =
      await publicOfficeConversionSource(officeSource("pptx"));
    const lookup = mockGoogleDriveFilesList(() => {
      return {
        status: 200,
        files: [
          {
            id: "unfinished-slides-copy",
            name: "deck",
            mimeType: GOOGLE_WORKSPACE_MIME_TYPES.presentation,
            appProperties: {
              vm0Artifact: "true",
              vm0ThreadId: threadId,
              vm0RunId: runId,
              vm0FileId: fileId,
              okouTextImport: "pending-v1",
            },
          },
        ],
      };
    });

    await expectDriveStatusForFiles(actor, threadId, [fileId], {
      status: "not_synced",
    });
    expect(lookup.queries).toContainEqual(expect.stringContaining(fileId));
  }, 120_000);

  function useNodeAdapterGlobals() {
    const originalRequest = globalThis.Request;
    const originalResponse = globalThis.Response;
    onTestFinished(() => {
      Object.defineProperty(globalThis, "Request", { value: originalRequest });
      Object.defineProperty(globalThis, "Response", {
        value: originalResponse,
      });
    });
    // Match the Vercel entry's default lightweight Request/Response globals.
    getRequestListener(
      createApp({
        signal: context.signal,
        routes: chatThreadsArtifactsSyncRoutes,
      }).fetch,
    );
  }

  it.each([
    { providerStatus: 201, afterRefresh: false },
    { providerStatus: 200, afterRefresh: true },
  ] as const)(
    "drive upload returns HTTP $providerStatus success with node adapter globals (after refresh: $afterRefresh)",
    async ({ providerStatus, afterRefresh }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      useNodeAdapterGlobals();
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: { type: "ok", accessToken: "drive-upload-refreshed" },
      });
      const file = {
        id: "drive-upload-success",
        name: "bilingual.docx",
        webViewLink:
          "https://drive.google.com/file/d/drive-upload-success/view",
      };
      let attempts = 0;
      const upload = mockGoogleDriveArtifactUpload(file, {
        contentResponse: () => {
          attempts += 1;
          return afterRefresh && attempts === 1
            ? HttpResponse.json({ error: { code: 401 } }, { status: 401 })
            : HttpResponse.json(file, { status: providerStatus });
        },
      });
      const response = await fixture.upload("original");
      expect(response.status).toBe(200);
      expect(response.body).toStrictEqual(file);
      expect(upload.bodies).toHaveLength(afterRefresh ? 2 : 1);
      expect(oauth.refreshBodies).toHaveLength(afterRefresh ? 1 : 0);
    },
    10_000,
  );

  it.each([
    {
      scenario: "scope 403 with errors",
      scopeError: { errors: [{ reason: "insufficientPermissions" }] },
    },
    {
      scenario: "scope 403 with details",
      scopeError: { details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }] },
    },
    { scenario: "other 403", scopeError: null },
    { scenario: "401", scopeError: null },
  ] as const)(
    "folder lookup recovery fixture: $scenario",
    async ({ scenario, scopeError }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      const account = await fixture.driveAccount();
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: { type: "ok", accessToken: "folder-fixture-refreshed" },
      });
      const file = { id: "folder-fixture-upload", name: "fixture.docx" };
      const upload = mockGoogleDriveArtifactUpload(file);
      const lookup = mockGoogleDriveFilesList((request) => {
        if (scopeError) {
          return {
            status: 403,
            body: JSON.stringify({ error: scopeError }),
          };
        }
        if (scenario === "other 403") {
          return {
            status: 403,
            body: JSON.stringify({
              error: {
                errors: [
                  { reason: "insufficientFilePermissions" },
                  { reason: "domainPolicy" },
                  { reason: "rateLimitExceeded" },
                ],
              },
            }),
          };
        }
        if (
          scenario === "401" &&
          request.headers.get("authorization") !==
            "Bearer folder-fixture-refreshed"
        ) {
          return { status: 401 };
        }
        return {
          status: 200,
          files: [{ id: "fixture-folder", name: "folder" }],
        };
      });
      const response = await fixture.upload("original", [200, 400, 403]);
      if (scopeError) {
        expect(response).toMatchObject({
          status: 403,
          body: {
            error: {
              code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
              message:
                "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
            },
            recovery: { action: "reconnect", connectionId: account.id },
          },
        });
      } else if (scenario === "other 403") {
        expect(response.status).toBe(400);
        expect(response.body).toStrictEqual({
          error: {
            code: "BAD_REQUEST",
            message: "Google Drive folder lookup failed with HTTP 403",
          },
        });
      } else {
        expect(response).toMatchObject({
          status: 200,
          body: { ...file, webViewLink: null },
        });
      }
      const rejected = scopeError !== null || scenario === "other 403";
      expect(lookup.queries).toHaveLength(rejected ? 1 : 3);
      expect(oauth.refreshBodies).toHaveLength(scenario === "401" ? 1 : 0);
      expect(upload.metadata).toHaveLength(rejected ? 0 : 1);
      expect(upload.bodies).toHaveLength(rejected ? 0 : 1);
      await expect(fixture.driveAccount()).resolves.toMatchObject({
        id: account.id,
        connectionStatus: "connected",
      });
    },
    10_000,
  );

  it("drive folder creation returns a controlled error before opening an upload session", async () => {
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
    );
    const oauth = mockGoogleDriveConnectorOAuth();
    let creations = 0;
    const upload = mockGoogleDriveArtifactUpload(
      { id: "unexpected", name: "report" },
      {
        createFolderResponse: () => {
          creations += 1;
          return new HttpResponse(null, { status: 403 });
        },
      },
    );
    const lookup = mockGoogleDriveFilesList(() => {
      return { status: 200, files: [] };
    });
    const response = await fixture.upload("original", [400]);
    expect(response.status).toBe(400);
    expect(response.body).toStrictEqual({
      error: {
        code: "BAD_REQUEST",
        message: "Google Drive folder creation failed with HTTP 403",
      },
    });
    expect(creations).toBe(1);
    expect(lookup.queries).toHaveLength(1);
    expect(oauth.refreshBodies).toHaveLength(0);
    expect(upload.metadata).toHaveLength(0);
    expect(upload.bodies).toHaveLength(0);
  }, 10_000);

  it("drive upload returns a controlled error when the session location is missing", async () => {
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
    );
    useNodeAdapterGlobals();
    const oauth = mockGoogleDriveConnectorOAuth();
    const upload = mockGoogleDriveArtifactUpload(
      { id: "unexpected", name: "report" },
      {
        sessionResponse: () => {
          return new HttpResponse(null, { status: 200 });
        },
      },
    );
    const response = await fixture.upload("original", [400]);
    expect(response.status).toBe(400);
    expect(response.body).toStrictEqual({
      error: {
        code: "BAD_REQUEST",
        message: "Google Drive did not open an upload session",
      },
    });
    expect(oauth.refreshBodies).toHaveLength(0);
    expect(upload.folderQueries).toHaveLength(2);
    expect(upload.metadata).toHaveLength(1);
    expect(upload.bodies).toHaveLength(0);
  }, 10_000);

  it.each([
    { phase: "session", providerStatus: 403, afterRefresh: true },
    { phase: "session", providerStatus: 401, afterRefresh: true },
    { phase: "content", providerStatus: 503, afterRefresh: false },
  ] as const)(
    "drive upload returns a controlled error for $phase HTTP $providerStatus with node adapter globals (after refresh: $afterRefresh)",
    async ({ phase, providerStatus, afterRefresh }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      useNodeAdapterGlobals();
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: { type: "ok", accessToken: "drive-upload-refreshed" },
      });
      let rejections = 0;
      const reject = () => {
        rejections += 1;
        return HttpResponse.json(
          { error: { message: "private-provider-body" } },
          { status: afterRefresh && rejections === 1 ? 401 : providerStatus },
        );
      };
      const upload = mockGoogleDriveArtifactUpload(
        { id: "unexpected", name: "report" },
        phase === "session"
          ? { sessionResponse: reject }
          : { contentResponse: reject },
      );
      const response = await fixture.upload("original", [400]);
      expect(response.status).toBe(400);
      expect(response.body).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message: `Google Drive upload failed with HTTP ${String(providerStatus)}`,
        },
      });
      const attempts = afterRefresh ? 2 : 1;
      expect(rejections).toBe(attempts);
      expect(oauth.refreshBodies).toHaveLength(afterRefresh ? 1 : 0);
      expect(upload.folderQueries).toHaveLength(2 * attempts);
      expect(upload.metadata).toHaveLength(attempts);
      expect(upload.bodies).toHaveLength(phase === "content" ? attempts : 0);
    },
    10_000,
  );

  it.each(["transport failure", "invalid success payload"] as const)(
    "drive upload keeps unexpected %s as an internal server error",
    async (scenario) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      useNodeAdapterGlobals();
      const oauth = mockGoogleDriveConnectorOAuth();
      const upload = mockGoogleDriveArtifactUpload(
        { id: "unexpected", name: "report" },
        scenario === "transport failure"
          ? {
              sessionResponse: () => {
                return HttpResponse.error();
              },
            }
          : {
              contentResponse: () => {
                return HttpResponse.json({ unexpected: true });
              },
            },
      );
      await expect(fixture.upload("original")).rejects.toThrow(
        "Unknown response status 500",
      );
      expect(oauth.refreshBodies).toHaveLength(0);
      expect(upload.metadata).toHaveLength(1);
      expect(upload.bodies).toHaveLength(
        scenario === "transport failure" ? 0 : 1,
      );
    },
    10_000,
  );

  it("retains bounded Google Drive failure diagnostics without private provider content", async () => {
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
    );
    const secret = "private-drive-provider-content";
    // Redaction is the only logging assertion. The other assertions cover the route contract.
    const output = context.mocks.console.log;
    onTestFinished(context.mocks.console.capture());
    const scenarios = [
      {
        name: "allowlisted and private reasons",
        status: 403,
        body: JSON.stringify({
          error: {
            message: secret,
            errors: [
              { reason: "insufficientPermissions", location: secret },
              { reason: "domainPolicy" },
              { reason: "dailyLimitExceeded" },
              { reason: "rateLimitExceeded" },
              { reason: "userRateLimitExceeded" },
              { reason: "insufficientPermissions" },
              { reason: secret },
              {},
            ],
            details: [
              {
                reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
                metadata: {
                  account: `${secret}@example.test`,
                  url: `https://drive.google.com/${secret}?access_token=${secret}`,
                },
              },
            ],
          },
        }),
        scopeRequired: true,
      },
      { name: "empty body", status: 403, body: "" },
      {
        name: "invalid JSON",
        status: 403,
        body: `<html>${secret}</html>`,
      },
      {
        name: "missing reasons",
        status: 403,
        body: JSON.stringify({ error: { message: secret } }),
      },
      {
        name: "invalid reason type",
        status: 403,
        body: JSON.stringify({ error: { details: [{ reason: { secret } }] } }),
      },
      {
        name: "invalid envelope",
        status: 503,
        body: JSON.stringify({ error: { errors: secret } }),
      },
      {
        name: "oversized body",
        status: 429,
        body: JSON.stringify({
          error: {
            message: secret.repeat(1024),
            errors: [{ reason: "rateLimitExceeded" }],
          },
        }),
      },
      {
        name: "rejected refreshed token",
        status: 403,
        body: JSON.stringify({
          error: { details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }] },
        }),
        scopeRequired: true,
        afterRefresh: true,
      },
    ] as const;
    for (const scenario of scenarios) {
      const afterRefresh = "afterRefresh" in scenario;
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: { type: "ok", accessToken: "drive-folder-refreshed" },
      });
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: "report",
      });
      const lookup = mockGoogleDriveFilesList((request) => {
        if (
          afterRefresh &&
          request.headers.get("authorization") !==
            "Bearer drive-folder-refreshed"
        ) {
          return { status: 401 };
        }
        return { status: scenario.status, body: scenario.body };
      });
      const response = await fixture.upload("original", [400, 403]);
      const scopeRequired = "scopeRequired" in scenario;
      expect(response.status, scenario.name).toBe(scopeRequired ? 403 : 400);
      expect(response.body, scenario.name).toStrictEqual(
        scopeRequired
          ? {
              error: {
                code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
                message:
                  "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
              },
              recovery: {
                action: "reconnect",
                connectionId: expect.any(String),
              },
            }
          : {
              error: {
                code: "BAD_REQUEST",
                message: `Google Drive folder lookup failed with HTTP ${String(scenario.status)}`,
              },
            },
      );
      expect(oauth.refreshBodies, scenario.name).toHaveLength(
        afterRefresh ? 1 : 0,
      );
      expect(lookup.queries, scenario.name).toHaveLength(afterRefresh ? 2 : 1);
      expect(upload.metadata, scenario.name).toHaveLength(0);
      expect(upload.bodies, scenario.name).toHaveLength(0);
    }

    const rejectUpload = () => {
      return HttpResponse.json(
        {
          error: {
            message: secret,
            errors: [{ reason: "insufficientPermissions", location: secret }],
            details: [
              {
                reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
                metadata: {
                  url: `https://drive.google.com/${secret}?token=${secret}`,
                },
              },
            ],
          },
        },
        { status: 403 },
      );
    };
    for (const phase of ["upload_session", "upload_content"] as const) {
      const oauth = mockGoogleDriveConnectorOAuth();
      const upload = mockGoogleDriveArtifactUpload(
        { id: "unexpected", name: "report" },
        phase === "upload_session"
          ? { sessionResponse: rejectUpload }
          : { contentResponse: rejectUpload },
      );
      const response = await fixture.upload("original", [400]);
      expect(response.status, phase).toBe(400);
      expect(response.body, phase).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message: "Google Drive upload failed with HTTP 403",
        },
      });
      expect(oauth.refreshBodies, phase).toHaveLength(0);
      expect(upload.metadata, phase).toHaveLength(1);
      expect(upload.bodies, phase).toHaveLength(
        phase === "upload_content" ? 1 : 0,
      );
    }

    const serialized = JSON.stringify(output.mock.calls);
    for (const privateValue of [
      secret,
      "bilingual.docx",
      "drive-access-drive-office",
      "drive-folder-refreshed",
    ]) {
      expect(serialized).not.toContain(privateValue);
    }
  }, 120_000);

  it("folder lookup returns a controlled error when its provider stream is unreadable", async () => {
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
    );
    const oauth = mockGoogleDriveConnectorOAuth();
    const upload = mockGoogleDriveArtifactUpload({
      id: "unexpected",
      name: "report",
    });
    const lookup = mockGoogleDriveFilesList(() => {
      return {
        status: 403,
        body: new ReadableStream<Uint8Array>({
          start(controller) {
            controller.error(new Error("private-provider-message"));
          },
        }),
      };
    });
    const response = await fixture.upload("original", [400]);
    expect(response.status).toBe(400);
    expect(response.body).toStrictEqual({
      error: {
        code: "BAD_REQUEST",
        message: "Google Drive folder lookup failed with HTTP 403",
      },
    });
    expect(oauth.refreshBodies).toHaveLength(0);
    expect(lookup.queries).toHaveLength(1);
    expect(upload.metadata).toHaveLength(0);
    expect(upload.bodies).toHaveLength(0);
  }, 10_000);

  it("folder lookup diagnostics preserve request-owner cancellation", async () => {
    const owner = new AbortController();
    onTestFinished(() => {
      owner.abort();
    });
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
      owner.signal,
    );
    const oauth = mockGoogleDriveConnectorOAuth();
    const upload = mockGoogleDriveArtifactUpload({
      id: "unexpected",
      name: "report",
    });
    mockGoogleDriveFilesList(() => {
      return {
        status: 403,
        body: new ReadableStream<Uint8Array>({
          pull(controller) {
            controller.enqueue(new TextEncoder().encode('{"error":'));
            owner.abort();
          },
        }),
      };
    });
    await expect(fixture.upload("original")).rejects.toThrow(
      "Unknown response status 500",
    );
    expect(oauth.refreshBodies).toHaveLength(0);
    expect(upload.metadata).toHaveLength(0);
    expect(upload.bodies).toHaveLength(0);
  }, 10_000);

  it.each([
    {
      scenario: "errors reason",
      scopeError: { errors: [{ reason: "insufficientPermissions" }] },
      afterRefresh: false,
    },
    {
      scenario: "details reason",
      scopeError: { details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }] },
      afterRefresh: false,
    },
    {
      scenario: "errors reason",
      scopeError: { errors: [{ reason: "insufficientPermissions" }] },
      afterRefresh: true,
    },
    {
      scenario: "details reason",
      scopeError: { details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }] },
      afterRefresh: true,
    },
  ] as const)(
    "workspace conversion offers scope recovery for $scenario (after refresh: $afterRefresh)",
    async ({ scopeError, afterRefresh }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      const account = await fixture.driveAccount();
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: {
          type: "ok",
          accessToken: "drive-preflight-refreshed",
        },
      });
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: "report",
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
      });
      const lookup = mockGoogleDriveFilesList((request) => {
        if (
          afterRefresh &&
          request.headers.get("authorization") !==
            "Bearer drive-preflight-refreshed"
        ) {
          return { status: 401 };
        }
        return { status: 403, body: JSON.stringify({ error: scopeError }) };
      });
      const response = await fixture.upload("google", [403]);
      expect(response.body).toStrictEqual({
        error: {
          code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
          message:
            "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
        },
        recovery: { action: "reconnect", connectionId: account.id },
      });
      expect(oauth.refreshBodies).toHaveLength(afterRefresh ? 1 : 0);
      expect(lookup.queries).toHaveLength(afterRefresh ? 2 : 1);
      for (const query of lookup.queries) {
        expect(query).toContain("key='vm0FileId'");
        expect(query).toContain(
          `mimeType = '${GOOGLE_WORKSPACE_MIME_TYPES.document}'`,
        );
      }
      expect(upload.metadata).toHaveLength(0);
      expect(upload.bodies).toHaveLength(0);
      await expect(fixture.driveAccount()).resolves.toMatchObject({
        id: account.id,
        connectionStatus: "connected",
      });
    },
    10_000,
  );

  it.each([
    {
      providerStatus: 403,
      afterRefresh: false,
      providerReason: "insufficientFilePermissions",
      providerDetailReason: "domainPolicy",
    },
    {
      providerStatus: 403,
      afterRefresh: false,
      providerReason: "dailyLimitExceeded",
      providerDetailReason: "userRateLimitExceeded",
    },
    {
      providerStatus: 403,
      afterRefresh: true,
      providerReason: "private-unknown-reason",
      providerDetailReason: "private-unknown-detail",
    },
    {
      providerStatus: 429,
      afterRefresh: false,
      providerReason: "rateLimitExceeded",
      providerDetailReason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
    },
    {
      providerStatus: 503,
      afterRefresh: true,
      providerReason: "backendError",
      providerDetailReason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
    },
  ] as const)(
    "workspace conversion reports Google HTTP $providerStatus for $providerReason without creating another file (after refresh: $afterRefresh)",
    async ({
      providerStatus,
      afterRefresh,
      providerReason,
      providerDetailReason,
    }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      const oauth = mockGoogleDriveConnectorOAuth({
        refreshOutcome: {
          type: "ok",
          accessToken: "drive-preflight-refreshed",
        },
      });
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: "report",
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
      });
      const lookup = mockGoogleDriveFilesList((request) => {
        if (
          afterRefresh &&
          request.headers.get("authorization") !==
            "Bearer drive-preflight-refreshed"
        ) {
          return { status: 401 };
        }
        return {
          status: providerStatus,
          body: JSON.stringify({
            error: {
              code: providerStatus,
              message:
                "Cannot inspect private-file-id for owner@example.test: https://drive.google.com/file/private-file-id?access_token=private-token",
              errors: [
                {
                  reason: providerReason,
                  location: "private-file-id",
                },
              ],
              details: [
                {
                  reason: providerDetailReason,
                  metadata: { account: "owner@example.test" },
                },
              ],
            },
          }),
        };
      });
      const response = await fixture.upload("google", [400]);
      expect(response.status).toBe(400);
      expect(response.body).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message: `Google Drive could not check previous conversions (HTTP ${String(providerStatus)}). Try again.`,
        },
      });
      expect(oauth.refreshBodies).toHaveLength(afterRefresh ? 1 : 0);
      expect(lookup.queries).toHaveLength(afterRefresh ? 2 : 1);
      expect(upload.metadata).toHaveLength(0);
      expect(upload.bodies).toHaveLength(0);
    },
    120_000,
  );

  it.each([
    {
      scenario: "empty body",
      body: () => {
        return "";
      },
    },
    {
      scenario: "invalid JSON",
      body: () => {
        return "<html>private-provider-body</html>";
      },
    },
    {
      scenario: "unreadable stream",
      body: () => {
        return new ReadableStream<Uint8Array>({
          start(controller) {
            controller.error(new Error("private-provider-body"));
          },
        });
      },
    },
    {
      scenario: "oversized body",
      body: () => {
        return JSON.stringify({
          error: {
            message: "x".repeat(16 * 1024),
            errors: [{ reason: "insufficientPermissions" }],
          },
        });
      },
    },
  ])(
    "workspace conversion keeps an unproven scope failure controlled for $scenario",
    async ({ body }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      const oauth = mockGoogleDriveConnectorOAuth();
      const upload = mockGoogleDriveArtifactUpload({
        id: "unexpected",
        name: "report",
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
      });
      const lookup = mockGoogleDriveFilesList(() => {
        return { status: 403, body: body() };
      });
      const response = await fixture.upload("google", [400]);
      expect(response.body).toStrictEqual({
        error: {
          code: "BAD_REQUEST",
          message:
            "Google Drive could not check previous conversions (HTTP 403). Try again.",
        },
      });
      expect(oauth.refreshBodies).toHaveLength(0);
      expect(lookup.queries).toHaveLength(1);
      expect(upload.metadata).toHaveLength(0);
      expect(upload.bodies).toHaveLength(0);
    },
    10_000,
  );

  it("workspace conversion rejects a stalled lookup without uploading another file", async () => {
    const fixture = await publicOfficeConversionSource(
      docsImportFixture(),
      "docx",
    );
    const upload = mockGoogleDriveArtifactUpload({
      id: "unexpected",
      name: "report",
      mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
    });
    mockGoogleDriveFilesList(() => {
      return {
        status: 503,
        body: new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(new TextEncoder().encode('{"error":'));
          },
        }),
      };
    });
    const response = await fixture.upload("google", [400]);
    expect(response.status).toBe(400);
    expect(response.body).toStrictEqual({
      error: {
        code: "BAD_REQUEST",
        message:
          "Google Drive could not check previous conversions (HTTP 503). Try again.",
      },
    });
    expect(upload.metadata).toHaveLength(0);
    expect(upload.bodies).toHaveLength(0);
  }, 10_000);

  it("workspace conversion reuses a completed editable copy when the caller retries", async () => {
    const fixture = await workspaceSource("report.txt", Buffer.from("Hello"));
    const native = {
      id: "native-file",
      name: "report",
      mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
    };
    const upload = mockGoogleDriveArtifactUpload(native, {
      reuseUploadedFile: true,
    });
    mockGoogleWorkspaceReadback(native);
    expect((await fixture.upload("google")).status).toBe(200);
    expect((await fixture.upload("google")).body).toMatchObject({
      id: "native-file",
      mimeType: native.mimeType,
    });
    expect(upload.bodies).toHaveLength(1);
    await fixture.finish();
  }, 120_000);

  it.each([true, false])(
    "workspace conversion status keeps a native result alongside an original (native first: %s)",
    async (nativeFirst) => {
      const fixture = await workspaceSource("report.txt", Buffer.from("Hello"));
      const properties = {
        vm0Artifact: "true",
        vm0ThreadId: fixture.run.threadId,
        vm0RunId: fixture.run.runId,
        vm0FileId: fixture.deckId,
      };
      const native = {
        id: "native-file",
        name: "report",
        mimeType: GOOGLE_WORKSPACE_MIME_TYPES.document,
        appProperties: properties,
      };
      const original = {
        id: "original-file",
        name: "report.txt",
        mimeType: "text/plain",
        appProperties: properties,
      };
      mockGoogleDriveFilesList(() => {
        return {
          status: 200,
          files: nativeFirst ? [native, original] : [original, native],
        };
      });
      const status = await driveStatus(
        fixture.actor,
        fixture.deckId,
        fixture.run.threadId,
      );
      expect(status.googleDriveSync).toMatchObject({
        status: "synced",
        id: "native-file",
        originalUploaded: true,
        mimeType: native.mimeType,
        webViewLink: "https://docs.google.com/document/d/native-file/edit",
      });
      await fixture.finish();
    },
    120_000,
  );

  it("workspace conversion rejects and removes a provider result in the wrong format", async () => {
    const fixture = await workspaceSource("report.txt", Buffer.from("Hello"));
    const raw = { id: "raw-file", name: "report.txt", mimeType: "text/plain" };
    mockGoogleDriveArtifactUpload(raw);
    const readback = mockGoogleWorkspaceReadback(raw);
    const response = await fixture.upload("google");
    expect(response.status).toBe(400);
    expectApiError(response.body);
    expect(response.body.error.message).toContain(
      "unsuccessful copy was removed",
    );
    expect(readback.trashedFileIds).toStrictEqual(["raw-file"]);
    await fixture.finish();
  }, 120_000);

  it.each([
    {
      envelope: "standard provider rejection",
      providerError: {
        message: "Conversion of the uploaded content is not supported.",
        errors: [
          { reason: "conversionUnsupportedConversionPath", domain: "global" },
        ],
      },
      expected: "Google could not convert this document or spreadsheet",
    },
    {
      envelope: "large canonical provider rejection",
      providerError: {
        message:
          "Conversion of the uploaded content is not supported." +
          " ".repeat(17 * 1024),
        errors: [
          { reason: "conversionUnsupportedConversionPath", domain: "global" },
        ],
      },
      expected: "Google could not convert this document or spreadsheet",
    },
    {
      envelope: "provider details without the canonical reason",
      providerError: {
        details: [
          {
            "@type": "type.googleapis.com/google.rpc.ErrorInfo",
            reason: "conversionUnsupportedConversionPath",
          },
        ],
      },
      expected: "Google Drive upload failed with HTTP 400",
    },
  ])(
    "preserves workspace conversion failure messages for $envelope",
    async ({ providerError, expected }) => {
      const fixture = await publicOfficeConversionSource(
        docsImportFixture(),
        "docx",
      );
      mockGoogleDriveArtifactUpload(
        { id: "unexpected", name: "bilingual.docx" },
        {
          sessionResponse: () => {
            return HttpResponse.json(
              { error: { code: 400, ...providerError } },
              { status: 400 },
            );
          },
        },
      );

      const rejected = await fixture.upload("google", [400]);
      expect(rejected.status).toBe(400);
      expectApiError(rejected.body);
      expect(rejected.body.error.message).toBe(expected);
    },
    120_000,
  );

  it("uses the selected google drive account for artifact status and sync", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    if (!actor.orgId) {
      throw new Error("Expected an entitled chat actor with an organization");
    }
    chatCallbacks.acceptChatObjectStorage();

    const run = await sendChatRun(actor, {
      prompt: "produce an account-bound artifact",
    });
    const { execution: receivedExecution, sandboxHeaders } = await runExecution(
      runnerGroup,
      run.runId,
    );
    const runBearer = `Bearer ${okouTokenFromExecution(receivedExecution)}`;
    installSharedThreadStorage(context);
    const source = Buffer.from("Account-bound artifact");
    const prepared = await chat.prepareUpload(
      { ...actor, orgId: null },
      {
        filename: "account.txt",
        contentType: "text/plain",
        size: source.byteLength,
        purpose: "artifact",
      },
    );
    if (!("uploadUrl" in prepared)) {
      throw new Error("Expected a single-part artifact upload");
    }
    const put = await fetch(prepared.uploadUrl, {
      method: "PUT",
      headers: prepared.uploadHeaders,
      body: Uint8Array.from(source),
    });
    expect(put.status).toBe(200);
    await chat.completeUploadWithBearer(runBearer, { id: prepared.id }, [200]);
    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run.threadId,
    });
    expect(catalog.artifacts).toHaveLength(1);
    const artifactId = catalog.artifacts[0]!.id;

    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: "bdd-drive-default-user-id",
        email: "bdd-drive-default@example.test",
        name: "BDD Drive Default",
      },
    });
    const defaultStart = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
      { intent: "add", displayName: "Default Drive" },
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-default",
      state: stateFromAuthorizationUrl(defaultStart.authorizationUrl),
    });

    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: "bdd-drive-selected-user-id",
        email: "bdd-drive-selected@example.test",
        name: "BDD Drive Selected",
      },
    });
    const selectedStart = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
      { intent: "add", displayName: "Selected Drive" },
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-selected",
      state: stateFromAuthorizationUrl(selectedStart.authorizationUrl),
    });

    const accounts = await connectorsApi.listBuiltinConnectorAccounts(
      actor,
      "google-drive",
    );
    expect(accounts).toHaveLength(2);
    const defaultAccount = accounts.find((account) => {
      return account.externalEmail === "bdd-drive-default@example.test";
    });
    const selectedAccount = accounts.find((account) => {
      return account.externalEmail === "bdd-drive-selected@example.test";
    });
    if (!defaultAccount || !selectedAccount) {
      throw new Error("Expected two distinct Google Drive accounts");
    }
    expect(defaultAccount).toMatchObject({
      isDefault: true,
      connectionStatus: "connected",
    });
    expect(selectedAccount).toMatchObject({
      isDefault: false,
      connectionStatus: "connected",
    });
    const defaultRefresh = mockGoogleDriveConnectorOAuth();
    const defaultStatusRecorder = mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    await expectDriveStatusForFiles(actor, run.threadId, [prepared.id], {
      status: "disconnected",
      recovery: {
        action: "reconnect",
        connectionId: defaultAccount.id,
      },
    });
    expect(defaultStatusRecorder.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-default",
    ]);
    expect(defaultRefresh.refreshBodies).toHaveLength(1);

    const selected = await accept(
      chatThreadConnectorSelectionsClient().update({
        headers: authHeaders(actor),
        params: { id: run.threadId },
        body: {
          connectionId: selectedAccount.id,
          target: { kind: "builtin", connectorSlug: "google-drive" },
        },
      }),
      [200],
    );
    expect(selected.body.connectionId).toBe(selectedAccount.id);

    const selectedStatusRecorder = mockGoogleDriveFilesList(() => {
      return { status: 200, files: [] };
    });
    await expectDriveStatusForFiles(actor, run.threadId, [prepared.id], {
      status: "not_synced",
    });
    expect(selectedStatusRecorder.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-selected",
    ]);

    const uploadRecorder = mockGoogleDriveArtifactUpload({
      id: "drive-selected-upload",
      name: "account.txt",
      webViewLink: "https://drive.google.com/file/d/drive-selected-upload/view",
    });
    const synced = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      artifactId,
      {
        chatThreadId: run.threadId,
        connectionId: selectedAccount.id,
        mode: "original",
      },
      [200],
    );
    expect(synced.body).toMatchObject({
      id: "drive-selected-upload",
      name: "account.txt",
    });
    expect(uploadRecorder.folderAuthorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-selected",
      "Bearer drive-access-drive-selected",
    ]);
    expect(uploadRecorder.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-selected",
    ]);

    const scopeLookup = mockGoogleDriveFilesList(() => {
      return {
        status: 403,
        body: JSON.stringify({
          error: { details: [{ reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT" }] },
        }),
      };
    });
    for (const mode of ["original", "google"] as const) {
      const scopeRejected = await chat.requestUploadArtifactToGoogleDrive(
        actor,
        artifactId,
        {
          chatThreadId: run.threadId,
          connectionId: selectedAccount.id,
          mode,
        },
        [403],
      );
      expect(scopeRejected.body).toMatchObject({
        error: { code: "GOOGLE_DRIVE_SCOPE_REQUIRED" },
        recovery: { action: "reconnect", connectionId: selectedAccount.id },
      });
    }
    expect(scopeLookup.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-selected",
      "Bearer drive-access-drive-selected",
    ]);
    expect(scopeLookup.queries[0]).toContain(
      "application/vnd.google-apps.folder",
    );
    expect(scopeLookup.queries[1]).toContain("key='vm0FileId'");
    expect(uploadRecorder.metadata).toHaveLength(1);
    expect(uploadRecorder.bodies).toHaveLength(1);

    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: "bdd-drive-default-user-id",
        email: "bdd-drive-default@example.test",
        name: "BDD Drive Default",
      },
    });
    const defaultReconnectStart = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
      { intent: "reconnect", connectionId: defaultAccount.id },
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-default-reconnected",
      state: stateFromAuthorizationUrl(defaultReconnectStart.authorizationUrl),
    });

    const terminalRefresh = mockGoogleDriveConnectorOAuth();
    const terminalStatusRecorder = mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    await expectDriveStatusForFiles(actor, run.threadId, [prepared.id], {
      status: "disconnected",
      recovery: {
        action: "reconnect",
        connectionId: selectedAccount.id,
      },
    });
    expect(terminalStatusRecorder.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-drive-selected",
    ]);
    expect(terminalRefresh.refreshBodies).toHaveLength(1);
    expect(terminalRefresh.refreshBodies[0]?.get("refresh_token")).toBe(
      "drive-refresh-drive-selected",
    );

    const refreshedAccounts = await connectorsApi.listBuiltinConnectorAccounts(
      actor,
      "google-drive",
    );
    expect(
      refreshedAccounts.find((account) => {
        return account.id === defaultAccount.id;
      }),
    ).toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
    expect(
      refreshedAccounts.find((account) => {
        return account.id === selectedAccount.id;
      }),
    ).toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });

    const unavailable = await chat.requestUploadArtifactToGoogleDrive(
      actor,
      artifactId,
      {
        chatThreadId: run.threadId,
        connectionId: selectedAccount.id,
        mode: "original",
      },
      [400],
    );
    expectApiError(unavailable.body);
    expect(unavailable.body.error.message).toBe(
      "Connect Google Drive before syncing artifacts",
    );
    expect(terminalStatusRecorder.authorizationHeaders).toHaveLength(1);
    expect(uploadRecorder.folderAuthorizationHeaders).toHaveLength(2);
    expect(uploadRecorder.authorizationHeaders).toHaveLength(1);

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(run.runId, sandboxHeaders);
  }, 120_000);

  it("lists hosted sites beside run files in catalog and handles Drive connections without refresh token", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    const objectStore = chatCallbacks.acceptChatObjectStorage();

    const run1 = await sendChatRun(actor, {
      prompt: "first artifact run",
    });
    const execution1 = await runExecution(runnerGroup, run1.runId);
    const bearer1 = `Bearer ${okouTokenFromExecution(execution1.execution)}`;
    const ownId = randomUUID();
    const sharedId = randomUUID();
    objectStore.addObject({
      bucket: "test-user-artifacts",
      key: `artifacts/${actor.userId}/${ownId}/page-a.html`,
      size: 128,
    });
    objectStore.addObject({
      bucket: "test-user-artifacts",
      key: `artifacts/${actor.userId}/${sharedId}/page.html`,
      size: 256,
    });
    await chat.completeUploadWithBearer(bearer1, { id: ownId }, [200]);
    await chat.completeUploadWithBearer(bearer1, { id: sharedId }, [200]);
    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(run1.runId, execution1.sandboxHeaders);
    await flushWaitUntilForTest();

    const run2 = await sendChatRun(actor, {
      threadId: run1.threadId,
      prompt: "second artifact run",
    });
    const execution2 = await runExecution(runnerGroup, run2.runId);
    const bearer2 = `Bearer ${okouTokenFromExecution(execution2.execution)}`;
    await chat.completeUploadWithBearer(bearer2, { id: sharedId }, [200]);

    const prepared = await chat.prepareHostedSiteWithBearer(bearer2, {
      site: `bdd-artifact-${randomUUID().slice(0, 8)}`,
      title: "BDD artifact",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [hostedTextFile("/index.html", "<main>artifact run</main>")],
    });
    await chat.completeHostedSiteWithBearer(bearer2, prepared.deploymentId);

    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run1.threadId,
    });
    expect(catalog.artifacts).toHaveLength(3);
    expect(
      catalog.artifacts
        .map((item) => {
          return item.title;
        })
        .sort(),
    ).toStrictEqual(["BDD artifact", "page-a.html", "page.html"]);

    const nextSlug = `${prepared.publicSlug}-renamed`;
    const renamed = await accept(
      setupApp({ context, routes: hostRoutes })(hostContract).updateSiteUrl({
        headers: authHeaders(actor),
        params: { siteId: prepared.siteId },
        body: {
          publicSlug: nextSlug,
          expectedPublicSlug: prepared.publicSlug,
        },
      }),
      [200],
    );
    const siteEntry = catalog.artifacts.find((item) => {
      return item.kind === "hosted-site";
    });
    expect(siteEntry).toBeDefined();
    const detail = await chat.getArtifactCatalogEntry(actor, siteEntry!.id);
    expect(detail).toMatchObject({
      kind: "hosted-site",
      site: { url: renamed.body.url },
    });

    // A Drive connection without a refresh token resolves 401s to "unknown".
    mockGoogleDriveConnectorOAuth({ omitRefreshToken: true });
    const start = await connectorsApi.startOauth(
      actor,
      "google-drive",
      "oauth",
    );
    await connectorsApi.completeOauthCallback("google-drive", {
      code: "drive-no-refresh",
      state: stateFromAuthorizationUrl(start.authorizationUrl),
    });
    mockGoogleDriveFilesList(() => {
      return { status: 401 };
    });
    await expectDriveStatusForFiles(actor, run1.threadId, [ownId, sharedId], {
      status: "unknown",
    });

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(run2.runId, execution2.sandboxHeaders);
  }, 120_000);

  it("keeps files generated beside a hosted site visible in catalog", async () => {
    const { actor, runnerGroup } = await entitledChatActor();
    const objectStore = chatCallbacks.acceptChatObjectStorage();

    const run = await sendChatRun(actor, {
      prompt: "generate media then publish a site",
    });
    await flushWaitUntilForTest();
    const execution = await runExecution(runnerGroup, run.runId);
    const bearer = `Bearer ${okouTokenFromExecution(execution.execution)}`;
    const videoId = randomUUID();
    const imageId = randomUUID();
    const deckId = randomUUID();
    for (const [id, name, size] of [
      [videoId, "kitten.mp4", 2048],
      [imageId, "kitten.jpg", 512],
      [deckId, "kitten.pdf", 128],
    ] as const) {
      objectStore.addObject({
        bucket: "test-user-artifacts",
        key: `artifacts/${actor.userId}/${id}/${name}`,
        size,
      });
    }
    await chat.completeUploadWithBearer(
      bearer,
      { id: videoId, contentType: "video/mp4" },
      [200],
    );
    await chat.completeUploadWithBearer(bearer, { id: imageId }, [200]);
    await chat.completeUploadWithBearer(bearer, { id: deckId }, [200]);

    const prepared = await chat.prepareHostedSiteWithBearer(bearer, {
      site: `bdd-media-${randomUUID().slice(0, 8)}`,
      title: "BDD media",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [hostedTextFile("/index.html", "<main>kitten</main>")],
    });
    await chat.completeHostedSiteWithBearer(bearer, prepared.deploymentId);

    const catalog = await chat.listArtifactCatalog(actor, {
      chatThreadId: run.threadId,
    });
    expect(catalog.artifacts).toHaveLength(4);
    expect(
      catalog.artifacts
        .map((item) => {
          return item.title;
        })
        .sort(),
    ).toStrictEqual(["BDD media", "kitten.jpg", "kitten.mp4", "kitten.pdf"]);

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(run.runId, execution.sandboxHeaders);
  }, 120_000);
});
