import { userMessageDocumentSchema } from "@okouai/api-contracts/validators/chat-threads";
import { randomUUID } from "node:crypto";

import {
  chatEventsContract,
  type ChatEvent,
  type ChatRunOptionsRequest,
  type ChatThreadEvent,
  type GenerationTemplateRequest,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { getModelProviderFirewall } from "../../../../lib/model-provider-firewalls";
import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";

import { expect } from "vitest";
import { boolean, literal, object as zObject } from "zod";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { createAppWithRoutes } from "../../../../app-factory-core";
import { mockOptionalEnv } from "../../../../lib/env";
import { computeHmacSignature } from "../../../../lib/webhook-signature/hmac";
import { chatEventsRoutes } from "../../chat-events";
import { chatThreadRoutes } from "../../chat-threads";
import { mailRoutes } from "../../mail";
import { webhooksWorkflowAutomationsRoutes } from "../../webhooks-workflow-automations";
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
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { createRouteMocks } from "./route-test";
const TEST_APP_ROUTES = Object.freeze([
  ...chatEventsRoutes,
  ...chatThreadRoutes,
  ...mailRoutes,
]);

const STAFF_ORG_ID = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";

export const CODEX_WEB_IMAGE_UPLOAD_PROMPT_SNIPPET =
  "okou web upload-file -f <path>";

type CodexSubscriptionModel = "gpt-6-luna" | "gpt-6-sol" | "gpt-6.1-sol";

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

interface ChatRunSendBody {
  readonly prompt: string;
  readonly userMessage?: UserMessageInputDocument;
  readonly threadId?: string;
  readonly clientThreadId?: string;
  readonly clientEventId?: string;
  /** Null selects Auto. */
  readonly model?: string | null;
  readonly runOptions?: ChatRunOptionsRequest;
  readonly template?: GenerationTemplateRequest;
  readonly revokesEventId?: string;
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

interface ChatRunCompletionOptions {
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

interface PiObjectStoreCommand {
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

function piS3ObjectKey(candidate: PiObjectStoreCommand): string | undefined {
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

async function readThreadMessagesAfterBackgroundWork(
  chat: ReturnType<typeof createChatFilesBddApi>,
  actor: ApiTestUser,
  threadId: string,
  predicate: (messages: readonly ChatEvent[]) => boolean,
) {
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

  async function createEntitledActor(
    options: ApiTestUserOptions,
    tier: "pro" | "team",
    personalModelOptions?: Parameters<
      typeof api.ensurePersonalSubscriptionModel
    >[1],
  ): Promise<EntitledChatActor> {
    const actor = bdd.user(options);
    chatCallbacks.acceptChatObjectStorage();
    api.acceptStorageDownloads();
    api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    chatCallbacks.disableVapid();
    const [runnerGroup, { customerId }] = await Promise.all([
      api.configureRunnerGroup(),
      api.grantProEntitlement(actor, {
        ...(options.orgId === STAFF_ORG_ID
          ? {
              customerId: "cus_bdd_chat_events_staff",
              subscriptionId: "sub_bdd_chat_events_staff",
            }
          : {}),
        tier,
        stripeTransport: "http",
      }),
    ]);
    const { providerId } = await api.ensurePersonalSubscriptionModel(
      actor,
      personalModelOptions,
    );
    return {
      actor,
      customerId,
      runnerGroup,
      providerId,
    };
  }

  function entitledChatActor(
    options: ApiTestUserOptions = {},
    tier: "pro" | "team" = "pro",
  ): Promise<EntitledChatActor> {
    return createEntitledActor(options, tier);
  }

  /**
   * An entitled actor with a personal Fable subscription route for sends
   * that must remain executable by the native Runner.
   */
  function entitledNativeChatActor(
    options: ApiTestUserOptions = {},
    tier: "pro" | "team" = "pro",
  ): Promise<EntitledChatActor> {
    return createEntitledActor(options, tier, { model: "claude-fable-5-1" });
  }

  async function connectCodexSubscription(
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

  async function configureCodexSubscriptionModel(
    actor: ApiTestUser,
    options: Parameters<typeof mockCodexDeviceAuthProvider>[0] = {},
    selectedModel: CodexSubscriptionModel = "gpt-6-luna",
  ) {
    const connected = await connectCodexSubscription(actor, options);
    await api.updateUserModelPreference(actor, selectedModel);
    return connected;
  }

  async function sendChatRun(
    actor: ApiTestUser,
    body: ChatRunSendBody,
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
        completion: {},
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
    if (sandboxHeaders) {
      await failChatRun(runId, sandboxHeaders, "Run cancelled");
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
    return body;
  }

  function mockPiObjectStore(): Map<string, Buffer> {
    const objects = new Map<string, Buffer>();
    const fallback = context.mocks.s3.send.getMockImplementation();
    context.mocks.s3.send.mockImplementation((command: unknown) => {
      const candidate = command as PiObjectStoreCommand;
      return (
        mockPiPutObject(objects, candidate) ??
        mockPiDeleteObjects(objects, candidate) ??
        fallback?.(command) ??
        Promise.resolve({})
      );
    });
    return objects;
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
      requestAgentStorageCommit: webhooks.requestAgentStorageCommit,
      requestAgentStoragePrepare: webhooks.requestAgentStoragePrepare,
      requestAgentUsageEvent: webhooks.requestAgentUsageEvent,
      requestClerkWebhook: webhooks.requestClerkWebhook,
      verifyNextClerkWebhook: webhooks.verifyNextClerkWebhook,
    },
    chatCallbacks,
    connectors,
    misc,
    authDeviceSupport,
    routeMocks,
    entitledChatActor,
    entitledNativeChatActor,
    connectCodexSubscription,
    configureCodexSubscriptionModel,
    sendChatRun,
    sendWaitingChatInput,
    queueChatRun,
    expectThreadCreatedModelEvent,
    expectNoThreadModelUpdateEvent,
    runExecution,
    waitForThreadMessages,
    waitForRunStatus,
    completeChatRunOk,
    failChatRun,
    cancelChatRun,
    cancelAndCompleteChatRun,
    chatEventsClient,
    sessionHeaders,
    readThreadProjection,
    requestSendEventRaw,
    requestSendEventWithBearer,
    postThreadPiAutomationEvent,
    mockPiObjectStore,
  };
}
