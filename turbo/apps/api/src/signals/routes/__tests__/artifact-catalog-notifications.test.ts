import { readPersonalArtifacts } from "./helpers/personal-artifacts";
import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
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
import { joinAll } from "../../utils";
import { artifactCatalogRoutes } from "../artifact-catalog";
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
const { bdd, chatCallbacks } = fixture;
const host = createHostBddApi(context);
const routes = Object.freeze([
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

async function project(actor: ApiTestUser, fromThreadId: string) {
  const id = operationId();
  return (
    await accept(
      client()(projectsContract).create({
        headers: fixture.sessionHeaders(actor),
        body: { id, eventId: id, name: "Catalog notifications", fromThreadId },
      }),
      [201],
    )
  ).body;
}

async function move(actor: ApiTestUser, threadId: string, projectId: string) {
  await accept(
    client()(projectsContract).membership({
      headers: fixture.sessionHeaders(actor),
      params: { id: threadId },
      body: { projectId, eventId: operationId() },
    }),
    [200],
  );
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

async function publish(token: string, title: string, site: string) {
  const html = `<main>${title}</main>`;
  const actor = { bearerToken: token };
  const prepared = await host.prepareHostedSite(actor, {
    site,
    title,
    artifactKind: "hosted-site",
    spaFallback: false,
    files: [hostedTextFile("/index.html", html)],
  });
  await uploadHostedTextFiles(prepared, { "/index.html": html });
  await host.completeHostedSite(actor, prepared.deploymentId);
  return prepared;
}

describe("Artifact catalog notifications", () => {
  it("notifies the original source Chat after create, title rename, republish and soft-delete", async () => {
    mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
    const publications = captureAblyPublications(context);
    const {
      actor,
      firstRun: original,
      secondRun: later,
    } = await createSourceRuns();
    const currentProject = await project(actor, original.threadId);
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
    async function sourceArtifacts() {
      const result = await readPersonalArtifacts(
        context,
        fixture.sessionHeaders(actor),
        { chatThreadId: original.threadId },
      );
      return result.artifacts;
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
  });
});
