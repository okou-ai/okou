import { randomUUID } from "node:crypto";
import { beforeEach, describe, expect, it } from "vitest";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import {
  artifactCatalogContract,
  chatArtifactCatalogChangedEvent,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/contracts/realtime";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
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

async function search(actor: ApiTestUser, keyword?: string) {
  const result = await accept(
    client()(artifactMentionCandidatesContract).search({
      headers: fixture.sessionHeaders(actor),
      query: { keyword },
    }),
    [200],
  );
  return result.body.artifacts;
}

describe("Artifact candidates and catalog notifications", () => {
  beforeEach(() => {
    // The Ably client retains the key from its first use across cases.
    mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
  });

  it("finds personal and project artifacts without a destination Chat and isolates accounts", async () => {
    const { actor, firstRun, secondRun } = await createSourceRuns();
    const scope = await project(actor, "Work", firstRun.threadId);
    await publish(firstRun.token, "Plan_100%");
    await publish(secondRun.token, "Annual plan");

    await expect(search(actor, "pLaN")).resolves.toMatchObject([
      { title: "Plan_100%", sourceChatThread: { id: firstRun.threadId } },
      { title: "Annual plan", sourceChatThread: { id: secondRun.threadId } },
    ]);
    await expect(search(actor, "_100%")).resolves.toMatchObject([
      { title: "Plan_100%" },
    ]);
    await expect(search(actor, "%")).resolves.toHaveLength(1);
    await expect(search(actor, "Work")).resolves.toStrictEqual([]);
    await move(actor, firstRun.threadId, null);
    await move(actor, secondRun.threadId, scope.id);
    await expect(search(actor)).resolves.toHaveLength(2);

    const teammate = bdd.user({ orgId: actor.orgId });
    await expect(search(teammate)).resolves.toStrictEqual([]);
    const otherWorkspace = bdd.user({
      orgId: createUniqueStaffOrgIdFixture(),
      userId: actor.userId,
    });
    await expect(search(otherWorkspace)).resolves.toStrictEqual([]);
  });

  it("verifies the Chat owner and workspace", async () => {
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
    function expectNotifications(artifactId: string) {
      const changes = publications.splice(0).filter(({ name }) => {
        return (
          name.startsWith(chatArtifactCatalogChangedEvent("")) ||
          name === artifactChangedTopic
        );
      });
      const channel = `user-org:${actor.userId}:${actor.orgId}:member`;
      expect(changes).toHaveLength(2);
      expect(changes).toContainEqual({
        channel,
        name: chatArtifactCatalogChangedEvent(original.threadId),
      });
      expect(changes).toContainEqual({
        channel,
        name: artifactChangedTopic,
        data: { artifactId },
      });
    }
    const published = await publish(original.token, "Original title", site);
    const legacy = await accept(
      candidates(actor, later.threadId, { keyword: "Original" }),
      [200],
    );
    expect(legacy.body).toStrictEqual({
      projectId: null,
      artifacts: [],
      nextCursor: null,
    });
    async function sourceArtifacts() {
      const result = await accept(
        client()(artifactCatalogContract).list({
          headers: fixture.sessionHeaders(actor),
          query: { chatThreadId: original.threadId, direction: "desc" },
        }),
        [200],
      );
      return result.body.artifacts;
    }
    const [initial] = await sourceArtifacts();
    if (!initial) {
      throw new Error("Expected a published artifact");
    }
    expectNotifications(initial.id);
    await accept(
      client()(hostContract).updateSiteTitle({
        headers: fixture.sessionHeaders(actor),
        params: { publicSlug: published.publicSlug },
        body: { title: "Renamed title" },
      }),
      [200],
    );
    expectNotifications(initial.id);
    await expect(sourceArtifacts()).resolves.toMatchObject([
      { id: initial.id, title: "Renamed title" },
    ]);

    await publish(later.token, "Attempted replacement title", site);
    expectNotifications(initial.id);
    const reused = await sourceArtifacts();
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
    expectNotifications(initial.id);
    await expect(sourceArtifacts()).resolves.toStrictEqual([]);
    await expect(search(actor)).resolves.toStrictEqual([]);
  });
});
