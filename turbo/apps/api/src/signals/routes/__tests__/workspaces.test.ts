import { randomUUID } from "node:crypto";
import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { workspacesContract } from "@okouai/api-contracts/contracts/workspaces";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { computerUseSessionHostRoutes } from "../computer-use-session-hosts";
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

const app = setupApp({
  context,
  routes: [...workspacesRoutes, ...computerUseSessionHostRoutes],
});
const workspacesApi = app(workspacesContract);
const hostApi = app(computerUseSessionHostsContract);

describe("workspaces, skills sync, and local connections", () => {
  it("upserts workspaces, syncs personal and workspace skills with precedence, and exposes local loopback info only while online", async () => {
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
      workspacesApi.localConnections({ headers }),
      [200],
    );
    expect(localBeforeStop.body.connections).toStrictEqual([
      {
        hostId: registered.body.hostId,
        localPort: 43_127,
        localToken: "secret-loopback-token-1",
      },
    ]);

    const upserted = await accept(
      workspacesApi.upsert({
        headers,
        body: {
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/epoch-lab",
        },
      }),
      [200],
    );
    expect(upserted.body.workspace.name).toBe("epoch-lab");

    const hostTargets = await accept(
      hostApi.workspaces({
        headers,
        params: { hostId: registered.body.hostId },
      }),
      [200],
    );
    expect(hostTargets.body.workspaces).toStrictEqual([
      {
        id: upserted.body.workspace.id,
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

    const workspaceSync = await accept(
      hostApi.syncWorkspaceSkills({
        headers,
        params: {
          hostId: registered.body.hostId,
          workspaceId: upserted.body.workspace.id,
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
    expect(workspaceSync.body).toStrictEqual({ changed: true, revision: 1 });

    const mergedSkills = await accept(
      workspacesApi.skills({
        headers,
        params: { id: upserted.body.workspace.id },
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

    await accept(
      hostApi.stop({
        headers,
        params: { hostId: registered.body.hostId },
        body: { connectionGeneration: registered.body.connectionGeneration },
      }),
      [200],
    );

    const localAfterStop = await accept(
      workspacesApi.localConnections({ headers }),
      [200],
    );
    expect(localAfterStop.body.connections).toStrictEqual([]);
  });

  it("renames and archives workspaces while hiding archived entries from active lists", async () => {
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

    const created = await accept(
      workspacesApi.upsert({
        headers,
        body: {
          connectionId: registered.body.hostId,
          path: "/Users/ethan/dev/okou",
        },
      }),
      [200],
    );

    const renamed = await accept(
      workspacesApi.update({
        headers,
        params: { id: created.body.workspace.id },
        body: { name: "Okou Monorepo" },
      }),
      [200],
    );
    expect(renamed.body.workspace.name).toBe("Okou Monorepo");

    await accept(
      workspacesApi.update({
        headers,
        params: { id: created.body.workspace.id },
        body: { archived: true },
      }),
      [200],
    );

    const active = await accept(workspacesApi.list({ headers }), [200]);
    expect(active.body.workspaces).toStrictEqual([]);
  });
});
