import { randomUUID } from "node:crypto";
import { beforeEach, describe, expect, it } from "vitest";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import {
  artifactCatalogContract,
  chatArtifactCatalogChangedEvent,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { joinAll } from "../../utils";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactMentionCandidatesRoutes } from "../artifact-mention-candidates";
import { hostRoutes } from "../host";
import { projectRoutes } from "../projects";
import {
  ABLY_TEST_PUBLISH_KEY,
  captureAblyPublications,
} from "./helpers/ably-publications";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import {
  createChatEventsFixture,
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const fixture = createChatEventsFixture(context);
const { bdd, chat, chatCallbacks } = fixture;
const host = createHostBddApi(context);
const routes = Object.freeze([
  ...artifactMentionCandidatesRoutes,
  ...artifactCatalogRoutes,
  ...hostRoutes,
  ...projectRoutes,
]);

function client() {
  return setupApp({ context, routes });
}

function operationId() {
  return createProjectOperationId(now(), randomUUID());
}

async function project(
  actor: ApiTestUser,
  name = "Mention project",
  fromThreadId?: string,
) {
  const id = operationId();
  return (
    await accept(
      client()(projectsContract).create({
        headers: fixture.sessionHeaders(actor),
        body: { id, eventId: id, name, fromThreadId },
      }),
      [201],
    )
  ).body;
}

async function move(
  actor: ApiTestUser,
  threadId: string,
  projectId: string | null,
) {
  await accept(
    client()(projectsContract).membership({
      headers: fixture.sessionHeaders(actor),
      params: { id: threadId },
      body: { projectId, eventId: operationId() },
    }),
    [200],
  );
}

function candidates(
  actor: ApiTestUser | null,
  threadId: string,
  query: { keyword?: string; cursor?: string; limit?: number } = {},
) {
  if (!actor) {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
  }
  return client()(artifactMentionCandidatesContract).list({
    headers: actor ? fixture.sessionHeaders(actor) : {},
    params: { id: threadId },
    query,
  });
}

async function createSourceRuns() {
  // The pilot member can use mentions in both workspaces without a staff org.
  const actor = bdd.user({ userId: "user_3EWY21Oe3f15kfs3yYmbGgDb3NV" });
  const owner = await publicChatActor(context, {
    actor,
    skipPersonalModel: true,
  });
  bdd.acceptStorageWrites();

  function send() {
    return owner.requestSendEvent(
      actor,
      {
        prompt: "Publish a project report",
        model: null,
        clientEventId: randomUUID(),
      },
      [201],
    );
  }
  await joinAll([send(), send()]);

  const runs = createRunsApi(context);
  async function nextSource() {
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the dispatched Run to belong to a chat");
    }
    return { threadId, token: okouTokenFromExecution(execution) };
  }
  const firstRun = await nextSource();
  const secondRun = await nextSource();
  installHostedUploadTransport(
    context,
    chatCallbacks.acceptChatObjectStorage(),
  );
  return { actor, firstRun, secondRun };
}

async function publish(token: string, title: string, site?: string) {
  const html = `<main>${title}</main>`;
  const actor = { bearerToken: token };
  const prepared = await host.prepareHostedSite(actor, {
    site: site ?? `mention-${randomUUID().slice(0, 8)}`,
    title,
    artifactKind: "hosted-site",
    spaFallback: false,
    files: [hostedTextFile("/index.html", html)],
  });
  await uploadHostedTextFiles(prepared, { "/index.html": html });
  await host.completeHostedSite(actor, prepared.deploymentId);
  return prepared;
}

describe("Project artifact mention candidates", () => {
  beforeEach(() => {
    // The Ably client retains the key from its first use across cases.
    mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
  });

  it("defaults on for staff and verifies the Chat owner and workspace", async () => {
    const orgId = createUniqueStaffOrgIdFixture();
    const actor = bdd.user({ orgId });
    const anchor = await chat.createThread(actor, { model: null });
    const empty = await accept(candidates(actor, anchor.id), [200]);
    expect(empty.body).toStrictEqual({
      projectId: null,
      artifacts: [],
      nextCursor: null,
    });
    await accept(candidates(null, anchor.id), [401]);
    await accept(candidates(actor, randomUUID()), [404]);
    await accept(candidates(actor, "not-a-chat-id"), [404]);
    const teammate = bdd.user({ orgId });
    await accept(candidates(teammate, anchor.id), [404]);
    const otherWorkspace = bdd.user({
      orgId: createUniqueStaffOrgIdFixture(),
      userId: actor.userId,
    });
    await accept(candidates(otherWorkspace, anchor.id), [404]);
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId },
      { [FeatureSwitchKey.ProjectArtifactMentions]: false },
    );
    await accept(candidates(actor, anchor.id), [403]);
  });

  it("pages the current Project, binds cursor scope, and follows source moves and deletion", async () => {
    const { actor, firstRun, secondRun } = await createSourceRuns();
    const currentProject = await project(
      actor,
      "Mention project",
      firstRun.threadId,
    );
    const otherProject = await project(
      actor,
      "Other project",
      secondRun.threadId,
    );
    const anchor = await chat.createThread(actor, {
      model: null,
      projectId: currentProject.id,
    });
    await chat.renameThread(actor, firstRun.threadId, "Source chat");
    await joinAll([
      publish(firstRun.token, "Budget%_draft"),
      publish(firstRun.token, "Another report"),
      publish(secondRun.token, "Outside report"),
    ]);
    await chat.requestSetThreadArchived(actor, firstRun.threadId, true, [204]);
    await chat.requestSetThreadMuted(actor, firstRun.threadId, true, [204]);

    const all = await accept(candidates(actor, anchor.id), [200]);
    expect(all.body.projectId).toBe(currentProject.id);
    const agent = await accept(
      client()(artifactMentionCandidatesContract).list({
        headers: { authorization: `Bearer ${firstRun.token}` },
        params: { id: anchor.id },
        query: {},
      }),
      [200],
    );
    expect(agent.body).toStrictEqual(all.body);
    expect(all.body.artifacts).toHaveLength(2);
    expect(all.body.artifacts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ title: "Budget%_draft" }),
        expect.objectContaining({ title: "Another report" }),
      ]),
    );
    for (const candidate of all.body.artifacts) {
      expect(candidate).toStrictEqual({
        id: expect.any(String),
        title: expect.any(String),
        kind: "hosted-site",
        sourceChatThread: { id: firstRun.threadId, title: "Source chat" },
      });
    }
    const search = await accept(
      candidates(actor, anchor.id, { keyword: "%_" }),
      [200],
    );
    expect(
      search.body.artifacts.map(({ title }) => {
        return title;
      }),
    ).toStrictEqual(["Budget%_draft"]);
    const first = await accept(
      candidates(actor, anchor.id, { limit: 1 }),
      [200],
    );
    expect(first.body.nextCursor).toStrictEqual(expect.any(String));
    const cursor = first.body.nextCursor!;
    const second = await accept(
      candidates(actor, anchor.id, { limit: 1, cursor }),
      [200],
    );
    expect(second.body.artifacts).toHaveLength(1);
    expect(second.body.nextCursor).toBeNull();
    expect([
      ...first.body.artifacts.map(({ id }) => {
        return id;
      }),
      ...second.body.artifacts.map(({ id }) => {
        return id;
      }),
    ]).toStrictEqual(
      all.body.artifacts.map(({ id }) => {
        return id;
      }),
    );
    await accept(
      candidates(actor, anchor.id, { cursor, keyword: "Budget" }),
      [400],
    );

    const otherWorkspace = bdd.user({ userId: actor.userId });
    const otherWorkspaceProject = await project(otherWorkspace);
    const otherWorkspaceAnchor = await chat.createThread(otherWorkspace, {
      model: null,
      projectId: otherWorkspaceProject.id,
    });
    await accept(
      candidates(otherWorkspace, otherWorkspaceAnchor.id, { cursor }),
      [400],
    );
    expect(
      (await accept(candidates(otherWorkspace, otherWorkspaceAnchor.id), [200]))
        .body.artifacts,
    ).toStrictEqual([]);

    await move(actor, anchor.id, otherProject.id);
    await accept(candidates(actor, anchor.id, { cursor }), [400]);
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body,
    ).toMatchObject({
      projectId: otherProject.id,
      artifacts: [expect.objectContaining({ title: "Outside report" })],
    });
    await move(actor, anchor.id, currentProject.id);
    await move(actor, firstRun.threadId, otherProject.id);
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body.artifacts,
    ).toStrictEqual([]);
    await move(actor, firstRun.threadId, currentProject.id);
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body.artifacts,
    ).toHaveLength(2);

    const literalArtifact = all.body.artifacts.find(({ title }) => {
      return title === "Budget%_draft";
    });
    if (!literalArtifact) {
      throw new Error("Expected the literal-title artifact");
    }
    await accept(
      client()(artifactCatalogContract).delete({
        headers: fixture.sessionHeaders(actor),
        params: { artifactId: literalArtifact.id },
      }),
      [200],
    );
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body.artifacts,
    ).toMatchObject([{ title: "Another report" }]);
    await chat.deleteThread(actor, firstRun.threadId);
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body.artifacts,
    ).toStrictEqual([]);
    // Removing source membership does not remove the surviving catalog entry.
    expect((await chat.listArtifactCatalog(actor)).artifacts).toContainEqual(
      expect.objectContaining({ title: "Another report" }),
    );
    await accept(
      client()(projectsContract).delete({
        headers: fixture.sessionHeaders(actor),
        params: { id: currentProject.id },
        body: { eventId: operationId() },
      }),
      [204],
    );
    expect(
      (await accept(candidates(actor, anchor.id), [200])).body,
    ).toStrictEqual({
      projectId: null,
      artifacts: [],
      nextCursor: null,
    });
  });

  it("notifies the original source Chat after create, title rename, republish and soft-delete", async () => {
    const publications = captureAblyPublications(context);
    const {
      actor,
      firstRun: original,
      secondRun: later,
    } = await createSourceRuns();
    const currentProject = await project(
      actor,
      "Mention project",
      original.threadId,
    );
    await move(actor, later.threadId, currentProject.id);
    const site = `notice-${randomUUID().slice(0, 8)}`;
    async function expectSourceChatNotification() {
      await flushWaitUntilForTest();
      const catalogChanges = publications.splice(0).filter(({ name }) => {
        return name.startsWith(chatArtifactCatalogChangedEvent(""));
      });
      expect(catalogChanges).toStrictEqual([
        {
          channel: `user:${actor.userId}`,
          name: chatArtifactCatalogChangedEvent(original.threadId),
        },
      ]);
    }
    const published = await publish(original.token, "Original title", site);
    await expectSourceChatNotification();
    const initial = (await accept(candidates(actor, later.threadId), [200]))
      .body.artifacts[0];
    if (!initial) {
      throw new Error("Expected a published artifact mention candidate");
    }
    await accept(
      client()(hostContract).updateSiteTitle({
        headers: fixture.sessionHeaders(actor),
        params: { publicSlug: published.publicSlug },
        body: { title: "Renamed title" },
      }),
      [200],
    );
    await expectSourceChatNotification();
    expect(
      (await accept(candidates(actor, later.threadId), [200])).body.artifacts,
    ).toMatchObject([{ id: initial.id, title: "Renamed title" }]);

    await publish(later.token, "Attempted replacement title", site);
    await expectSourceChatNotification();
    const reused = (await accept(candidates(actor, later.threadId), [200])).body
      .artifacts;
    expect(reused).toMatchObject([
      {
        id: initial.id,
        title: "Renamed title",
        sourceChatThread: { id: original.threadId },
      },
    ]);
    await accept(
      client()(artifactCatalogContract).delete({
        headers: fixture.sessionHeaders(actor),
        params: { artifactId: initial.id },
      }),
      [200],
    );
    await expectSourceChatNotification();
    expect(
      (await accept(candidates(actor, later.threadId), [200])).body.artifacts,
    ).toStrictEqual([]);
  });
});
