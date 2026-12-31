import { upsertWorkspace$ } from "../services/workspace.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$ } from "../external/db";
import { loadNewChatThreadDefaults$ } from "../services/chat-thread-defaults.service";
import { settle } from "../utils";
import { isForeignKeyViolation, isUniqueViolation } from "../../lib/pg-errors";
import { projectById } from "../services/project.service";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  type CodexServiceTier,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";

import { publishThreadListChanged$ } from "../external/realtime";
import { badRequestMessage, notFound } from "../../lib/error";
import {
  type CreatedChatThread,
  type ExistingChatThread,
  createChatThread$,
} from "../services/chat-thread.service";
import {
  isUnavailablePersonalPin,
  resolveModelSelectionPin,
} from "../services/model-selection.service";
import { chatThreadServiceTierFromCodex } from "../services/chat-thread-event.service";
import { resolveChatModelSettings } from "../services/chat-reasoning-effort.service";
import { chatThreadOrganizationPredicate } from "../services/chat-thread-organization.service";
import type { RouteEntry } from "../route-entry";
const createBody$ = bodyResultOf(chatThreadsContract.create);

const committedClientThread$ = computed(async (get) => {
  const body = await get(createBody$);
  if (!body.ok || body.data.clientThreadId === undefined) {
    return undefined;
  }
  const auth = get(organizationAuthContext$);
  const db = get(db$);
  const [thread] = await db
    .select({
      id: chatThreads.id,
      projectId: chatThreads.projectId,
      title: chatThreads.title,
      selectedModel: chatThreads.selectedModel,
      codexServiceTier: chatThreads.codexServiceTier,
      createdAt: chatThreads.createdAt,
    })
    .from(chatThreads)
    .where(
      and(
        eq(chatThreads.id, body.data.clientThreadId),
        eq(chatThreads.userId, auth.userId),
        chatThreadOrganizationPredicate(auth.orgId),
      ),
    )
    .limit(1);
  return thread ? { kind: "existing" as const, ...thread } : undefined;
});

interface ChatThreadCreateSettings {
  readonly title: string | null;
  readonly selectedModel: string | null;
  readonly codexServiceTier: CodexServiceTier | null;
}

function chatThreadCreatedResponse(
  thread: {
    readonly id: string;
    readonly createdAt: Date;
    readonly projectId?: string | null;
  },
  settings: ChatThreadCreateSettings,
) {
  return {
    status: 201 as const,
    body: {
      id: thread.id,
      ...(thread.projectId ? { projectId: thread.projectId } : {}),
      title: settings.title,
      createdAt: thread.createdAt.toISOString(),
      selectedModel: settings.selectedModel,
      serviceTier: chatThreadServiceTierFromCodex(settings.codexServiceTier),
    },
  };
}

/**
 * The created thread, or the one a duplicate delivery replays. A replay answers
 * with the stored settings rather than the repeated request, because the member
 * may have renamed or repinned the thread since the original delivery.
 *
 * A replay is an expected, non-actionable outcome, so it emits no log of its
 * own: the request log already records both deliveries under one
 * `x_client_request_id`, now as two 201s instead of a 201 and a 500.
 */
function chatThreadCreateResponse(
  thread: CreatedChatThread | ExistingChatThread,
  requested: ChatThreadCreateSettings,
) {
  if (thread.kind === "created") {
    return chatThreadCreatedResponse(thread, requested);
  }
  return chatThreadCreatedResponse(thread, {
    title: thread.title,
    selectedModel: thread.selectedModel,
    codexServiceTier: thread.codexServiceTier,
  });
}

const createInner$ = command(
  async ({ get, set }, workspaceId: string | null, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(createBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    if (body.data.initialRemoteAccessOverrides?.length) {
      return badRequestMessage("Standalone remote access is unavailable");
    }
    const { model, serviceTier, reasoningEffort } = body.data;
    const { routing, defaults } = await set(
      loadNewChatThreadDefaults$,
      { orgId: auth.orgId, userId: auth.userId, model },
      signal,
    );
    signal.throwIfAborted();
    const pin =
      model === undefined
        ? defaults
        : resolveModelSelectionPin(routing, model, "configure");
    if ("status" in pin) {
      return pin;
    }
    if (isUnavailablePersonalPin(pin)) {
      return badRequestMessage(
        "The selected personal subscription model is unavailable",
      );
    }
    const tier =
      serviceTier === undefined && model === undefined
        ? defaults.codexServiceTier
        : (serviceTier ?? null);
    const settings = resolveChatModelSettings({
      catalog: routing.catalog,
      pin,
      codexServiceTier: tier === "priority" ? "fast" : tier,
      modelSettings: defaults.modelSettings,
      requested: reasoningEffort,
    });
    if ("status" in settings) {
      return settings;
    }
    const { selectedModel, codexServiceTier, modelSettings } = settings;
    const thread = await set(
      createChatThread$,
      {
        ...(auth.tokenType === "agent" ? { sourceRunId: auth.runId } : {}),
        userId: auth.userId,
        orgId: auth.orgId,
        title: body.data.title,
        projectId: body.data.projectId,
        clientThreadId: body.data.clientThreadId,
        eventId: body.data.eventId,
        selectedModel,
        modelSettings,
        workspace: body.data.workspace,
        workspaceId,
        codexServiceTier,
        committedThread: await get(committedClientThread$),
      },
      signal,
    );
    signal.throwIfAborted();
    // The id already belongs to another member, org, or agent. Answer exactly
    // like a thread that does not exist so a collision discloses no ownership.
    if (thread.kind === "client_thread_conflict") {
      return notFound("Chat thread not found");
    }

    // The thread list invalidation is idempotent, so a replay also repairs a
    // realtime notification the original delivery may have lost.
    await set(publishThreadListChanged$, {
      userId: auth.userId,
      orgId: auth.orgId,
    });
    signal.throwIfAborted();

    return chatThreadCreateResponse(thread, {
      title: body.data.title ?? null,
      selectedModel,
      codexServiceTier,
    });
  },
);

const createWithProject$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(createBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (
      body.data.projectId !== undefined &&
      !(await get(projectById(auth, body.data.projectId)))
    ) {
      return notFound("Project not found");
    }
    let workspaceId: string | null = null;
    if (body.data.workspace !== undefined) {
      const upserted = await set(
        upsertWorkspace$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          deviceId: body.data.workspace.deviceId,
          path: body.data.workspace.path,
        },
        signal,
      );
      if (upserted.status === "connection_not_found") {
        return notFound("Desktop connection not found");
      }
      workspaceId = upserted.workspace.id;
    }

    const result = await settle(set(createInner$, workspaceId, signal), signal);
    if (result.ok) {
      return result.value;
    }
    if (
      body.data.eventId &&
      isUniqueViolation(result.error, "chat_thread_events_pkey")
    ) {
      return badRequestMessage("Thread event ID is already in use");
    }
    if (isForeignKeyViolation(result.error, "chat_threads_project_owner_fk")) {
      return notFound("Project not found");
    }
    throw result.error;
  },
);

export const chatThreadCreateRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadsContract.create,
    handler: authRoute(
      {
        agentAccess: true,
        oauthScope: "okou:chat:send",
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      createWithProject$,
    ),
  },
];
