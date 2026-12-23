import { randomUUID } from "node:crypto";
import { nodeTunnelRoutes } from "../node-tunnel";
import {
  deviceNodeContract,
  computerUseSessionHostsContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { workspacesContract } from "@okouai/api-contracts/contracts/workspaces";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { replayProjectEvents } from "@okouai/core/project-event-replay";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { computerUseSessionHostRoutes } from "../computer-use-session-hosts";
import { projectRoutes } from "../projects";
import { workspacesRoutes } from "../workspaces";
import type { ApiTestUser } from "./helpers/api-bdd";

const context = testContext();
const headers = Object.freeze({
  authorization: "Bearer clerk-session",
  "x-client-type": "Desktop",
  "x-client-version": "0.99.0",
});

function member(
  orgId = `org_${randomUUID()}`,
  userId = `user_${randomUUID()}`,
): ApiTestUser & { readonly orgId: string } {
  return {
    userId,
    orgId,
    orgRole: "org:admin",
    email: `${userId}@example.test`,
  };
}

function signIn(actor: ApiTestUser, sessionId = `sess_${actor.userId}`) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { ...actor, sessionId };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId: actor.userId,
    status: "active",
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [
        {
          organization: { id: actor.orgId ?? "" },
          publicUserData: { userId: actor.userId },
          role: actor.orgRole ?? "org:admin",
        },
      ],
      totalCount: 1,
    },
  );
}

function operationId() {
  return createProjectOperationId(now(), randomUUID());
}

const app = setupApp({
  context,
  routes: [
    ...projectRoutes,
    ...workspacesRoutes,
    ...computerUseSessionHostRoutes,
    ...nodeTunnelRoutes,
  ],
});
const projectsApi = app(projectsContract);
const workspacesApi = app(workspacesContract);
const deviceApi = app(deviceNodeContract);
const hostApi = app(computerUseSessionHostsContract);

describe("local-folder projects, skills sync, and local connections", () => {
  it("keeps projects sharing a folder independent through Desktop skills sync and event replay", async () => {
    const owner = member();
    signIn(owner);

    const registered = await accept(
      deviceApi.register({
        headers,
        body: {
          installationId: randomUUID(),
          hostName: "Ethan's MacBook Pro",
          appVersion: "1.9.1",
          osVersion: "macOS 15.0",
          supportedCapabilities: [
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.service.v1",
          ],
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );

    const projectId = operationId();
    const created = await accept(
      projectsApi.create({
        headers,
        body: {
          id: projectId,
          eventId: projectId,
          name: "epoch-lab",
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/epoch-lab",
        },
      }),
      [201],
    );
    expect(created.body.name).toBe("epoch-lab");
    expect(created.body.connectionId).toBe(registered.body.hostId);
    expect(created.body.path).toBe("/Users/ethan/dev/epoch-lab");

    const secondId = operationId();
    const second = await accept(
      projectsApi.create({
        headers,
        body: {
          id: secondId,
          eventId: secondId,
          name: "Epoch Lab Release",
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/epoch-lab",
        },
      }),
      [201],
    );
    expect(second.body.id).toBe(secondId);

    const hostTargets = await accept(
      hostApi.workspaces({
        headers,
        params: { hostId: registered.body.hostId },
      }),
      [200],
    );
    expect(hostTargets.body.workspaces).toStrictEqual([
      {
        id: created.body.id,
        path: "/Users/ethan/dev/epoch-lab",
        skillsHash: null,
      },
      {
        id: secondId,
        path: "/Users/ethan/dev/epoch-lab",
        skillsHash: null,
      },
    ]);

    const personalSync = await accept(
      hostApi.syncPersonalSkills({
        headers,
        params: { hostId: registered.body.hostId },
        body: {
          connectionGeneration: registered.body.connectionGeneration,
          skillsHash: "personal-hash-1",
          skills: [
            {
              name: "deploy",
              description: "Personal deploy",
              argumentHint: null,
              path: "~/.claude/skills/deploy/SKILL.md",
              scope: "personal",
            },
            {
              name: "global-only",
              description: "Personal helper",
              argumentHint: null,
              path: "~/.agents/skills/global-only/SKILL.md",
              scope: "personal",
            },
          ],
        },
      }),
      [200],
    );
    expect(personalSync.body).toStrictEqual({ changed: true, revision: 1 });

    // Re-syncing the same hash is a no-op.
    const personalNoop = await accept(
      hostApi.syncPersonalSkills({
        headers,
        params: { hostId: registered.body.hostId },
        body: {
          connectionGeneration: registered.body.connectionGeneration,
          skillsHash: "personal-hash-1",
          skills: [],
        },
      }),
      [200],
    );
    expect(personalNoop.body).toStrictEqual({ changed: false, revision: 1 });

    const projectSync = await accept(
      hostApi.syncWorkspaceSkills({
        headers,
        params: {
          hostId: registered.body.hostId,
          workspaceId: created.body.id,
        },
        body: {
          connectionGeneration: registered.body.connectionGeneration,
          skillsHash: "ws-hash-1",
          skills: [
            {
              name: "deploy",
              description: "Project deploy overrides personal",
              argumentHint: "[env]",
              path: ".claude/skills/deploy/SKILL.md",
              scope: "workspace",
            },
            {
              name: "add-card-type",
              description: "Add card type from PRD",
              argumentHint: "[Feishu PRD URL]",
              path: ".claude/skills/add-card-type/SKILL.md",
              scope: "workspace",
            },
          ],
        },
      }),
      [200],
    );
    expect(projectSync.body).toStrictEqual({ changed: true, revision: 1 });

    const secondSkills = await accept(
      projectsApi.skills({ headers, params: { id: secondId } }),
      [200],
    );
    expect(secondSkills.body.revision).toBe("0:1");

    const mergedSkills = await accept(
      projectsApi.skills({
        headers,
        params: { id: created.body.id },
      }),
      [200],
    );
    expect(mergedSkills.body.revision).toBe("1:1");
    expect(mergedSkills.body.skills).toStrictEqual([
      {
        name: "add-card-type",
        description: "Add card type from PRD",
        argumentHint: "[Feishu PRD URL]",
        path: ".claude/skills/add-card-type/SKILL.md",
        scope: "workspace",
      },
      {
        name: "deploy",
        description: "Project deploy overrides personal",
        argumentHint: "[env]",
        path: ".claude/skills/deploy/SKILL.md",
        scope: "workspace",
      },
      {
        name: "global-only",
        description: "Personal helper",
        argumentHint: null,
        path: "~/.agents/skills/global-only/SKILL.md",
        scope: "personal",
      },
    ]);

    const workspace = await accept(
      workspacesApi.skills({ headers, params: { id: created.body.id } }),
      [200],
    );
    expect(workspace.body.workspaceId).toBe(created.body.id);
    expect(
      workspace.body.skills.filter((skill) => {
        return skill.name === "deploy";
      }),
    ).toMatchObject([
      { scope: "workspace", path: ".claude/skills/deploy/SKILL.md" },
      { scope: "personal", path: "~/.claude/skills/deploy/SKILL.md" },
    ]);

    // Rename preserves immutable connectionId and path across event replay.
    const renamed = await accept(
      projectsApi.update({
        headers,
        params: { id: created.body.id },
        body: { eventId: operationId(), name: "Epoch Lab Renamed" },
      }),
      [200],
    );
    expect(renamed.body.connectionId).toBe(registered.body.hostId);
    expect(renamed.body.path).toBe("/Users/ethan/dev/epoch-lab");

    const events = await accept(
      projectsApi.events({ headers, query: { sinceSeqId: 0 } }),
      [200],
    );
    const replayed = replayProjectEvents([], events.body.events);
    expect(replayed).toHaveLength(2);
    expect(replayed[1]).toMatchObject({
      id: secondId,
      name: "Epoch Lab Release",
      connectionId: registered.body.hostId,
      path: "/Users/ethan/dev/epoch-lab",
    });
    expect(replayed[0]?.name).toBe("Epoch Lab Renamed");
    expect(replayed[0]?.connectionId).toBe(registered.body.hostId);
    expect(replayed[0]?.path).toBe("/Users/ethan/dev/epoch-lab");

    await accept(
      deviceApi.unregister({
        headers,
        body: {
          hostId: registered.body.hostId,
          connectionGeneration: registered.body.connectionGeneration,
        },
      }),
      [200],
    );
    signIn(member(owner.orgId));
    await accept(
      workspacesApi.skills({ headers, params: { id: created.body.id } }),
      [404],
    );
  });

  it("hides archived local-folder projects from Desktop host sync targets", async () => {
    const owner = member();
    signIn(owner);

    const registered = await accept(
      deviceApi.register({
        headers,
        body: {
          installationId: randomUUID(),
          hostName: "Ethan's MacBook Pro",
          appVersion: "1.9.1",
          osVersion: "macOS 15.0",
          supportedCapabilities: [
            "node.tunnel.v3",
            "node.v3.presence.v1",
            "node.service.v1",
          ],
          permissions: { accessibility: false, screenRecording: false },
        },
      }),
      [200],
    );

    const projectId = operationId();
    const created = await accept(
      projectsApi.create({
        headers,
        body: {
          id: projectId,
          eventId: projectId,
          name: "Okou Monorepo",
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/okou",
        },
      }),
      [201],
    );

    await accept(
      projectsApi.update({
        headers,
        params: { id: created.body.id },
        body: { eventId: operationId(), archived: true },
      }),
      [200],
    );

    const active = await accept(
      hostApi.workspaces({
        headers,
        params: { hostId: registered.body.hostId },
      }),
      [200],
    );
    expect(active.body.workspaces).toStrictEqual([]);
  });
});
