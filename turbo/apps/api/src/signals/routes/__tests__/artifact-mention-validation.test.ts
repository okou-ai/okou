import { randomUUID } from "node:crypto";
import { describe, expect, it, test } from "vitest";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { featureSwitchesRoutes } from "../feature-switches";
import { projectRoutes } from "../projects";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { createHostBddApi } from "./helpers/api-bdd-host";

const context = testContext();
const fixture = createChatEventsFixture(context);

function operation() {
  return createProjectOperationId(now(), randomUUID());
}

async function project(actor: ApiTestUser, name: string) {
  const id = operation();
  return (
    await accept(
      setupApp({ context, routes: projectRoutes })(projectsContract).create({
        headers: fixture.sessionHeaders(actor),
        body: { id, eventId: id, name },
      }),
      [201],
    )
  ).body;
}

async function setEnabled(
  actor: ApiTestUser,
  enabled: boolean,
  key = FeatureSwitchKey.ProjectArtifactMentions,
) {
  await accept(
    setupApp({ context, routes: featureSwitchesRoutes })(
      featureSwitchesContract,
    ).update({
      headers: fixture.sessionHeaders(actor),
      body: {
        switches: { [key]: enabled },
      },
    }),
    [200],
  );
}

function mention(artifactId: string, titleSnapshot = "Captured report") {
  return { type: "artifact" as const, artifactId, titleSnapshot };
}

function document(artifactId: string): UserMessageInputDocument {
  return { version: 1, parts: [mention(artifactId)] };
}

async function report(actor: ApiTestUser, sourceThreadId: string) {
  const source = await fixture.sendChatRun(actor, {
    threadId: sourceThreadId,
    prompt: "Produce a report",
  });
  const { execution } = await fixture.runExecution(source.runId);
  const bearer = `Bearer ${okouTokenFromExecution(execution)}`;
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  installHostedUploadTransport(context, storage);
  const upload = await accept(
    setupApp({ context, routes: uploadsPrepareRoutes })(
      uploadsContract,
    ).prepare({
      headers: { authorization: bearer },
      body: {
        filename: "report.pptx",
        contentType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        size: 11,
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in upload.body)) {
    throw new Error("Expected a single-part artifact upload");
  }
  const uploaded = await fetch(upload.body.uploadUrl, {
    method: "PUT",
    headers: upload.body.uploadHeaders,
    body: "report data",
  });
  expect(uploaded.status).toBe(200);
  await fixture.chat.completeUploadWithBearer(
    bearer,
    { id: upload.body.id },
    [200],
  );
  const catalog = await fixture.chat.listArtifactCatalog(actor, {
    chatThreadId: source.threadId,
  });
  const artifact = catalog.artifacts.find((item) => {
    return item.title === "report.pptx";
  });
  if (!artifact) {
    throw new Error("Expected the completed report in the catalog");
  }
  await fixture.cancelAndCompleteChatRun(actor, source.runId);
  return { artifactId: artifact.id, fileId: upload.body.id, storage };
}

async function resource() {
  const { actor } = await fixture.entitledNativeChatActor({
    userId: "user_3EWY21Oe3f15kfs3yYmbGgDb3NV",
  });
  await setEnabled(actor, true);
  const current = await project(actor, "Research");
  const sourceThread = await fixture.chat.createThread(actor, {
    projectId: current.id,
  });
  const uploaded = await report(actor, sourceThread.id);
  const destination = await fixture.chat.createThread(actor, {
    projectId: current.id,
  });
  return {
    actor,
    current,
    sourceThreadId: sourceThread.id,
    destinationId: destination.id,
    ...uploaded,
  };
}

async function deleteResource(actor: ApiTestUser, artifactId: string) {
  await accept(
    setupApp({ context, routes: artifactCatalogRoutes })(
      artifactCatalogContract,
    ).delete({
      headers: fixture.sessionHeaders(actor),
      params: { artifactId },
    }),
    [200],
  );
}

test("offers a standalone Library reference and resolves it for the new chat only while authorized", async () => {
  const { actor } = await fixture.entitledNativeChatActor();
  await setEnabled(actor, true, FeatureSwitchKey.ArtifactLibrary);
  const source = await fixture.chat.createThread(actor, {});
  const { artifactId, fileId } = await report(actor, source.id);
  const headers = fixture.sessionHeaders(actor);
  const catalog = setupApp({ context, routes: artifactCatalogRoutes })(
    artifactCatalogContract,
  );
  const listed = await accept(
    catalog.list({ headers, query: { direction: "desc" } }),
    [200],
  );
  expect(listed.body.artifacts).toContainEqual(
    expect.objectContaining({
      id: artifactId,
      chatReference: { projectId: null },
    }),
  );
  const click = () => {
    return catalog.get({
      headers,
      params: { artifactId },
      query: { forChat: "1" },
    });
  };
  expect((await accept(click(), [200])).body.chatReference).toStrictEqual({
    projectId: null,
  });

  const send = (
    destination: { kind: "outside" } | { kind: "project"; projectId: string },
  ) => {
    return fixture.chatEventsClient().send({
      headers,
      body: {
        clientThreadId: operation(),
        clientEventId: randomUUID(),
        chatThreadEventId: operation(),
        destination,
        prompt: "Read the report",
        hasTextContent: true,
        userMessage: document(artifactId),
      },
    });
  };
  const projectId = (await project(actor, "Research")).id;
  for (const destination of [
    { kind: "project", projectId },
    { kind: "outside" },
  ] as const) {
    const sent = await accept(send(destination), [201]);
    expect(sent.body.threadId).not.toBe(source.id);
    const events = await fixture.waitForThreadMessages(
      actor,
      sent.body.threadId,
      (items) => {
        return items.some((event) => {
          return event.eventType === "input.prompt" && !!event.runId;
        });
      },
    );
    const input = events.events.find((event) => {
      return event.eventType === "input.prompt" && !!event.runId;
    });
    if (!input?.runId) {
      throw new Error("Expected the new chat input to launch");
    }
    const prepared = await fixture.api.executionInput(input.runId);
    expect(prepared.prompt).toContain(
      artifactReferencePath(fileId, "report.pptx"),
    );
    await fixture.cancelAndCompleteChatRun(actor, input.runId);
  }

  await deleteResource(actor, artifactId);
  await accept(click(), [404]);
  await accept(send({ kind: "outside" }), [403]);
});

describe("Project artifact reference send and materialization", () => {
  it("keeps the document pure and resolves deduplicated references across Projects to the backing file", async () => {
    const item = await resource();
    const other = await project(item.actor, "Other");
    const destination = await fixture.chat.createThread(item.actor, {
      projectId: other.id,
    });
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        mention(item.artifactId),
        {
          type: "feedback",
          quote: "Review",
          note: [mention(item.artifactId.toUpperCase(), "Report note")],
        },
      ],
    };
    const eventId = randomUUID();
    const run = await fixture.sendChatRun(item.actor, {
      threadId: destination.id,
      clientEventId: eventId,
      prompt: "Review the report",
      userMessage,
    });
    const prepared = await fixture.api.executionInput(run.runId);
    const canonical = new URL(
      artifactReferencePath(item.fileId, "report.pptx"),
      env("APP_URL"),
    ).href;
    expect(item.artifactId).not.toBe(item.fileId);
    expect(prepared.prompt).toContain("[Artifact: Captured report]");
    expect(prepared.prompt).toContain("[Artifact: Report note]");
    expect(prepared.prompt.split(canonical)).toHaveLength(2);
    expect(prepared.prompt).toContain(
      "okou artifact download <reference> -o <local-path>",
    );
    const events = await fixture.chat.listThreadEvents(
      item.actor,
      run.threadId,
    );
    const input = events.events.find((event) => {
      return event.id === eventId;
    });
    if (!input || input.eventType !== "input.prompt") {
      throw new Error("Expected the stored input prompt");
    }
    expect(input).toMatchObject({
      userMessage: { parts: expect.arrayContaining(userMessage.parts) },
    });
    expect(JSON.stringify(input.userMessage)).not.toContain(canonical);
    await fixture.cancelChatRun(item.actor, run.runId);
  });

  it.each([
    "deleted",
    "hidden-source",
    "foreign-chat",
    "mixed-missing",
    "foreign-user",
    "foreign-org",
  ] as const)(
    "rejects %s cached references without enqueueing",
    async (boundary) => {
      const item = await resource();
      let actor = item.actor;
      let destinationId = item.destinationId;
      if (boundary === "deleted") {
        await deleteResource(actor, item.artifactId);
      } else if (boundary === "hidden-source") {
        await fixture.chat.deleteThread(actor, item.sourceThreadId);
      } else if (boundary === "foreign-chat") {
        const foreign = fixture.bdd.user({ orgId: actor.orgId });
        destinationId = (await fixture.chat.createThread(foreign, {})).id;
      } else if (boundary !== "mixed-missing") {
        actor = fixture.bdd.user(
          boundary === "foreign-user"
            ? { orgId: actor.orgId }
            : { userId: actor.userId },
        );
        await setEnabled(actor, true);
        const own = await project(actor, "Private elsewhere");
        destinationId = (
          await fixture.chat.createThread(actor, { projectId: own.id })
        ).id;
      }
      const eventId = randomUUID();
      const response = await fixture.chat.requestSendEvent(
        actor,
        {
          threadId: destinationId,
          clientEventId: eventId,
          prompt: "Use the report",
          userMessage:
            boundary === "mixed-missing"
              ? {
                  version: 1,
                  parts: [
                    mention(item.artifactId),
                    {
                      type: "feedback",
                      quote: "Review",
                      note: [mention(randomUUID())],
                    },
                  ],
                }
              : document(item.artifactId),
        },
        [403],
      );
      expect(response.body).toMatchObject({
        error: {
          code: "FORBIDDEN",
          message: "Artifact reference is unavailable",
        },
      });
      if (boundary !== "foreign-chat") {
        const events = await fixture.chat.listThreadEvents(
          actor,
          destinationId,
        );
        expect(
          events.events.some((event) => {
            return event.id === eventId;
          }),
        ).toBeFalsy();
      }
    },
  );

  it("accepts an Agent reference from a Project in a standalone active chat", async () => {
    const item = await resource();
    const destination = await fixture.chat.createThread(item.actor, {});
    const active = await fixture.sendChatRun(item.actor, {
      threadId: destination.id,
      prompt: "Keep working",
    });
    const { execution } = await fixture.runExecution(active.runId);
    const eventId = randomUUID();
    await fixture.requestSendEventWithBearer(
      okouTokenFromExecution(execution),
      {
        threadId: destination.id,
        clientEventId: eventId,
        prompt: "Read this report",
        userMessage: document(item.artifactId),
      },
      [201],
    );
    await setEnabled(item.actor, false);
    const delivered = await fixture.api.nextSteerableInput(
      execution.sandboxToken,
      active.runId,
    );
    expect(delivered.input).toMatchObject({ eventId });
    expect(delivered.input?.prompt).toContain(
      artifactReferencePath(item.fileId, "report.pptx"),
    );
    expect(delivered.input?.prompt).toContain('"status":"available"');
    await fixture.cancelChatRun(item.actor, active.runId);
  });

  it.each(["outside", "project"] as const)(
    "resolves a Project reference in a new %s chat",
    async (kind) => {
      const item = await resource();
      const destination =
        kind === "outside"
          ? { kind }
          : { kind, projectId: (await project(item.actor, "Other")).id };
      const clientThreadId = operation();
      const clientEventId = randomUUID();
      const response = await accept(
        fixture.chatEventsClient().send({
          headers: fixture.sessionHeaders(item.actor),
          body: {
            clientThreadId,
            clientEventId,
            chatThreadEventId: operation(),
            destination,
            prompt: "Start from this report",
            hasTextContent: true,
            userMessage: document(item.artifactId),
          },
        }),
        [201],
      );
      expect(response.body.threadId).toBe(clientThreadId);
      const events = await fixture.waitForThreadMessages(
        item.actor,
        clientThreadId,
        (items) => {
          return items.some((event) => {
            return (
              event.eventType === "input.prompt" && event.runId !== undefined
            );
          });
        },
      );
      const input = events.events.find((event) => {
        return event.eventType === "input.prompt" && event.runId !== undefined;
      });
      if (!input?.runId) {
        throw new Error("Expected the accepted first input to launch");
      }
      const prepared = await fixture.api.executionInput(input.runId);
      expect(prepared.prompt).toContain(
        artifactReferencePath(item.fileId, "report.pptx"),
      );
      await fixture.cancelChatRun(item.actor, input.runId);
    },
  );

  it("gates new writes but retains persisted active readers when disabled and reports later deletion without a URL", async () => {
    const item = await resource();
    const active = await fixture.sendChatRun(item.actor, {
      threadId: item.destinationId,
      prompt: "Keep working",
    });
    const { execution } = await fixture.runExecution(active.runId);
    const eventId = randomUUID();
    await fixture.chat.requestSendEvent(
      item.actor,
      {
        threadId: item.destinationId,
        clientEventId: eventId,
        prompt: "Use the report",
        userMessage: document(item.artifactId),
      },
      [201],
    );
    await setEnabled(item.actor, false);
    await setEnabled(item.actor, false, FeatureSwitchKey.ArtifactLibrary);
    await fixture.chat.requestSendEvent(
      item.actor,
      {
        threadId: item.destinationId,
        prompt: "New reference while off",
        userMessage: document(item.artifactId),
      },
      [403],
    );
    await deleteResource(item.actor, item.artifactId);
    const delivered = await fixture.api.nextSteerableInput(
      execution.sandboxToken,
      active.runId,
    );
    expect(delivered.input).toMatchObject({ eventId });
    expect(delivered.input?.prompt).toContain(
      '"title":"Captured report","status":"unavailable"',
    );
    expect(delivered.input?.prompt).not.toContain(item.fileId);
    expect(delivered.input?.prompt).not.toContain(item.artifactId);
    await fixture.cancelChatRun(item.actor, active.runId);
  });

  it("keeps queued references available when their source moves Projects", async () => {
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", "1");
    const item = await resource();
    const active = await fixture.sendChatRun(item.actor, {
      threadId: item.destinationId,
      prompt: "Keep working",
    });
    const queued = await fixture.sendWaitingChatInput(item.actor, {
      threadId: item.destinationId,
      prompt: "Read later",
      userMessage: document(item.artifactId),
    });
    const moved = await project(item.actor, "Moved");
    await accept(
      setupApp({ context, routes: projectRoutes })(projectsContract).membership(
        {
          headers: fixture.sessionHeaders(item.actor),
          params: { id: item.sourceThreadId },
          body: { projectId: moved.id, eventId: operation() },
        },
      ),
      [200],
    );
    const { sandboxHeaders } = await fixture.runExecution(active.runId);
    await fixture.completeChatRunOk(active.runId, sandboxHeaders);
    const run = await queued.launchedRun();
    const prepared = await fixture.api.executionInput(run.runId);
    expect(prepared.prompt).toContain(
      '"title":"Captured report","status":"available"',
    );
    expect(prepared.prompt).toContain(
      artifactReferencePath(item.fileId, "report.pptx"),
    );
    await fixture.cancelChatRun(item.actor, run.runId);
  });

  it("publishes only top-level and nested title text, without granting access to referenced resources", async () => {
    const item = await resource();
    const eventId = randomUUID();
    const run = await fixture.sendChatRun(item.actor, {
      threadId: item.destinationId,
      clientEventId: eventId,
      prompt: "Review",
      userMessage: {
        version: 1,
        parts: [
          mention(item.artifactId, "Public label"),
          {
            type: "feedback",
            quote: "Review",
            note: [mention(item.artifactId, "Nested label")],
          },
        ],
      },
    });
    const events = await fixture.chat.listThreadEvents(
      item.actor,
      run.threadId,
    );
    const selected = events.events.find((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.revokesEventId === eventId &&
        event.runId === run.runId
      );
    });
    if (!selected) {
      throw new Error("Expected the run-associated shareable input");
    }
    const client = setupApp({ context, routes: sharedThreadRoutes })(
      sharedThreadsContract,
    );
    const shared = await accept(
      client.create({
        headers: fixture.sessionHeaders(item.actor),
        params: { threadId: run.threadId },
        body: { eventIds: [selected.id] },
      }),
      [201],
    );
    const exported = await accept(
      client.get({ params: { id: shared.body.id } }),
      [200],
    );
    const text = JSON.stringify(exported.body);
    expect(text).toContain("[Artifact: Public label]");
    expect(text).toContain("[Artifact: Nested label]");
    expect(text).not.toContain(item.artifactId);
    expect(text).not.toContain(item.fileId);
    expect(text).not.toContain("Artifact references for this input");
    expect(
      (await fixture.chat.getArtifactCatalogEntry(item.actor, item.artifactId))
        .visibility,
    ).toBe("private");
    await fixture.cancelChatRun(item.actor, run.runId);
  });

  it("resolves a Project hosted presentation in a standalone chat to its current HTML deployment", async () => {
    const item = await resource();
    const source = await fixture.sendChatRun(item.actor, {
      threadId: item.sourceThreadId,
      prompt: "Host a presentation",
    });
    const { execution } = await fixture.runExecution(source.runId);
    const actor = { bearerToken: okouTokenFromExecution(execution) };
    const host = createHostBddApi(context);
    const body = "<main>Project presentation</main>";
    const prepared = await host.prepareHostedSite(actor, {
      site: `mention-${randomUUID()}`,
      title: "Project presentation",
      spaFallback: false,
      files: [hostedTextFile("/index.html", body)],
      artifactKind: "presentation-html",
    });
    await uploadHostedTextFiles(prepared, { "/index.html": body });
    await host.completeHostedSite(actor, prepared.deploymentId);
    const catalog = await fixture.chat.listArtifactCatalog(item.actor, {
      chatThreadId: item.sourceThreadId,
    });
    const hosted = catalog.artifacts.find((artifact) => {
      return (
        artifact.kind === "presentation" && artifact.id !== item.artifactId
      );
    });
    if (!hosted) {
      throw new Error("Expected the hosted presentation in the catalog");
    }
    await fixture.cancelAndCompleteChatRun(item.actor, source.runId);
    const destination = await fixture.chat.createThread(item.actor, {});
    const run = await fixture.sendChatRun(item.actor, {
      threadId: destination.id,
      prompt: "Read the slides",
      userMessage: document(hosted.id),
    });
    const input = await fixture.api.executionInput(run.runId);
    expect(input.prompt).toContain(
      artifactReferencePath(prepared.deploymentId, "index.html"),
    );
    expect(input.prompt).toContain('"kind":"presentation"');
    expect(input.prompt).not.toContain(
      artifactReferencePath(hosted.id, "index.html"),
    );
    await fixture.cancelChatRun(item.actor, run.runId);
  });
});
