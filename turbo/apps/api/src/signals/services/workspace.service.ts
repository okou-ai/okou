import { command } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  exists,
  isNotNull,
  isNull,
  ne,
  sql,
} from "drizzle-orm";
import type {
  HostWorkspaceTarget,
  WorkspaceSkill,
  WorkspaceSummary,
} from "@okouai/api-contracts/contracts/workspaces";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { projects } from "@okouai/db/schema/project";
import { workspaces } from "@okouai/db/schema/workspace";
import {
  computerUseHostAuthorityCondition,
  registeredEndpointSql,
  type ComputerUseHostAuthority,
} from "./computer-use-host-auth.service";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { workspaceSkillsChangedEvent } from "@okouai/api-contracts/contracts/realtime";
import {
  publishChatDatabaseSignal$,
  publishComputerUseWorkspacesChangedSafely$,
  publishWorkspacesChangedSafely$,
} from "../external/realtime";

export function defaultWorkspaceName(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  if (trimmed.length === 0) {
    return "/";
  }
  const parts = trimmed.split("/").filter(Boolean);
  const basename = parts[parts.length - 1] ?? trimmed;
  return basename.slice(0, 200);
}

export function toWorkspaceSummary(
  row: typeof workspaces.$inferSelect,
): WorkspaceSummary {
  return {
    id: row.id,
    connectionId: row.connectionId,
    path: row.path,
    name: row.name,
    skillsRevision: row.skillsRevision,
    skillsCount: row.skills.length,
    lastUsedAt: row.lastUsedAt.toISOString(),
    archivedAt: row.archivedAt?.toISOString() ?? null,
  };
}

/**
 * Merge workspace-scoped and host-level personal skills.
 * Workspace skills override personal skills with the same lowercased name.
 */
export function mergeWorkspaceSkills(
  workspaceSkills: readonly WorkspaceSkill[],
  personalSkills: readonly WorkspaceSkill[],
): WorkspaceSkill[] {
  const merged = new Map<string, WorkspaceSkill>();
  for (const skill of personalSkills) {
    const key = skill.name.toLowerCase();
    if (!merged.has(key)) {
      merged.set(key, { ...skill, scope: "personal" });
    }
  }
  for (const skill of workspaceSkills) {
    const key = skill.name.toLowerCase();
    merged.set(key, { ...skill, scope: "workspace" });
  }
  return [...merged.values()].sort((left, right) => {
    return (
      left.name.localeCompare(right.name, "en") ||
      left.path.localeCompare(right.path, "en")
    );
  });
}

function activeOwnedHostWhere(params: {
  readonly connectionId: string;
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(computerUseHosts.id, params.connectionId),
    eq(computerUseHosts.orgId, params.orgId),
    eq(computerUseHosts.userId, params.userId),
    isNull(computerUseHosts.revokedAt),
    ne(computerUseHosts.hostKind, "android"),
  );
}

const publishHostWorkspacesChangedIfConnected$ = command(
  (
    { set },
    params: { readonly orgId: string; readonly userId: string },
    host:
      | {
          readonly id: string;
          readonly connectionGeneration: number;
          readonly endpointId: string | null;
          readonly hostKind: typeof computerUseHosts.$inferSelect.hostKind;
        }
      | undefined,
  ): void => {
    if (host?.hostKind === "desktop" && host.connectionGeneration > 0) {
      set(publishComputerUseWorkspacesChangedSafely$, {
        userId: params.userId,
        orgId: params.orgId,
        connectionId: host.id,
        hostKind: host.hostKind,
        endpointId: host.endpointId,
        connectionGeneration: host.connectionGeneration,
      });
    }
  },
);

export const upsertWorkspace$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectionId: string;
      readonly path: string;
      readonly name?: string;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly status: "ok"; readonly workspace: WorkspaceSummary }
    | { readonly status: "connection_not_found" }
  > => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({
        id: computerUseHosts.id,
        hostKind: computerUseHosts.hostKind,
        endpointId: registeredEndpointSql,
        connectionGeneration: computerUseHosts.connectionGeneration,
        status: computerUseHosts.status,
      })
      .from(computerUseHosts)
      .where(activeOwnedHostWhere(params))
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return { status: "connection_not_found" };
    }

    const now = nowDate();
    const resolvedName = params.name ?? defaultWorkspaceName(params.path);
    const db = set(writeDb$);

    const [existing] = await db
      .select({
        archivedAt: workspaces.archivedAt,
      })
      .from(workspaces)
      .where(
        and(
          eq(workspaces.orgId, params.orgId),
          eq(workspaces.userId, params.userId),
          eq(workspaces.connectionId, params.connectionId),
          eq(workspaces.path, params.path),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    const [row] = await db
      .insert(workspaces)
      .values({
        orgId: params.orgId,
        userId: params.userId,
        connectionId: params.connectionId,
        path: params.path,
        name: resolvedName,
        lastUsedAt: now,
        archivedAt: null,
        createdAt: now,
        updatedAt: now,
      })
      .onConflictDoUpdate({
        target: [
          workspaces.orgId,
          workspaces.userId,
          workspaces.connectionId,
          workspaces.path,
        ],
        set: {
          ...(params.name !== undefined ? { name: params.name } : {}),
          lastUsedAt: now,
          archivedAt: null,
          updatedAt: now,
        },
      })
      .returning();
    signal.throwIfAborted();

    if (!row) {
      throw new Error("Failed to upsert workspace");
    }

    const activated = existing === undefined || existing.archivedAt !== null;
    if (activated) {
      set(publishHostWorkspacesChangedIfConnected$, params, host);
    }
    await set(publishWorkspacesChangedSafely$, {
      userId: params.userId,
      orgId: params.orgId,
    });
    signal.throwIfAborted();

    return {
      status: "ok",
      workspace: toWorkspaceSummary(row),
    };
  },
);

export const listActiveWorkspaces$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly WorkspaceSummary[]> => {
    signal.throwIfAborted();
    const rows = await get(db$)
      .select({ workspace: workspaces })
      .from(workspaces)
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, workspaces.connectionId),
          eq(computerUseHosts.orgId, workspaces.orgId),
          eq(computerUseHosts.userId, workspaces.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .where(
        and(
          eq(workspaces.orgId, params.orgId),
          eq(workspaces.userId, params.userId),
          isNull(workspaces.archivedAt),
        ),
      )
      .orderBy(desc(workspaces.lastUsedAt), desc(workspaces.id))
      .limit(100);
    signal.throwIfAborted();
    return rows.map((row) => {
      return toWorkspaceSummary(row.workspace);
    });
  },
);

export const updateWorkspace$ = command(
  async (
    { set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly workspaceId: string;
      readonly name?: string;
      readonly archived?: boolean;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly status: "ok"; readonly workspace: WorkspaceSummary }
    | { readonly status: "not_found" }
  > => {
    signal.throwIfAborted();
    const now = nowDate();
    const db = set(writeDb$);
    const [updated] = await db
      .update(workspaces)
      .set({
        ...(params.name !== undefined ? { name: params.name } : {}),
        ...(params.archived !== undefined
          ? { archivedAt: params.archived ? now : null }
          : {}),
        updatedAt: now,
      })
      .where(
        and(
          eq(workspaces.id, params.workspaceId),
          eq(workspaces.orgId, params.orgId),
          eq(workspaces.userId, params.userId),
        ),
      )
      .returning();
    signal.throwIfAborted();

    if (!updated) {
      return { status: "not_found" };
    }

    if (params.archived !== undefined) {
      const [host] = await db
        .select({
          id: computerUseHosts.id,
          hostKind: computerUseHosts.hostKind,
          endpointId: registeredEndpointSql,
          connectionGeneration: computerUseHosts.connectionGeneration,
        })
        .from(computerUseHosts)
        .where(
          and(
            eq(computerUseHosts.id, updated.connectionId),
            isNull(computerUseHosts.revokedAt),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      set(publishHostWorkspacesChangedIfConnected$, params, host);
    }

    await set(publishWorkspacesChangedSafely$, {
      userId: params.userId,
      orgId: params.orgId,
    });
    signal.throwIfAborted();

    return { status: "ok", workspace: toWorkspaceSummary(updated) };
  },
);

export const notifyComputerUseHostWorkspacesChanged$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({
        id: computerUseHosts.id,
        hostKind: computerUseHosts.hostKind,
        endpointId: registeredEndpointSql,
        connectionGeneration: computerUseHosts.connectionGeneration,
      })
      .from(computerUseHosts)
      .where(activeOwnedHostWhere(params))
      .limit(1);
    signal.throwIfAborted();
    set(publishHostWorkspacesChangedIfConnected$, params, host);
  },
);

export const getProjectSkills$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly projectId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "ok";
        readonly projectId: string;
        readonly revision: string;
        readonly skills: readonly WorkspaceSkill[];
      }
    | { readonly status: "not_found" }
  > => {
    signal.throwIfAborted();
    const [row] = await get(db$)
      .select({
        projectId: projects.id,
        workspaceSkills: projects.skills,
        workspaceRevision: projects.skillsRevision,
        personalSkills: computerUseHosts.personalSkills,
        personalRevision: computerUseHosts.personalSkillsRevision,
      })
      .from(projects)
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, projects.connectionId),
          eq(computerUseHosts.orgId, projects.orgId),
          eq(computerUseHosts.userId, projects.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .where(
        and(
          eq(projects.id, params.projectId),
          eq(projects.orgId, params.orgId),
          eq(projects.userId, params.userId),
          isNotNull(projects.connectionId),
          isNotNull(projects.path),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!row) {
      return { status: "not_found" };
    }

    return {
      status: "ok",
      projectId: row.projectId,
      revision: `${row.workspaceRevision}:${row.personalRevision}`,
      skills: mergeWorkspaceSkills(row.workspaceSkills, row.personalSkills),
    };
  },
);

export const getWorkspaceSkills$ = command(
  async (
    { set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly workspaceId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "ok";
        readonly workspaceId: string;
        readonly revision: string;
        readonly skills: readonly WorkspaceSkill[];
      }
    | { readonly status: "not_found" }
  > => {
    const result = await set(
      getProjectSkills$,
      {
        orgId: params.orgId,
        userId: params.userId,
        projectId: params.workspaceId,
      },
      signal,
    );
    if (result.status !== "ok") {
      return result;
    }
    return {
      status: "ok",
      workspaceId: result.projectId,
      revision: result.revision,
      skills: result.skills,
    };
  },
);

export const listHostWorkspaceTargets$ = command(
  async (
    { get },
    params: {
      readonly connectionId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "ok";
        readonly personalSkillsHash: string | null;
        readonly workspaces: readonly HostWorkspaceTarget[];
      }
    | { readonly status: "not_found" }
  > => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({
        personalSkillsHash: computerUseHosts.personalSkillsHash,
      })
      .from(computerUseHosts)
      .where(activeOwnedHostWhere(params))
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return { status: "not_found" };
    }

    const rows = await get(db$)
      .select({
        id: projects.id,
        path: projects.path,
        skillsHash: projects.skillsHash,
      })
      .from(projects)
      .where(
        and(
          eq(projects.connectionId, params.connectionId),
          eq(projects.orgId, params.orgId),
          eq(projects.userId, params.userId),
          eq(projects.archived, false),
          isNotNull(projects.path),
        ),
      )
      .orderBy(asc(projects.createdAt), asc(projects.id))
      .limit(100);
    signal.throwIfAborted();

    return {
      status: "ok",
      personalSkillsHash: host.personalSkillsHash,
      workspaces: rows.flatMap((row) => {
        if (row.path === null) {
          return [];
        }
        return [
          {
            id: row.id,
            path: row.path,
            skillsHash: row.skillsHash,
          },
        ];
      }),
    };
  },
);

type SyncSkillsResult =
  | {
      readonly status: "ok";
      readonly changed: boolean;
      readonly revision: number;
    }
  | { readonly status: "not_found" }
  | { readonly status: "invalid_connection" };

export const syncOwnedSkills$ = command(
  async (
    { set },
    args: ComputerUseHostAuthority & {
      readonly workspaceId?: string;
      readonly skillsHash: string;
      readonly skills: readonly WorkspaceSkill[];
    },
    signal: AbortSignal,
  ): Promise<SyncSkillsResult> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const project =
      args.workspaceId !== undefined
        ? and(
            eq(projects.id, args.workspaceId),
            eq(projects.connectionId, args.connectionId),
            eq(projects.orgId, args.orgId),
            eq(projects.userId, args.userId),
          )
        : undefined;
    const [existing] = project
      ? await db
          .select({
            id: projects.id,
            hash: projects.skillsHash,
            revision: projects.skillsRevision,
          })
          .from(projects)
          .where(project)
          .limit(1)
      : await db
          .select({
            id: computerUseHosts.id,
            hash: computerUseHosts.personalSkillsHash,
            revision: computerUseHosts.personalSkillsRevision,
          })
          .from(computerUseHosts)
          .where(activeOwnedHostWhere(args))
          .limit(1);
    signal.throwIfAborted();
    if (!existing) {
      return { status: "not_found" };
    }
    if (existing.hash === args.skillsHash) {
      return { status: "ok", changed: false, revision: existing.revision };
    }
    const scope = project ? "workspace" : "personal";
    const normalizedSkills: WorkspaceSkill[] = args.skills.map((skill) => {
      return { ...skill, scope };
    });
    const now = nowDate();
    // A replacement can register between the route's session check and this write.
    const currentHost = computerUseHostAuthorityCondition(args);
    const [updated] = project
      ? await db
          .update(projects)
          .set({
            skills: normalizedSkills,
            skillsHash: args.skillsHash,
            skillsRevision: sql`${projects.skillsRevision} + 1`,
            skillsSyncedAt: now,
            updatedAt: now,
          })
          .where(
            and(
              project,
              exists(
                db
                  .select({ id: computerUseHosts.id })
                  .from(computerUseHosts)
                  .where(currentHost),
              ),
            ),
          )
          .returning({ revision: projects.skillsRevision })
      : await db
          .update(computerUseHosts)
          .set({
            personalSkills: normalizedSkills,
            personalSkillsHash: args.skillsHash,
            personalSkillsRevision: sql`${computerUseHosts.personalSkillsRevision} + 1`,
            personalSkillsSyncedAt: now,
            updatedAt: now,
          })
          .where(currentHost)
          .returning({ revision: computerUseHosts.personalSkillsRevision });
    signal.throwIfAborted();
    if (!updated) {
      return { status: "invalid_connection" };
    }
    await set(
      publishChatDatabaseSignal$,
      { userId: args.userId, orgId: args.orgId },
      workspaceSkillsChangedEvent,
      project ? { workspaceId: existing.id } : null,
    );
    signal.throwIfAborted();
    return {
      status: "ok",
      changed: true,
      revision: updated.revision,
    };
  },
);
