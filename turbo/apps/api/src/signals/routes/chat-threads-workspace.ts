import { badRequestMessage, notFound } from "../../lib/error";
import { command, computed } from "ccstate";
import { and, desc, eq, isNotNull, isNull, sql } from "drizzle-orm";
import {
  chatThreadWorkspaceContract,
  type ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import {
  publishChatThreadDetailChangedSafely$,
  publishThreadListChanged$,
} from "../external/realtime";
import { nowDate } from "../../lib/time";
import { chatThreadOrganizationPredicate } from "../services/chat-thread-organization.service";
import { updateOwnedChatThreadWithEvent$ } from "../services/chat-thread-owned-update.service";
import {
  listActiveWorkspaces$,
  upsertWorkspace$,
} from "../services/workspace.service";
import type { RouteEntry } from "../route-entry";

const RECENT_WORKSPACES_LIMIT = 20;
const RECENT_WORKSPACES_SCAN_LIMIT = 80;
const getWorkspaceInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadWorkspaceContract.get));
  const [row] = await get(db$)
    .select({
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
          createdAt: updatedAt,
        },
      },
      signal,
    );
    signal.throwIfAborted();

    if (updated === "conflict") {
      return badRequestMessage("Thread event ID is already in use");
    }
    if (!updated) {
      return notFound("Chat thread not found");
    }

    await set(publishThreadListChanged$, {
      userId: auth.userId,
      orgId: auth.orgId,
    });
    signal.throwIfAborted();
    await set(publishChatThreadDetailChangedSafely$, auth, params.id);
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

export const chatThreadWorkspaceRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadWorkspaceContract.recent,
    handler: authRoute(readAuth, listRecentWorkspacesInner$),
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
