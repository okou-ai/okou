import { userMessageDocumentSchema } from "@okouai/api-contracts/validators/chat-threads";
import { randomUUID } from "node:crypto";

import { isChatRunTerminalEventType } from "@okouai/api-contracts/contracts/chat-events";
import {
  chatEventsContract,
  chatThreadsContract,
  type ChatEvent,
  type ChatRunOptionsRequest,
  type ChatThreadEvent,
  type GenerationTemplateRequest,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { getModelProviderFirewall } from "../../../../lib/model-provider-firewalls";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";

import { http, HttpResponse } from "msw";
import { expect } from "vitest";
import { boolean, literal, string, object as zObject } from "zod";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { createAppWithRoutes } from "../../../../app-factory-core";
import { env, mockOptionalEnv } from "../../../../lib/env";
import { computeHmacSignature } from "../../../../lib/webhook-signature/hmac";
import { server } from "../../../../mocks/server";
import { seededSkillBundleArchive } from "../../../../test-fixtures/seeded-skill-bundle-archive";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { chatEventsRoutes } from "../../chat-events";
import { chatThreadRoutes } from "../../chat-threads";
import { mailRoutes } from "../../mail";
import { webhooksWorkflowAutomationsRoutes } from "../../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../../workflow-automations";
import {
  createBddApi,
  type ApiTestUser,
  type ApiTestUserOptions,
} from "./api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./api-bdd-auth-device";
import { createAuthDeviceSupportApi } from "./api-bdd-auth-device-support";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import { createConnectorBddApi } from "./api-bdd-connectors";
import { createMiscRoutesApi } from "./api-bdd-misc";
import { createRunsApi } from "./api-bdd-runs";
import { mockPiHistoryUploads } from "./api-bdd-pi-history-uploads";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { chatEventDisplayText } from "./chat-event";
import { createRouteMocks } from "./route-test";
const TEST_APP_ROUTES = Object.freeze([
  ...chatEventsRoutes,
  ...chatThreadRoutes,
  ...mailRoutes,
]);

const STAFF_ORG_ID = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";

export const CODEX_WEB_IMAGE_UPLOAD_PROMPT_SNIPPET =
  "okou web upload-file -f <path>";

export const GPT_PI_BDD_MODELS = [
  "gpt-6-luna",
  "gpt-6-sol",
  "gpt-6.1-sol",
] as const;

export type PiGptBddModel = (typeof GPT_PI_BDD_MODELS)[number];

export const USER_OWNED_GPT_FAST_BDD_ROUTES = GPT_PI_BDD_MODELS.map(
  (selectedModel) => {
    return {
      name: `subscription ${selectedModel}`,
      selectedModel,
      type: "codex-oauth-token",
      endpoint: "https://chatgpt.com/backend-api/codex/responses",
      runtimeModel: selectedModel,
      wireTier: "priority",
    } as const;
  },
);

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

export type PromptMessage = Extract<ChatEvent, { eventType: "input.prompt" }>;

type OutputMessage = Extract<ChatEvent, { eventType: "output.message" }>;

export type RunnerExecutionInput = Awaited<
  ReturnType<ReturnType<typeof createRunsApi>["executionInput"]>
>;

export interface EntitledChatActor {
  readonly actor: ApiTestUser;
  readonly customerId: string;
  readonly runnerGroup: string;
  readonly providerId: string;
}

export interface ChatRunSendBody {
  readonly prompt: string;
  readonly userMessage?: UserMessageInputDocument;
  readonly threadId?: string;
  readonly clientThreadId?: string;
  readonly clientEventId?: string;
  /** Null selects Auto. */
  readonly model?: string | null;
  readonly runOptions?: ChatRunOptionsRequest;
  readonly template?: GenerationTemplateRequest;
  readonly computerUseHostId?: string | null;
  readonly cloudBrowserEnabled?: boolean;
  readonly revokesEventId?: string;
  readonly captureNetworkBodies?: boolean;
}

/**
 * Template markers render inline, so a client that wants the template on its
 * own line sends the blank line as an explicit text part.
 */
export function userMessageWithTemplate(
  prompt: string,
  template: GenerationTemplateRequest,
): UserMessageInputDocument {
  const titleSnapshot = `${template.type[0]?.toUpperCase()}${template.type.slice(1)} template`;
  return {
    version: 1,
    parts: [
      { type: "text", text: prompt },
      { type: "text", text: "\n\n" },
      { type: "template", titleSnapshot, template },
    ],
  };
}

export function requireOrgId(actor: ApiTestUser): string {
  if (!actor.orgId) {
    throw new Error("Expected entitled chat actor to have an org");
  }
  return actor.orgId;
}

export function executionEnvironment(
  execution: RunnerExecutionInput,
): Record<string, string> {
  return {
    ...execution.environment,
    ...execution.platformEnvironment,
  };
}

/** Sandbox-scoped Okou token issued through the trusted execution environment. */
export function okouTokenFromExecution(
  execution: RunnerExecutionInput,
): string {
  const token = executionEnvironment(execution).OKOU_TOKEN;
  if (!token || !token.startsWith("vm0_sandbox_")) {
    throw new Error(
      "Expected the execution platform environment to carry an OKOU_TOKEN",
    );
  }
  return token;
}

/**
 * Complete with native history and exitCode 0. Successful completion requires
 * the native session identity and output references.
 */
export interface ChatRunCompletionOptions {
  readonly cliAgentSessionId?: string;
  readonly cliAgentType?: "claude-code" | "codex" | "pi";
  readonly lastEventSequence?: number;
}

export function userMessages(messages: readonly ChatEvent[]): UserMessage[] {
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

export function eventBackedContents(
  messages: readonly ChatEvent[],
  runId: string,
): OutputMessage[] {
  return messages.filter((message): message is OutputMessage => {
    return message.eventType === "output.message" && message.runId === runId;
  });
}

export function modelProviderSecretPlaceholder(
  type: ModelProviderType,
  secretName: string,
): string {
  const placeholder =
    getModelProviderFirewall(type)?.placeholders?.[secretName];
  if (!placeholder) {
    throw new Error(`Missing model provider placeholder for ${secretName}`);
  }
  return placeholder;
}

export interface PiObjectStoreCommand {
  readonly constructor?: { readonly name?: string };
  readonly input?: {
    readonly Body?: unknown;
    readonly Bucket?: unknown;
    readonly Delete?: {
      readonly Objects?: readonly { readonly Key?: unknown }[];
    };
    readonly Key?: unknown;
  };
}

export function piS3ObjectKey(
  candidate: PiObjectStoreCommand,
): string | undefined {
  const bucket = candidate.input?.Bucket;
  const key = candidate.input?.Key;
  return typeof bucket === "string" && typeof key === "string"
    ? `${bucket}/${key}`
    : undefined;
}

function mockPiPutObject(
  objects: Map<string, Buffer>,
  candidate: PiObjectStoreCommand,
): Promise<unknown> | undefined {
  const objectKey = piS3ObjectKey(candidate);
  if (candidate.constructor?.name !== "PutObjectCommand" || !objectKey) {
    return undefined;
  }
  const body = candidate.input?.Body;
  if (typeof body === "string") {
    objects.set(objectKey, Buffer.from(body, "utf8"));
  } else if (body instanceof Uint8Array) {
    objects.set(objectKey, Buffer.from(body));
  } else {
    throw new Error("Expected Pi S3 writes to use string or byte bodies");
  }
  return Promise.resolve({});
}

function mockPiGetObject(
  objects: Map<string, Buffer>,
  candidate: PiObjectStoreCommand,
): Promise<unknown> | undefined {
  const objectKey = piS3ObjectKey(candidate);
  if (candidate.constructor?.name !== "GetObjectCommand" || !objectKey) {
    return undefined;
  }
  const bytes = objects.get(objectKey);
  return bytes
    ? Promise.resolve({
        ContentLength: bytes.length,
        Body: (async function* () {
          yield bytes;
        })(),
      })
    : undefined;
}

function mockPiDeleteObjects(
  objects: Map<string, Buffer>,
  candidate: PiObjectStoreCommand,
): Promise<unknown> | undefined {
  const bucket = candidate.input?.Bucket;
  if (
    candidate.constructor?.name !== "DeleteObjectsCommand" ||
    typeof bucket !== "string"
  ) {
    return undefined;
  }
  for (const object of candidate.input?.Delete?.Objects ?? []) {
    if (typeof object.Key === "string") {
      objects.delete(`${bucket}/${object.Key}`);
    }
  }
  return Promise.resolve({});
}

export const PI_RESOURCE_ARCHIVE_DOWNLOAD_URL =
  "https://r2.example.com/storage/archive.tar.gz";

export async function readThreadMessagesAfterBackgroundWork(
  chat: ReturnType<typeof createChatFilesBddApi>,
  actor: ApiTestUser,
  threadId: string,
  predicate: (messages: readonly ChatEvent[]) => boolean,
) {
  await flushWaitUntilForTest();
  const page = await chat.listThreadEvents(actor, threadId);
  expect(predicate(page.events)).toBeTruthy();
  return page;
}

export function createChatEventsFixture(context: TestContext) {
  const bdd = createBddApi(context);

  const api = createRunsApi(context);

  const chat = createChatFilesBddApi(context);

  const webhooks = createWebhookCallbackApi(context);

  const chatCallbacks = createChatCallbacksApi(context);

  const connectors = createConnectorBddApi(context);

  const misc = createMiscRoutesApi(context);

  const authDevice = createAuthDeviceApiActions(context);

  const authDeviceSupport = createAuthDeviceSupportApi(context);

  const routeMocks = createRouteMocks(context);

  async function entitledChatActor(
    options: ApiTestUserOptions = {},
    tier: "pro" | "team" = "pro",
  ): Promise<EntitledChatActor> {
    const actor = bdd.user(options);
    chatCallbacks.acceptChatObjectStorage();
    api.acceptStorageDownloads();
    api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    chatCallbacks.disableVapid();
    const runnerGroup = await api.configureRunnerGroup();
    const { customerId } = await api.grantProEntitlement(actor, {
      ...(options.orgId === STAFF_ORG_ID
        ? {
            customerId: "cus_bdd_chat_events_staff",
            subscriptionId: "sub_bdd_chat_events_staff",
          }
        : {}),
      tier,
    });
    const { providerId } = await api.ensurePersonalSubscriptionModel(actor);
    return {
      actor,
      customerId,
      runnerGroup,
      providerId,
    };
  }

  /**
   * An entitled actor with a personal Fable subscription route for sends
   * that must remain executable by the native Runner.
   */
  async function entitledNativeChatActor(
    options: ApiTestUserOptions = {},
    tier: "pro" | "team" = "pro",
  ): Promise<EntitledChatActor> {
    const entitled = await entitledChatActor(options, tier);
    const { providerId } = await api.ensurePersonalSubscriptionModel(
      entitled.actor,
      {
        model: "claude-fable-5-1",
      },
    );
    return { ...entitled, providerId };
  }

  async function configureUserOwnedGptPiModel(
    actor: ApiTestUser,
    route: (typeof USER_OWNED_GPT_FAST_BDD_ROUTES)[number],
  ) {
    const accountId = "subscription-continuity-account";
    const { oauth } = await configureSubscriptionPiModel(
      actor,
      { accountId },
      route.selectedModel,
    );
    return {
      secret: string().parse(oauth.oauthTokenResponses[0]?.access_token),
      accountId,
    };
  }

  async function connectSubscriptionPiModel(
    actor: ApiTestUser,
    options: Parameters<typeof mockCodexDeviceAuthProvider>[0] = {},
  ) {
    const oauth = mockCodexDeviceAuthProvider({
      ...options,
    });
    const started = await authDevice.requestCodexStart(
      actor,
      "personal",
      [200],
      {
        mode: "add",
      },
    );
    if (started.status !== 200) {
      throw new Error("Expected subscription auth to start");
    }
    const completed = await authDevice.requestCodexComplete(
      actor,
      started.body.sessionToken,
      [200],
    );
    if (!("status" in completed.body) || completed.body.status !== "complete") {
      throw new Error("Expected subscription auth to complete");
    }
    return { oauth, accountSourceId: completed.body.provider.id };
  }

  async function configureSubscriptionPiModel(
    actor: ApiTestUser,
    options: Parameters<typeof mockCodexDeviceAuthProvider>[0] = {},
    selectedModel: PiGptBddModel = "gpt-6-luna",
  ) {
    const connected = await connectSubscriptionPiModel(actor, options);
    await api.updateUserModelPreference(actor, selectedModel);
    return connected;
  }

  async function sendChatRun(
    actor: ApiTestUser,
    body: ChatRunSendBody,
    options?: { readonly awaitEnqueuedPick: boolean },
  ): Promise<{ readonly runId: string; readonly threadId: string }> {
    const { template, ...canonicalBody } = body;
    const requestBody = {
      ...canonicalBody,
      ...(template === undefined
        ? {}
        : { userMessage: userMessageWithTemplate(body.prompt, template) }),
      clientEventId: body.clientEventId ?? randomUUID(),
    };
    const sent = await chat.requestSendEvent(actor, requestBody, [201], {});
    if (sent.status !== 201) {
      throw new Error("Expected the entitled chat send to create a run");
    }
    // A successful-run fixture owns the enqueued pick before inspecting its
    // effects. Tests that intentionally hold publication can opt out and
    // observe their own explicit intermediate boundary.
    if (options?.awaitEnqueuedPick !== false) {
      await flushWaitUntilForTest();
    }
    const messages = await waitForThreadMessages(
      actor,
      sent.body.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return (
            message.revokesEventId === requestBody.clientEventId &&
            message.runId !== undefined
          );
        });
      },
    );
    const runId = userMessages(messages.events).find((message) => {
      return message.revokesEventId === requestBody.clientEventId;
    })?.runId;
    if (runId === undefined || runId === null) {
      throw new Error("Expected the entitled chat send to create a run");
    }
    return { runId, threadId: sent.body.threadId };
  }

  async function sendChatRunAfterPick(
    actor: ApiTestUser,
    body: ChatRunSendBody,
  ): Promise<{ readonly runId: string; readonly threadId: string }> {
    return await sendChatRun(actor, body, {
      awaitEnqueuedPick: true,
    });
  }

  /**
   * Send a chat prompt while the organization is at its run limit. The input
   * is accepted without a run; `launchedRun` waits until a later pick launches
   * it as the thread head and returns that run.
   */
  async function sendWaitingChatInput(
    actor: ApiTestUser,
    body: ChatRunSendBody,
  ): Promise<{
    readonly threadId: string;
    readonly launchedRun: () => Promise<{
      readonly runId: string;
      readonly threadId: string;
    }>;
  }> {
    const { template, ...canonicalBody } = body;
    const clientEventId = body.clientEventId ?? randomUUID();
    const sent = await chat.requestSendEvent(
      actor,
      {
        ...canonicalBody,
        ...(template === undefined
          ? {}
          : { userMessage: userMessageWithTemplate(body.prompt, template) }),
        clientEventId,
      },
      [201],
      {},
    );
    if (sent.status !== 201) {
      throw new Error("Expected the at-capacity chat send to be accepted");
    }
    // At capacity the input waits in the thread without a run.
    const threadId = sent.body.threadId;
    const waiting = await chat.listThreadEvents(actor, threadId);
    expect(
      userMessages(waiting.events).filter((message) => {
        return (
          message.revokesEventId === clientEventId &&
          message.runId !== undefined
        );
      }),
    ).toStrictEqual([]);
    const launchedRun = async (): Promise<{
      readonly runId: string;
      readonly threadId: string;
    }> => {
      const messages = await waitForThreadMessages(actor, threadId, (items) => {
        return userMessages(items).some((message) => {
          return (
            message.revokesEventId === clientEventId &&
            message.runId !== undefined
          );
        });
      });
      const runId = userMessages(messages.events).find((message) => {
        return message.revokesEventId === clientEventId;
      })?.runId;
      if (runId === undefined) {
        throw new Error("Expected the picked thread head to launch a run");
      }
      return { runId, threadId };
    };
    return { threadId, launchedRun };
  }

  async function expectThreadCreatedModelEvent(
    actor: ApiTestUser,
    threadId: string,
    selectedModel: string | null,
  ): Promise<void> {
    const threadEvents = await chat.requestThreadEvents(actor, {}, [200]);
    expect(threadEvents.status).toBe(200);
    if (threadEvents.status !== 200) {
      throw new Error("Expected chat thread events to load");
    }
    expect(threadEvents.body.events).toContainEqual(
      expect.objectContaining({
        kind: "created",
        chatThreadId: threadId,
        selectedModel,
      }),
    );
  }

  async function expectNoThreadModelUpdateEvent(
    actor: ApiTestUser,
    threadId: string,
    selectedModel: string,
  ): Promise<void> {
    const threadEvents = await chat.requestThreadEvents(actor, {}, [200]);
    expect(threadEvents.status).toBe(200);
    if (threadEvents.status !== 200) {
      throw new Error("Expected chat thread events to load");
    }
    expect(threadEvents.body.events).not.toContainEqual(
      expect.objectContaining({
        kind: "model_selection_updated",
        chatThreadId: threadId,
        selectedModel,
      }),
    );
  }

  async function runExecution(runId: string): Promise<{
    readonly execution: RunnerExecutionInput;
    readonly sandboxHeaders: { readonly authorization: string };
  }> {
    const execution = await api.executionInput(runId);
    const sandboxHeaders = {
      authorization: `Bearer ${execution.sandboxToken}`,
    };
    return {
      execution,
      sandboxHeaders,
    };
  }

  const waitForThreadMessages = readThreadMessagesAfterBackgroundWork.bind(
    null,
    chat,
  );

  async function waitForRunUserMessage(
    actor: ApiTestUser,
    threadId: string,
    runId: string,
    content: string,
  ): Promise<void> {
    await waitForThreadMessages(actor, threadId, (items) => {
      return userMessages(items).some((message) => {
        return (
          message.runId === runId && chatEventDisplayText(message) === content
        );
      });
    });
  }

  async function waitForRunStatus(
    actor: ApiTestUser,
    runId: string,
    status:
      | "cancelled"
      | "completed"
      | "failed"
      | "pending"
      | "queued"
      | "running"
      | "timeout",
  ): Promise<void> {
    await flushWaitUntilForTest();
    if (status === "running") {
      const queue = await api.readRunQueue(actor);
      expect(
        queue.body.runningTasks.some((task) => {
          return task.runId === runId;
        }),
      ).toBeTruthy();
      return;
    }
    const snapshot = await chat.getThreadSnapshot(actor);
    const threadIds = new Set(
      snapshot.chatThreads.map((thread) => {
        return thread.id;
      }),
    );
    const delta = await chat.requestThreadEvents(
      actor,
      snapshot.latestSeqId === null ? {} : { sinceSeqId: snapshot.latestSeqId },
      [200],
    );
    if (delta.status === 200) {
      for (const event of delta.body.events) {
        if (event.kind === "deleted") {
          threadIds.delete(event.chatThreadId);
        } else {
          threadIds.add(event.chatThreadId);
        }
      }
    }
    for (const threadId of threadIds) {
      const { events } = await chat.listThreadEvents(actor, threadId);
      const terminal = events.find((event) => {
        return (
          event.runId === runId &&
          (event.eventType === "run.completed" ||
            event.eventType === "run.failed" ||
            event.eventType === "run.cancelled")
        );
      });
      if (terminal) {
        const observed =
          terminal.eventType === "run.completed"
            ? "completed"
            : terminal.eventType === "run.failed"
              ? "failed"
              : "cancelled";
        expect(observed).toBe(status);
        return;
      }
      if (
        events.some((event) => {
          return event.runId === runId;
        })
      ) {
        const queue = await api.readRunQueue(actor);
        const isRunning = queue.body.runningTasks.some((task) => {
          return task.runId === runId;
        });
        expect(isRunning ? "running" : "pending").toBe(status);
        return;
      }
    }
    throw new Error(`Expected run ${runId} to be observable in actor threads`);
  }

  async function completeChatRunOk(
    runId: string,
    sandboxHeaders: { readonly authorization: string },
    options: ChatRunCompletionOptions = {},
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
          cliAgentType: options.cliAgentType ?? "claude-code",
          cliAgentSessionId: options.cliAgentSessionId ?? `bdd-cli-${runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
        ...(options.lastEventSequence === undefined
          ? stagedOutputEvents.length === 0
            ? {}
            : {
                lastEventSequence: Math.max(
                  ...stagedOutputEvents.map((event) => {
                    return event.sequenceNumber;
                  }),
                ),
              }
          : { lastEventSequence: options.lastEventSequence }),
      },
      sandboxHeaders,
      [200],
      undefined,
    );
  }

  async function failChatRun(
    runId: string,
    sandboxHeaders: { readonly authorization: string },
    error: string,
  ): Promise<void> {
    await webhooks.requestAgentComplete(
      { runId, exitCode: 1, error },
      sandboxHeaders,
      [200],
    );
  }

  async function cancelChatRun(
    actor: ApiTestUser,
    runId: string,
    sandboxHeaders?: { readonly authorization: string },
  ): Promise<void> {
    await api.requestCancelRun(actor, runId, [200]);
    await flushWaitUntilForTest();
    if (sandboxHeaders) {
      await failChatRun(runId, sandboxHeaders, "Run cancelled");
      await flushWaitUntilForTest();
    }
  }

  async function cancelAndCompleteChatRun(actor: ApiTestUser, runId: string) {
    const execution = await api.executionInput(runId);
    await cancelChatRun(actor, runId, {
      authorization: `Bearer ${execution.sandboxToken}`,
    });
  }

  /** Hold a real Thread input behind an executing Run until the caller launches it. */
  async function queueChatRun(
    actor: ApiTestUser,
    body: ChatRunSendBody,
    onBlocker?: (receipt: {
      readonly runId: string;
      readonly threadId: string;
      readonly sandboxToken: string;
    }) => void,
  ) {
    const blocker = await sendChatRun(actor, {
      model: body.model,
      prompt: "Hold the following input until its configuration is ready",
    });
    const execution = await api.executionInput(blocker.runId);
    const receipt = {
      runId: blocker.runId,
      threadId: blocker.threadId,
      sandboxToken: execution.sandboxToken,
    };
    onBlocker?.(receipt);
    const waiting = await sendWaitingChatInput(actor, {
      ...body,
      threadId: blocker.threadId,
    });
    return {
      blocker: receipt,
      async launch() {
        await cancelAndCompleteChatRun(actor, blocker.runId);
        return await waiting.launchedRun();
      },
    };
  }

  function chatEventsClient() {
    return setupApp({
      context,
      routes: chatEventsRoutes,
    })(chatEventsContract);
  }

  function chatThreadsClient() {
    return setupApp({ context, routes: chatThreadRoutes })(chatThreadsContract);
  }

  function sessionHeaders(actor: ApiTestUser): {
    readonly authorization: string;
  } {
    routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
    return { authorization: "Bearer clerk-session" };
  }

  async function readThreadProjection(actor: ApiTestUser, threadId: string) {
    const snapshot = await chat.getThreadSnapshot(actor);
    const events: ChatThreadEvent[] = [];
    let cursor = snapshot.latestSeqId;

    for (let page = 0; page < 20; page++) {
      const response = await chat.requestThreadEvents(
        actor,
        cursor ? { sinceSeqId: cursor } : {},
        [200],
      );
      expect(response.status).toBe(200);
      if (response.status !== 200) {
        throw new Error("Expected chat thread events to load");
      }

      const sequencedEvents = response.body.events.map((event) => {
        if (event.seqId === undefined) {
          throw new Error("Expected chat thread event sequence ID");
        }
        return { ...event, seqId: event.seqId };
      });
      events.push(...sequencedEvents);
      if (!response.body.hasMore) {
        break;
      }

      const lastEvent = sequencedEvents.at(-1);
      if (!lastEvent) {
        throw new Error("Expected paginated chat thread events");
      }
      cursor = lastEvent.seqId;
    }

    const thread = replayChatThreadEvents(snapshot.chatThreads, events).find(
      (candidate) => {
        return candidate.id === threadId;
      },
    );
    if (!thread) {
      throw new Error("Expected chat thread event projection");
    }
    return thread;
  }

  /**
   * Raw chat send through the Hono app, for statuses the typed contract does
   * not model (precedent: requestListAutomationsRaw in api-bdd-runs).
   */
  async function requestSendEventRaw(
    actor: ApiTestUser,
    body: ChatRunSendBody & {
      readonly userMessage: UserMessageInputDocument;
      readonly hasTextContent: boolean;
    },
    signal: AbortSignal = context.signal,
  ): Promise<{ readonly status: number; readonly body: unknown }> {
    const headers = sessionHeaders(actor);
    const app = createAppWithRoutes({
      signal,
      routes: TEST_APP_ROUTES,
    });
    const response = await app.request("/api/chat/events", {
      method: "POST",
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify(body),
    });
    const responseBody: unknown = await response.json();
    return { status: response.status, body: responseBody };
  }

  /** Chat send authenticated by a run-scoped sandbox bearer token. */
  async function requestSendEventWithBearer(
    token: string,
    body: {
      readonly clientEventId?: string;
      readonly clientThreadId?: string;
      readonly prompt: string;
      readonly threadId?: string;
      readonly model?: string;
      readonly runOptions?: ChatRunOptionsRequest;
      readonly userMessage?: UserMessageInputDocument;
    },
    statuses: readonly (201 | 400 | 401 | 403 | 404 | 409)[],
  ) {
    return await accept(
      chatEventsClient().send({
        headers: { authorization: `Bearer ${token}` },
        body: {
          ...body,
          hasTextContent: true,
          userMessage: userMessageDocumentSchema.parse(
            body.userMessage ?? {
              version: 1,
              parts: [{ type: "text", text: body.prompt }],
            },
          ),
        },
      }),
      statuses,
    );
  }

  function threadPiAutomationsClient() {
    return setupApp({
      context,
      routes: workflowAutomationsRoutes,
    })(workflowAutomationsContract);
  }

  async function postThreadPiAutomationEvent(args: {
    readonly webhookUrl: string;
    readonly webhookSecret: string;
    readonly payload: string;
    readonly timestamp: number;
  }) {
    const rawBody = JSON.stringify({ event: args.payload });
    const timestamp = args.timestamp;
    const response = await createAppWithRoutes({
      signal: context.signal,
      routes: webhooksWorkflowAutomationsRoutes,
    }).request(new URL(args.webhookUrl).pathname, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "X-Okou-Timestamp": String(timestamp),
        "X-Okou-Signature": computeHmacSignature(
          rawBody,
          args.webhookSecret,
          timestamp,
        ),
      },
      body: rawBody,
    });
    expect(response.status).toBe(200);
    const body = zObject({
      success: literal(true),
      duplicate: boolean(),
    }).parse(await response.json());
    // The webhook enqueues and returns; the pick runs in the background.
    await flushWaitUntilForTest();
    return body;
  }

  async function lastThreadPiAutomationRun(
    actor: ApiTestUser,
    threadId: string,
  ) {
    // Automation triggers only enqueue; their picks run in the background.
    await flushWaitUntilForTest();
    const page = await chat.listThreadEvents(actor, threadId);
    const event = [...page.events].reverse().find((item) => {
      return (
        item.eventType === "input.prompt" &&
        item.userMessage.parts.some((part) => {
          return part.type === "automation";
        })
      );
    });
    if (event?.eventType !== "input.prompt" || !event.runId) {
      throw new Error("Expected an admitted Automation run");
    }
    return event.runId;
  }

  async function expectThreadPiTerminal(
    actor: ApiTestUser,
    threadId: string,
    runId: string,
  ) {
    await waitForRunStatus(actor, runId, "completed");
    await flushWaitUntilForTest();
    const page = await chat.listThreadEvents(actor, threadId);
    expect(
      page.events
        .filter((event) => {
          return (
            event.runId === runId && isChatRunTerminalEventType(event.eventType)
          );
        })
        .map((event) => {
          return event.eventType;
        }),
    ).toStrictEqual(["run.completed"]);
  }

  async function launchGptPiSandbox(
    actor: ApiTestUser,
    runId: string,
    tier: "fast" | undefined,
  ) {
    const input = await api.executionInput(runId);
    const queue = await api.readRunQueue(actor);
    expect(
      queue.body.runningTasks.some((task) => {
        return task.runId === runId;
      }),
    ).toBeTruthy();
    if (tier === "fast") {
      expect(input.piModelConfig).toMatchObject({ serviceTier: tier });
    }
    return input;
  }

  function mockPiObjectStore(): Map<string, Buffer> {
    const objects = new Map<string, Buffer>();
    mockPiHistoryUploads(context, objects);
    const fallback = context.mocks.s3.send.getMockImplementation();
    context.mocks.s3.send.mockImplementation((command: unknown) => {
      const candidate = command as PiObjectStoreCommand;
      return (
        mockPiPutObject(objects, candidate) ??
        mockPiGetObject(objects, candidate) ??
        mockPiDeleteObjects(objects, candidate) ??
        fallback?.(command) ??
        Promise.resolve({})
      );
    });
    return objects;
  }

  function uploadedPiS3Object(objectKey: string): Buffer | undefined {
    for (const [command] of [...context.mocks.s3.send.mock.calls].reverse()) {
      const candidate = command as PiObjectStoreCommand;
      if (
        candidate.constructor?.name === "PutObjectCommand" &&
        piS3ObjectKey(candidate) === objectKey
      ) {
        if (typeof candidate.input?.Body === "string") {
          return Buffer.from(candidate.input.Body, "utf8");
        }
        if (!(candidate.input?.Body instanceof Uint8Array)) {
          throw new Error(
            `Expected uploaded Pi S3 object bytes for ${objectKey}`,
          );
        }
        return Buffer.from(candidate.input.Body);
      }
    }
    return undefined;
  }

  function piS3Object(objectKey: string): Buffer {
    const uploaded = uploadedPiS3Object(objectKey);
    if (uploaded) {
      return uploaded;
    }
    const bucketPrefix = `${env("R2_USER_STORAGES_BUCKET_NAME")}/`;
    const seeded = objectKey.startsWith(bucketPrefix)
      ? seededSkillBundleArchive(objectKey.slice(bucketPrefix.length))
      : undefined;
    if (seeded) {
      return seeded;
    }
    throw new Error(`Expected Pi S3 object ${objectKey}`);
  }

  function mockPiResourceArchiveDownloads(
    unavailable = false,
    onRead?: () => void,
  ): void {
    server.use(
      http.get(PI_RESOURCE_ARCHIVE_DOWNLOAD_URL, ({ request }) => {
        onRead?.();
        if (unavailable) {
          return HttpResponse.json(
            { error: "archive unavailable" },
            { status: 503 },
          );
        }
        const objectKey = new URL(request.url).searchParams.get("object");
        if (!objectKey) {
          throw new Error("Expected Pi resource archive object identity");
        }
        return new HttpResponse(piS3Object(objectKey), {
          headers: { "content-type": "application/gzip" },
        });
      }),
    );
  }

  async function completeSandboxFirstPiRun(args: {
    readonly actor: ApiTestUser;
    readonly answer: string;
    readonly outputTokens?: number;
    readonly responsesModel?: {
      readonly provider: "openai" | "deepseek" | "openrouter";
      readonly model: string;
    };
    readonly historyObjects: Map<string, Buffer>;
    readonly execution: Awaited<ReturnType<typeof runExecution>>;
    readonly prompt: string;
    readonly run: { readonly runId: string; readonly threadId: string };
  }): Promise<void> {
    await webhooks.requestAgentEvents(
      {
        runId: args.run.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: args.answer }] },
          },
          { type: "result", sequenceNumber: 2, result: args.answer },
        ],
      },
      args.execution.sandboxHeaders,
      [200],
    );
    await webhooks.requestAgentComplete(
      {
        runId: args.run.runId,
        exitCode: 0,
        lastEventSequence: 2,
        completion: {
          cliAgentType: "pi",
          cliAgentSessionId: args.run.threadId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      args.execution.sandboxHeaders,
      [200],
      undefined,
    );
    await waitForRunStatus(args.actor, args.run.runId, "completed");
    await flushWaitUntilForTest();
  }

  return {
    bdd: {
      acceptStorageWrites: bdd.acceptStorageWrites,
      completeOnboarding: bdd.completeOnboarding,
      provisionWorkspace: bdd.provisionWorkspace,
      readMe: bdd.readMe,
      readOnboardingStatus: bdd.readOnboardingStatus,
      user: bdd.user,
    },
    api: {
      acceptStorageDownloads: api.acceptStorageDownloads,
      acceptTelemetryIngest: api.acceptTelemetryIngest,
      executionInput: api.executionInput,
      configureRunnerGroup: api.configureRunnerGroup,
      createCliToken: api.createCliToken,
      createPersonalModelProvider: api.createPersonalModelProvider,
      createThreadRun: api.createThreadRun,
      declareSteeredInput: api.declareSteeredInput,
      ensurePersonalSubscriptionModel: api.ensurePersonalSubscriptionModel,
      grantProEntitlement: api.grantProEntitlement,
      heartbeatRunner: api.heartbeatRunner,
      nextSteerableInput: api.nextSteerableInput,
      readBillingStatus: api.readBillingStatus,
      readThreadRunOutcome: api.readThreadRunOutcome,
      readRunQueue: api.readRunQueue,
      requestCancelRun: api.requestCancelRun,
      requestDeclareSteeredInputAs: api.requestDeclareSteeredInputAs,
      requestNextSteerableInputAs: api.requestNextSteerableInputAs,
      updateUserModelPreference: api.updateUserModelPreference,
    },
    chat,
    webhooks: {
      configureClerkWebhookSecret: webhooks.configureClerkWebhookSecret,
      requestAgentComplete: webhooks.requestAgentComplete,
      requestAgentEvents: webhooks.requestAgentEvents,
      requestAgentRunOutputs: webhooks.requestAgentRunOutputs,
      requestAgentStorageCommit: webhooks.requestAgentStorageCommit,
      requestAgentStoragePrepare: webhooks.requestAgentStoragePrepare,
      requestAgentUsageEvent: webhooks.requestAgentUsageEvent,
      requestClerkWebhook: webhooks.requestClerkWebhook,
      verifyNextClerkWebhook: webhooks.verifyNextClerkWebhook,
    },
    chatCallbacks,
    connectors,
    misc,
    authDevice,
    authDeviceSupport,
    routeMocks,
    entitledChatActor,
    entitledNativeChatActor,
    configureUserOwnedGptPiModel,
    connectSubscriptionPiModel,
    configureSubscriptionPiModel,
    sendChatRun,
    sendChatRunAfterPick,
    sendWaitingChatInput,
    queueChatRun,
    expectThreadCreatedModelEvent,
    expectNoThreadModelUpdateEvent,
    runExecution,
    waitForThreadMessages,
    waitForRunUserMessage,
    waitForRunStatus,
    completeChatRunOk,
    failChatRun,
    cancelChatRun,
    cancelAndCompleteChatRun,
    chatEventsClient,
    chatThreadsClient,
    sessionHeaders,
    readThreadProjection,
    requestSendEventRaw,
    requestSendEventWithBearer,
    threadPiAutomationsClient,
    postThreadPiAutomationEvent,
    lastThreadPiAutomationRun,
    expectThreadPiTerminal,
    launchGptPiSandbox,
    mockPiObjectStore,
    uploadedPiS3Object,
    piS3Object,
    mockPiResourceArchiveDownloads,
    completeSandboxFirstPiRun,
  };
}
