import { upsertWorkspace$ } from "../services/workspace.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import {
  loadNewChatThreadContext$,
  newChatThreadDefaults,
} from "../services/chat-thread-defaults.service";
import { visibleModelSettings } from "../services/model-catalog.service";
import { resolveModelSelectionPin } from "../services/model-selection.service";
import { settle } from "../utils";
import { isForeignKeyViolation, isUniqueViolation } from "../../lib/pg-errors";
import { projectById } from "../services/project.service";
import { command } from "ccstate";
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
  findCommittedClientThread$,
} from "../services/chat-thread.service";
import { chatThreadServiceTierFromCodex } from "../services/chat-thread-event.service";
import { resolveChatModelSettings } from "../services/chat-reasoning-effort.service";
import type { RouteEntry } from "../route-entry";
const createBody$ = bodyResultOf(chatThreadsContract.create);

interface ChatThreadCreateSettings {
  readonly title: string | null;
  readonly selectedModel: string | null;
  readonly codexServiceTier: CodexServiceTier | null;
}

function chatThreadCreatedResponse(
  thread: ExistingChatThread | (CreatedChatThread & ChatThreadCreateSettings),
) {
  return {
    status: 201 as const,
    body: {
      id: thread.id,
      ...(thread.projectId ? { projectId: thread.projectId } : {}),
      title: thread.title,
      createdAt: thread.createdAt.toISOString(),
      selectedModel: thread.selectedModel,
      serviceTier: chatThreadServiceTierFromCodex(thread.codexServiceTier),
    },
  };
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
    // A retry owns the settings from its first delivery, even if a
    // subscription or the default model has since become unavailable.
    const committed = await set(
      findCommittedClientThread$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        clientThreadId: body.data.clientThreadId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (committed) {
      return chatThreadCreatedResponse(committed);
    }
    const { model, serviceTier, reasoningEffort } = body.data;
    const { routing, preference } = await set(
      loadNewChatThreadContext$,
      { orgId: auth.orgId, userId: auth.userId, model },
      signal,
    );
    signal.throwIfAborted();
    const defaults =
      model === undefined
        ? newChatThreadDefaults(routing, preference)
        : {
            pin: resolveModelSelectionPin(routing, model, "configure"),
            codexServiceTier: null,
            modelSettings: visibleModelSettings(
              routing.catalog,
              preference?.modelSettings,
            ),
          };
    if ("status" in defaults.pin) {
      return defaults.pin;
    }
    const tier =
      serviceTier === undefined ? defaults.codexServiceTier : serviceTier;
    const settings = resolveChatModelSettings({
      catalog: routing.catalog,
      pin: defaults.pin,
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
      },
      signal,
    );
    signal.throwIfAborted();
    // The id already belongs to another member, org, or agent. Answer exactly
    // like a thread that does not exist so a collision discloses no ownership.
    if (thread.kind === "client_thread_conflict") {
      return notFound("Chat thread not found");
    }

    return chatThreadCreatedResponse(
      thread.kind === "created"
        ? {
            ...thread,
            title: body.data.title ?? null,
            selectedModel,
            codexServiceTier,
          }
        : thread,
    );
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
      if (result.value.status === 201) {
        // A replay also repairs a notification lost on the first delivery.
        await set(publishThreadListChanged$, {
          userId: auth.userId,
          orgId: auth.orgId,
        });
        signal.throwIfAborted();
      }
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
