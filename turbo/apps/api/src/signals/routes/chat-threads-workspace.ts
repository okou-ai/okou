import { command, computed } from "ccstate";
import { and, desc, eq, isNotNull, isNull, sql } from "drizzle-orm";
import {
  chatThreadWorkspaceContract,
  type ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";
import { workspaceDirectoryListingSchema } from "@okouai/api-contracts/contracts/desktop-directories-schemas";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { computerUseCommands } from "@okouai/db/schema/computer-use-host";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import { db$ } from "../external/db";
import {
  publishChatThreadDetailChangedSafely,
  publishComputerUsePipeWake,
  publishThreadListChanged,
} from "../external/realtime";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { chatThreadOrganizationPredicate } from "../services/chat-thread-organization.service";
import { updateOwnedChatThreadWithEvent$ } from "../services/chat-thread-owned-update.service";
import {
  createComputerUseCommand$,
  getComputerUseCommand$,
  notifyQueuedComputerUseCommand$,
  resolveDirectoryPipeAccess$,
} from "../services/computer-use.service";
import {
  createPipeGrant,
  pipeRelayUrl,
  signPipeHostGrant,
  verifyPipeClientSignature,
} from "../services/pipe-grant";
import { remoteDeviceAllowed } from "../services/remote-device-access";
import {
  listActiveWorkspaces$,
  upsertWorkspace$,
} from "../services/workspace.service";
import type { RouteEntry } from "../route-entry";

const RECENT_WORKSPACES_LIMIT = 20;
const RECENT_WORKSPACES_SCAN_LIMIT = 80;
const WORKSPACE_DIRECTORY_LIST_TIMEOUT_MS = 15_000;
const DIRECTORY_PIPE_PORT = 1;
const DIRECTORY_PIPE_MAX_TTL_SECONDS = 15 * 60;

const deviceAccessRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "REMOTE_DEVICE_ACCESS_REQUIRED",
      message: "Device access approval is required to browse folders",
    }),
  }),
});

const getWorkspaceInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadWorkspaceContract.get));
  const [row] = await get(db$)
    .select({
      threadId: chatThreads.id,
      workspace: chatThreads.workspace,
    })
    .from(chatThreads)
    .where(
      and(
        eq(chatThreads.id, params.id),
        eq(chatThreads.userId, auth.userId),
        chatThreadOrganizationPredicate(auth.orgId),
      ),
    )
    .limit(1);

  if (!row) {
    return notFound("Chat thread not found");
  }

  return {
    status: 200 as const,
    body: {
      workspace: chatThreadWorkspaceSchema.nullable().parse(row.workspace),
    },
  };
});

const updateWorkspaceBody$ = bodyResultOf(chatThreadWorkspaceContract.update);

const updateWorkspaceInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(chatThreadWorkspaceContract.update));
    const body = await get(updateWorkspaceBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const nextWorkspace = body.data.workspace;
    let nextWorkspaceId: string | null = null;
    if (nextWorkspace !== null) {
      const upserted = await set(
        upsertWorkspace$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          connectionId: nextWorkspace.connectionId,
          path: nextWorkspace.path,
        },
        signal,
      );
      if (upserted.status === "connection_not_found") {
        return notFound("Desktop connection not found");
      }
      nextWorkspaceId = upserted.workspace.id;
    }

    const updatedAt = nowDate();
    const updated = await set(
      updateOwnedChatThreadWithEvent$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        threadId: params.id,
        set: {
          workspace: nextWorkspace,
          workspaceId: nextWorkspaceId,
          updatedAt,
        },
        event: {
          kind: "workspace_updated",
          eventId: body.data.eventId,
          workspace: nextWorkspace,
          createdAt: updatedAt,
        },
      },
      signal,
    );
    signal.throwIfAborted();

    if (!updated) {
      return notFound("Chat thread not found");
    }

    await publishThreadListChanged({ userId: auth.userId, orgId: auth.orgId });
    signal.throwIfAborted();
    await publishChatThreadDetailChangedSafely(auth.userId, params.id);
    signal.throwIfAborted();

    return {
      status: 200 as const,
      body: { workspace: nextWorkspace },
    };
  },
);

const listRecentWorkspacesInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const activeWorkspaces = await set(
      listActiveWorkspaces$,
      { orgId: auth.orgId, userId: auth.userId },
      signal,
    );
    signal.throwIfAborted();

    const seen = new Set<string>();
    const workspaces: ChatThreadWorkspace[] = [];
    for (const workspace of activeWorkspaces) {
      const key = `${workspace.connectionId}\0${workspace.path}`;
      if (seen.has(key)) {
        continue;
      }
      seen.add(key);
      workspaces.push({
        connectionId: workspace.connectionId,
        path: workspace.path,
      });
      if (workspaces.length >= RECENT_WORKSPACES_LIMIT) {
        return {
          status: 200 as const,
          body: { workspaces },
        };
      }
    }

    const rows = await get(db$)
      .select({
        workspace: chatThreads.workspace,
      })
      .from(chatThreads)
      .innerJoin(
        computerUseHosts,
        and(
          eq(
            computerUseHosts.id,
            sql`(${chatThreads.workspace} ->> 'connectionId')::uuid`,
          ),
          eq(computerUseHosts.orgId, chatThreads.orgId),
          eq(computerUseHosts.userId, chatThreads.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .where(
        and(
          eq(chatThreads.userId, auth.userId),
          chatThreadOrganizationPredicate(auth.orgId),
          isNotNull(chatThreads.workspace),
        ),
      )
      .orderBy(desc(chatThreads.updatedAt), desc(chatThreads.id))
      .limit(RECENT_WORKSPACES_SCAN_LIMIT);
    signal.throwIfAborted();

    for (const row of rows) {
      const workspace = chatThreadWorkspaceSchema
        .nullable()
        .parse(row.workspace);
      if (workspace === null) {
        continue;
      }
      const key = `${workspace.connectionId}\0${workspace.path}`;
      if (seen.has(key)) {
        continue;
      }
      seen.add(key);
      workspaces.push(workspace);
      if (workspaces.length >= RECENT_WORKSPACES_LIMIT) {
        break;
      }
    }

    return {
      status: 200 as const,
      body: { workspaces },
    };
  },
);

const browseDirectoriesBody$ = bodyResultOf(
  chatThreadWorkspaceContract.browseDirectories,
);

const browseDirectoriesInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(browseDirectoriesBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const [host] = await get(db$)
      .select({
        id: computerUseHosts.id,
        deviceAllowed: sql`${remoteDeviceAllowed(computerUseHosts)}`.mapWith(
          pgBooleanDecoder,
        ),
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, body.data.connectionId),
          eq(computerUseHosts.orgId, auth.orgId),
          eq(computerUseHosts.userId, auth.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!host) {
      return notFound("Desktop connection not found");
    }
    if (!host.deviceAllowed) {
      return deviceAccessRequired;
    }

    const result = await set(
      createComputerUseCommand$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        targetHostId: body.data.connectionId,
        kind: "directories.list",
        payload: body.data.path ? { path: body.data.path } : {},
        timeoutMs: WORKSPACE_DIRECTORY_LIST_TIMEOUT_MS,
        requireDeviceAccess: true,
      },
      signal,
    );
    signal.throwIfAborted();

    if (
      result.status === "device_access_required" ||
      result.status === "shell_authorization_required"
    ) {
      return deviceAccessRequired;
    }
    if (result.status === "no_host") {
      return notFound("Desktop connection not found");
    }
    if (result.status === "host_offline") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_OFFLINE",
            message: "Desktop computer is offline",
          },
        },
      };
    }
    if (result.status === "host_unsupported") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_UNSUPPORTED",
            message: "Update Okou Desktop on this computer to browse folders",
          },
        },
      };
    }
    if (result.status === "host_ambiguous") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "CONFLICT",
            message: "Multiple active computer-use hosts are online",
          },
        },
      };
    }

    waitUntil(
      set(
        notifyQueuedComputerUseCommand$,
        result.commandId,
        result.notifyHosts,
        signal,
      ),
    );
    return {
      status: 200 as const,
      body: {
        commandId: result.commandId,
        status: result.commandStatus,
      },
    };
  },
);

const getDirectoryListingParams$ = pathParamsOf(
  chatThreadWorkspaceContract.getDirectoryListing,
);

const getDirectoryListingInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const auth = get(organizationAuthContext$);
    const params = get(getDirectoryListingParams$);

    const result = await set(
      getComputerUseCommand$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        commandId: params.commandId,
        kind: "directories.list",
        requireDeviceAccess: true,
      },
      signal,
    );
    signal.throwIfAborted();

    if (!result) {
      const [existing] = await get(db$)
        .select({ id: computerUseCommands.id })
        .from(computerUseCommands)
        .where(
          and(
            eq(computerUseCommands.id, params.commandId),
            eq(computerUseCommands.orgId, auth.orgId),
            eq(computerUseCommands.userId, auth.userId),
            eq(computerUseCommands.kind, "directories.list"),
            isNull(computerUseCommands.runId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      return existing
        ? deviceAccessRequired
        : notFound("Directory listing not found");
    }

    if (result.status === "queued" || result.status === "running") {
      return {
        status: 200 as const,
        body: { status: result.status },
      };
    }
    if (result.status === "failed") {
      return {
        status: 200 as const,
        body: {
          status: "failed" as const,
          error: result.error ?? {
            code: "command_failed",
            message: "Unable to list folders",
          },
        },
      };
    }

    const parsed = workspaceDirectoryListingSchema.safeParse(result.result);
    if (!parsed.success) {
      return {
        status: 200 as const,
        body: {
          status: "failed" as const,
          error: {
            code: "invalid_response",
            message: "Desktop returned an invalid directory listing",
          },
        },
      };
    }
    return {
      status: 200 as const,
      body: {
        status: "succeeded" as const,
        listing: parsed.data,
      },
    };
  },
);

const createDirectoryPipeBody$ = bodyResultOf(
  chatThreadWorkspaceContract.createDirectoryPipe,
);

const createDirectoryPipeInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const body = await get(createDirectoryPipeBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const access = await set(
      resolveDirectoryPipeAccess$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        targetHostId: body.data.connectionId,
      },
      signal,
    );
    signal.throwIfAborted();

    if (access.status === "not_found") {
      return notFound("Desktop connection not found");
    }
    if (access.status === "device_access_required") {
      return deviceAccessRequired;
    }
    if (access.status === "host_offline") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_OFFLINE",
            message: "Desktop computer is offline",
          },
        },
      };
    }
    if (access.status === "host_unsupported") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_UNSUPPORTED",
            message: "Update Okou Desktop on this computer to browse folders",
          },
        },
      };
    }
    if (!access.supportsDirectoryPipe) {
      return {
        status: 200 as const,
        body: { mode: "legacy" as const },
      };
    }

    const ttlSeconds = Math.min(
      DIRECTORY_PIPE_MAX_TTL_SECONDS,
      access.maxTtlSeconds ?? DIRECTORY_PIPE_MAX_TTL_SECONDS,
    );
    const grant = createPipeGrant({
      orgId: auth.orgId,
      userId: auth.userId,
      port: DIRECTORY_PIPE_PORT,
      maxTtlSeconds: ttlSeconds,
    });
    const relayUrl = pipeRelayUrl();
    await publishComputerUsePipeWake(
      {
        userId: auth.userId,
        orgId: auth.orgId,
        hostId: access.hostId,
        connectionGeneration: access.connectionGeneration,
      },
      {
        pipeId: grant.pipeId,
        sub: grant.sub,
        port: grant.port,
        exp: grant.exp,
        hostSig: grant.hostSig,
        mode: "directories",
        relayUrl,
      },
    );
    signal.throwIfAborted();

    return {
      status: 200 as const,
      body: {
        mode: "pipe" as const,
        pipeId: grant.pipeId,
        sub: grant.sub,
        port: grant.port,
        exp: grant.exp,
        clientSig: grant.clientSig,
        relayUrl,
      },
    };
  },
);

const wakeDirectoryPipeBody$ = bodyResultOf(
  chatThreadWorkspaceContract.wakeDirectoryPipe,
);

const wakeDirectoryPipeInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const body = await get(wakeDirectoryPipeBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const access = await set(
      resolveDirectoryPipeAccess$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        targetHostId: body.data.connectionId,
      },
      signal,
    );
    signal.throwIfAborted();

    if (access.status === "not_found") {
      return notFound("Desktop connection not found");
    }
    if (access.status === "device_access_required") {
      return deviceAccessRequired;
    }
    if (access.status === "host_offline") {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_OFFLINE",
            message: "Desktop computer is offline",
          },
        },
      };
    }
    if (access.status === "host_unsupported" || !access.supportsDirectoryPipe) {
      return {
        status: 409 as const,
        body: {
          error: {
            code: "HOST_UNSUPPORTED",
            message: "Update Okou Desktop on this computer to browse folders",
          },
        },
      };
    }
    if (
      !verifyPipeClientSignature({
        pipeId: body.data.pipeId,
        orgId: auth.orgId,
        userId: auth.userId,
        port: body.data.port,
        exp: body.data.exp,
        clientSig: body.data.clientSig,
      })
    ) {
      return deviceAccessRequired;
    }

    const hostSig = signPipeHostGrant({
      pipeId: body.data.pipeId,
      orgId: auth.orgId,
      userId: auth.userId,
      port: body.data.port,
      exp: body.data.exp,
    });
    await publishComputerUsePipeWake(
      {
        userId: auth.userId,
        orgId: auth.orgId,
        hostId: access.hostId,
        connectionGeneration: access.connectionGeneration,
      },
      {
        pipeId: body.data.pipeId,
        sub: `${auth.orgId}:${auth.userId}`,
        port: body.data.port,
        exp: body.data.exp,
        hostSig,
        mode: "directories",
        relayUrl: pipeRelayUrl(),
      },
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: { ok: true as const } };
  },
);

const readAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "chat-thread:read",
  oauthScope: "okou:chat:read",
} as const;

const writeAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "chat-thread:write",
  oauthScope: "okou:chat:send",
} as const;

const browseSessionAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

export const chatThreadWorkspaceRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadWorkspaceContract.recent,
    handler: authRoute(readAuth, listRecentWorkspacesInner$),
  },
  {
    route: chatThreadWorkspaceContract.browseDirectories,
    handler: authRoute(browseSessionAuth, browseDirectoriesInner$),
  },
  {
    route: chatThreadWorkspaceContract.getDirectoryListing,
    handler: authRoute(browseSessionAuth, getDirectoryListingInner$),
  },
  {
    route: chatThreadWorkspaceContract.createDirectoryPipe,
    handler: authRoute(browseSessionAuth, createDirectoryPipeInner$),
  },
  {
    route: chatThreadWorkspaceContract.wakeDirectoryPipe,
    handler: authRoute(browseSessionAuth, wakeDirectoryPipeInner$),
  },
  {
    route: chatThreadWorkspaceContract.get,
    handler: authRoute(readAuth, getWorkspaceInner$),
  },
  {
    route: chatThreadWorkspaceContract.update,
    handler: authRoute(writeAuth, updateWorkspaceInner$),
  },
];
