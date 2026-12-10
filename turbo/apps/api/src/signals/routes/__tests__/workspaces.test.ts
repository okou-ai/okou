import { randomUUID } from "node:crypto";
import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { replayProjectEvents } from "@okouai/core/project-event-replay";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { computerUseSessionHostRoutes } from "../computer-use-session-hosts";
import { projectRoutes } from "../projects";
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
  routes: [...projectRoutes, ...computerUseSessionHostRoutes],
});
const projectsApi = app(projectsContract);
const hostApi = app(computerUseSessionHostsContract);

describe("local-folder projects, skills sync, and local connections", () => {
  it("creates local-folder projects with uniqueness, syncs personal and project skills, preserves immutable bindings through replay, and exposes loopback info only while online", async () => {
    const owner = member();
    signIn(owner);

    const registered = await accept(
      hostApi.register({
        headers,
        body: {
          installationId: randomUUID(),
          hostName: "Ethan's MacBook Pro",
          appVersion: "0.99.0",
          osVersion: "macOS 15.0",
          supportedCapabilities: ["directories.list"],
          permissions: { accessibility: false, screenRecording: false },
          localPort: 43_127,
          localToken: "secret-loopback-token-1",
        },
      }),
      [200],
    );

    const localBeforeStop = await accept(
      projectsApi.localConnections({ headers }),
      [200],
    );
    expect(localBeforeStop.body.connections).toStrictEqual([
      {
        hostId: registered.body.hostId,
        localPort: 43_127,
        localToken: "secret-loopback-token-1",
      },
    ]);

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

    // Creating a second project for the same (connectionId, path) returns 409.
    const duplicateId = operationId();
    const duplicate = await accept(
      projectsApi.create({
        headers,
        body: {
          id: duplicateId,
          eventId: duplicateId,
          name: "duplicate-epoch-lab",
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/epoch-lab",
        },
      }),
      [409],
    );
    expect(duplicate.body.error.code).toBe("PROJECT_FOLDER_ALREADY_EXISTS");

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
    expect(replayed).toHaveLength(1);
    expect(replayed[0]?.name).toBe("Epoch Lab Renamed");
    expect(replayed[0]?.connectionId).toBe(registered.body.hostId);
    expect(replayed[0]?.path).toBe("/Users/ethan/dev/epoch-lab");

    await accept(
      hostApi.stop({
        headers,
        params: { hostId: registered.body.hostId },
        body: { connectionGeneration: registered.body.connectionGeneration },
      }),
      [200],
    );

    const localAfterStop = await accept(
      projectsApi.localConnections({ headers }),
      [200],
    );
    expect(localAfterStop.body.connections).toStrictEqual([]);
  });

  it("hides archived local-folder projects from Desktop host sync targets", async () => {
    const owner = member();
    signIn(owner);

    const registered = await accept(
      hostApi.register({
        headers,
        body: {
          installationId: randomUUID(),
          hostName: "Ethan's MacBook Pro",
          appVersion: "0.99.0",
          osVersion: "macOS 15.0",
          supportedCapabilities: ["directories.list"],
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
