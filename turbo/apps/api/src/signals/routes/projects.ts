import { command, computed } from "ccstate";
import { and, asc, eq, gt } from "drizzle-orm";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { chatThreadSnapshotProjectionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import { publishThreadListChanged } from "../external/realtime";
import {
  projectList,
  projectById,
  projectEventsAfter,
  mutateProject$,
  setProjectMembership$,
} from "../services/project.service";
import {
  publishProjectSnapshot$,
  projectCursorExpired,
} from "../services/project-snapshot.service";
import {
  getProjectSkills$,
  listLocalHostConnections$,
  notifyComputerUseHostWorkspacesChanged$,
} from "../services/workspace.service";
import { chatThreadOrganizationPredicate } from "../services/chat-thread-organization.service";
import { canAccessPersonalProjects } from "../services/project-reference.service";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

export const personalProjectAccess$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return canAccessPersonalProjects(auth);
});
const unavailable = notFound("Project not found");
const conflict = Object.freeze({
  status: 409 as const,
  body: {
    error: {
      code: "CONFLICT",
      message:
        "Project state changed or the operation identity is expired or already used",
    },
  },
});
const duplicateFolderConflict = Object.freeze({
  status: 409 as const,
  body: {
    error: {
      code: "PROJECT_FOLDER_ALREADY_EXISTS",
      message: "A project for this folder already exists",
    },
  },
});
const list$ = computed(async (get) => {
  return {
    status: 200 as const,
    body: { projects: await get(projectList(get(organizationAuthContext$))) },
  };
});
const read$ = computed(async (get) => {
  const project = await get(
    projectById(
      get(organizationAuthContext$),
      get(pathParamsOf(projectsContract.get)).id,
    ),
  );
  return project ? { status: 200 as const, body: project } : unavailable;
});
const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(projectsContract.create));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const result = await set(
    mutateProject$,
    owner,
    { kind: "created", ...body.data },
    signal,
  );
  if (result !== "written") {
    if (result === "duplicate_folder") {
      return duplicateFolderConflict;
    }
    return result === "conflict" ? conflict : unavailable;
  }
  const project = await get(projectById(owner, body.data.id));
  signal.throwIfAborted();
  if (!project) {
    return unavailable;
  }
  if (project.connectionId) {
    await set(
      notifyComputerUseHostWorkspacesChanged$,
      {
        orgId: owner.orgId,
        userId: owner.userId,
        connectionId: project.connectionId,
      },
      signal,
    );
    signal.throwIfAborted();
  }
  await publishThreadListChanged(owner);
  signal.throwIfAborted();
  return { status: 201 as const, body: project };
});
const update$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(projectsContract.update));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const id = get(pathParamsOf(projectsContract.update)).id;
  // The existing metadata event keeps Project replay compatible with installed clients.
  const result = await set(
    mutateProject$,
    owner,
    { kind: "renamed", id, ...body.data },
    signal,
  );
  if (result !== "written") {
    return result === "conflict" ? conflict : unavailable;
  }
  const project = await get(projectById(owner, id));
  signal.throwIfAborted();
  if (!project) {
    return unavailable;
  }
  if (body.data.archived !== undefined && project.connectionId) {
    await set(
      notifyComputerUseHostWorkspacesChanged$,
      {
        orgId: owner.orgId,
        userId: owner.userId,
        connectionId: project.connectionId,
      },
      signal,
    );
    signal.throwIfAborted();
  }
  await publishThreadListChanged(owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: project };
});
const reorder$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(projectsContract.reorder));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const id = get(pathParamsOf(projectsContract.reorder)).id;
  const result = await set(
    mutateProject$,
    owner,
    { kind: "sort_updated", id, ...body.data },
    signal,
  );
  if (result !== "written") {
    return result === "conflict" ? conflict : unavailable;
  }
  await publishThreadListChanged(owner);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});
const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(projectsContract.delete));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const id = get(pathParamsOf(projectsContract.delete)).id;
  const existing = await get(projectById(owner, id));
  signal.throwIfAborted();
  const result = await set(
    mutateProject$,
    owner,
    {
      kind: "deleted",
      id,
      eventId: body.data.eventId,
    },
    signal,
  );
  if (result !== "written") {
    return result === "conflict" ? conflict : unavailable;
  }
  if (existing?.connectionId) {
    await set(
      notifyComputerUseHostWorkspacesChanged$,
      {
        orgId: owner.orgId,
        userId: owner.userId,
        connectionId: existing.connectionId,
      },
      signal,
    );
    signal.throwIfAborted();
  }
  await publishThreadListChanged(owner);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});
const skills$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const params = get(pathParamsOf(projectsContract.skills));
  const result = await set(
    getProjectSkills$,
    {
      orgId: owner.orgId,
      userId: owner.userId,
      projectId: params.id,
    },
    signal,
  );
  signal.throwIfAborted();
  if (result.status === "not_found") {
    return unavailable;
  }
  return {
    status: 200 as const,
    body: {
      projectId: result.projectId,
      revision: result.revision,
      skills: [...result.skills],
    },
  };
});
const localConnections$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  set(setResHeader$, "Cache-Control", "no-store");
  const connections = await set(
    listLocalHostConnections$,
    { orgId: owner.orgId, userId: owner.userId },
    signal,
  );
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { connections: [...connections] },
  };
});
const membership$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(projectsContract.membership));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const threadId = get(pathParamsOf(projectsContract.membership)).id;
  const result = await set(
    setProjectMembership$,
    owner,
    { threadId, ...body.data },
    signal,
  );
  if (result !== "written") {
    return result === "conflict" ? conflict : unavailable;
  }
  await publishThreadListChanged(owner);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { threadId, projectId: body.data.projectId },
  };
});
const threads$ = computed(async (get) => {
  const owner = get(organizationAuthContext$);
  const id = get(pathParamsOf(projectsContract.threads)).id;
  if (!(await get(projectById(owner, id)))) {
    return unavailable;
  }
  const q = get(queryOf(projectsContract.threads));
  const rows = await get(db$)
    .select()
    .from(chatThreads)
    .where(
      and(
        eq(chatThreads.userId, owner.userId),
        eq(chatThreads.projectId, id),
        eq(chatThreads.hidden, false),
        chatThreadOrganizationPredicate(owner.orgId),
        q.after ? gt(chatThreads.id, q.after) : undefined,
        q.archived === "all"
          ? undefined
          : eq(chatThreads.archived, q.archived === "true"),
      ),
    )
    .orderBy(asc(chatThreads.id))
    .limit(q.limit + 1);
  const threads = rows.slice(0, q.limit).map((t) => {
    return chatThreadSnapshotProjectionSchema.parse({
      ...t,
      sortAt: t.lastMessageAt.toISOString(),
      createdAt: t.createdAt.toISOString(),
      updatedAt: t.updatedAt.toISOString(),
      pinnedAt: t.pinnedAt?.toISOString() ?? null,
      renamedAt: t.renamedAt?.toISOString() ?? null,
      serviceTier:
        t.codexServiceTier === "fast" ? "priority" : t.codexServiceTier,
      computerUseHostId: null,
      cloudBrowserEnabled: true,
    });
  });
  return {
    status: 200 as const,
    body: {
      threads,
      nextAfter: rows.length > q.limit ? threads.at(-1)!.id : null,
    },
  };
});
const snapshot$ = command(async ({ get, set }, signal: AbortSignal) => {
  return {
    status: 200 as const,
    body: await set(
      publishProjectSnapshot$,
      get(organizationAuthContext$),
      signal,
    ),
  };
});
const events$ = computed(async (get) => {
  const owner = get(organizationAuthContext$);
  const q = get(queryOf(projectsContract.events));
  if (await get(projectCursorExpired(owner, q.sinceSeqId))) {
    return {
      status: 410 as const,
      body: {
        error: {
          code: "PROJECT_EVENTS_EXPIRED",
          message: "Refresh the Project snapshot",
        },
      },
    };
  }
  return {
    status: 200 as const,
    body: await get(projectEventsAfter(owner, q.sinceSeqId)),
  };
});
export const projectRoutes: readonly RouteEntry[] = [
  {
    route: projectsContract.snapshot,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      snapshot$,
    ),
  },
  {
    route: projectsContract.events,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      events$,
    ),
  },
  {
    route: projectsContract.localConnections,
    handler: authRoute(
      {
        requireOrganization: true,
        accept: ["session"],
      },
      localConnections$,
    ),
  },
  {
    route: projectsContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      list$,
    ),
  },
  {
    route: projectsContract.skills,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      skills$,
    ),
  },
  {
    route: projectsContract.threads,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      threads$,
    ),
  },
  {
    route: projectsContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "project:read",
        oauthScope: "okou:project:read",
      },
      read$,
    ),
  },
  {
    route: projectsContract.create,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "project:write" },
      create$,
    ),
  },
  {
    route: projectsContract.update,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "project:write" },
      update$,
    ),
  },
  {
    route: projectsContract.reorder,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "project:write" },
      reorder$,
    ),
  },
  {
    route: projectsContract.delete,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "project:write" },
      remove$,
    ),
  },
  {
    route: projectsContract.membership,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "project:write" },
      membership$,
    ),
  },
];
