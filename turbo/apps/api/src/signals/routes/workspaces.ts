import { command } from "ccstate";
import { workspacesContract } from "@okouai/api-contracts/contracts/workspaces";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  getWorkspaceSkills$,
  listActiveWorkspaces$,
  listLocalHostConnections$,
  updateWorkspace$,
  upsertWorkspace$,
} from "../services/workspace.service";

const sessionOwnerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const listWorkspaces$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const auth = get(organizationAuthContext$);
  const workspaces = await set(
    listActiveWorkspaces$,
    { orgId: auth.orgId, userId: auth.userId },
    signal,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: { workspaces: [...workspaces] } };
});

const upsertBody$ = bodyResultOf(workspacesContract.upsert);

const upsertWorkspaceRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(upsertBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      upsertWorkspace$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        connectionId: body.data.connectionId,
        path: body.data.path,
        ...(body.data.name !== undefined ? { name: body.data.name } : {}),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "connection_not_found") {
      return notFound("Desktop connection not found");
    }
    return { status: 200 as const, body: { workspace: result.workspace } };
  },
);

const updateParams$ = pathParamsOf(workspacesContract.update);
const updateBody$ = bodyResultOf(workspacesContract.update);

const updateWorkspaceRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(updateParams$);
    const body = await get(updateBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      updateWorkspace$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        workspaceId: params.id,
        ...(body.data.name !== undefined ? { name: body.data.name } : {}),
        ...(body.data.archived !== undefined
          ? { archived: body.data.archived }
          : {}),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Workspace not found");
    }
    return { status: 200 as const, body: { workspace: result.workspace } };
  },
);

const skillsParams$ = pathParamsOf(workspacesContract.skills);

const getWorkspaceSkillsRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const auth = get(organizationAuthContext$);
    const params = get(skillsParams$);
    const result = await set(
      getWorkspaceSkills$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        workspaceId: params.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Workspace not found");
    }
    return {
      status: 200 as const,
      body: {
        workspaceId: result.workspaceId,
        revision: result.revision,
        skills: [...result.skills],
      },
    };
  },
);

const listLocalConnectionsRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const auth = get(organizationAuthContext$);
    const connections = await set(
      listLocalHostConnections$,
      { orgId: auth.orgId, userId: auth.userId },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: { connections: [...connections] } };
  },
);

export const workspacesRoutes: readonly RouteEntry[] = [
  {
    route: workspacesContract.localConnections,
    handler: authRoute(sessionOwnerAuth, listLocalConnectionsRoute$),
  },
  {
    route: workspacesContract.list,
    handler: authRoute(sessionOwnerAuth, listWorkspaces$),
  },
  {
    route: workspacesContract.upsert,
    handler: authRoute(sessionOwnerAuth, upsertWorkspaceRoute$),
  },
  {
    route: workspacesContract.update,
    handler: authRoute(sessionOwnerAuth, updateWorkspaceRoute$),
  },
  {
    route: workspacesContract.skills,
    handler: authRoute(sessionOwnerAuth, getWorkspaceSkillsRoute$),
  },
];
