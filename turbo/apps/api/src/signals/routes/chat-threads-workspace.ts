import { command, computed } from "ccstate";
import { and, desc, eq, isNotNull, isNull } from "drizzle-orm";
import {
  chatThreadWorkspaceContract,
  type ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { publishChatThreadDetailChangedSafely } from "../external/realtime";
import { notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import {
  chatThreadOrganizationCondition,
  chatThreadOrganizationPredicate,
} from "../services/chat-thread-organization.service";
import type { RouteEntry } from "../route-entry";

const RECENT_WORKSPACES_LIMIT = 20;
const RECENT_WORKSPACES_SCAN_LIMIT = 80;

export const workspaceDesktopConnectionExists$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({ id: computerUseHosts.id })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, params.connectionId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return host !== undefined;
  },
);

const getWorkspaceInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadWorkspaceContract.get));
  const [row] = await get(db$)
    .select({
      threadId: chatThreads.id,
      workspacePath: chatThreads.workspacePath,
      activeConnectionId: computerUseHosts.id,
    })
    .from(chatThreads)
    .leftJoin(
      computerUseHosts,
      and(
        eq(computerUseHosts.id, chatThreads.workspaceConnectionId),
        eq(computerUseHosts.orgId, chatThreads.orgId),
        eq(computerUseHosts.userId, chatThreads.userId),
        isNull(computerUseHosts.revokedAt),
      ),
    )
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

  const workspace: ChatThreadWorkspace | null =
    row.activeConnectionId !== null && row.workspacePath !== null
      ? {
          connectionId: row.activeConnectionId,
          path: row.workspacePath,
        }
      : null;

  return {
    status: 200 as const,
    body: { workspace },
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
    if (nextWorkspace !== null) {
      const connectionExists = await set(
        workspaceDesktopConnectionExists$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          connectionId: nextWorkspace.connectionId,
        },
        signal,
      );
      if (!connectionExists) {
        return notFound("Desktop connection not found");
      }
    }

    const [updated] = await set(writeDb$)
      .update(chatThreads)
      .set({
        workspaceConnectionId: nextWorkspace?.connectionId ?? null,
        workspacePath: nextWorkspace?.path ?? null,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(chatThreads.id, params.id),
          eq(chatThreads.userId, auth.userId),
          chatThreadOrganizationCondition(auth.orgId),
        ),
      )
      .returning({ id: chatThreads.id });
    signal.throwIfAborted();

    if (!updated) {
      return notFound("Chat thread not found");
    }

    await publishChatThreadDetailChangedSafely(auth.userId, params.id);
    signal.throwIfAborted();

    return {
      status: 200 as const,
      body: { workspace: nextWorkspace },
    };
  },
);

const listRecentWorkspacesInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const rows = await get(db$)
    .select({
      connectionId: computerUseHosts.id,
      path: chatThreads.workspacePath,
    })
    .from(chatThreads)
    .innerJoin(
      computerUseHosts,
      and(
        eq(computerUseHosts.id, chatThreads.workspaceConnectionId),
        eq(computerUseHosts.orgId, chatThreads.orgId),
        eq(computerUseHosts.userId, chatThreads.userId),
        isNull(computerUseHosts.revokedAt),
      ),
    )
    .where(
      and(
        eq(chatThreads.userId, auth.userId),
        chatThreadOrganizationPredicate(auth.orgId),
        isNotNull(chatThreads.workspaceConnectionId),
        isNotNull(chatThreads.workspacePath),
      ),
    )
    .orderBy(desc(chatThreads.updatedAt), desc(chatThreads.id))
    .limit(RECENT_WORKSPACES_SCAN_LIMIT);

  const seen = new Set<string>();
  const workspaces: ChatThreadWorkspace[] = [];
  for (const row of rows) {
    if (row.path === null) {
      continue;
    }
    const key = `${row.connectionId}\0${row.path}`;
    if (seen.has(key)) {
      continue;
    }
    seen.add(key);
    workspaces.push({
      connectionId: row.connectionId,
      path: row.path,
    });
    if (workspaces.length >= RECENT_WORKSPACES_LIMIT) {
      break;
    }
  }

  return {
    status: 200 as const,
    body: { workspaces },
  };
});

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
