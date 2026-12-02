import { randomUUID } from "node:crypto";
import { HeadObjectCommand, ListObjectsV2Command } from "@aws-sdk/client-s3";
import { describe, expect, it } from "vitest";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import {
  buildArtifactKeyV2,
  buildArtifactPrefixV2,
} from "../../../lib/file-url";
import { now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { chatEventsRoutes } from "../chat-events";
import { projectRoutes } from "../projects";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { installS3Fixture } from "./helpers/template-publish-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);

function projects() {
  return setupApp({ context, routes: projectRoutes })(projectsContract);
}

async function createProject(actor: ApiTestUser, name: string) {
  const id = createProjectOperationId(now(), randomUUID());
  return (
    await accept(
      projects().create({
        headers: fixture.sessionHeaders(actor),
        body: { id, eventId: id, name },
      }),
      [201],
    )
  ).body;
}

function mention(projectId: string, nameSnapshot = "Captured project") {
  return { type: "project" as const, projectId, nameSnapshot };
}

describe("project reference admission through chat send", () => {
  it("admits ordinary chat messages without Project references", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const project = await createProject(actor, "The conversation's Project");
    const thread = await fixture.chat.createThread(actor, {
      projectId: project.id,
    });
    const run = await fixture.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "No project references",
    });
    expect((await fixture.api.readRun(actor, run.runId)).prompt).toBe(
      "No project references",
    );
    const { execution } = await fixture.runExecution(run.runId);
    expect(execution.appendSystemPrompt).toContain(
      `Current Project: "The conversation's Project" (PROJECT_ID=${project.id})`,
    );
    await fixture.cancelChatRun(actor, run.runId);
  });

  it("preserves multiple, repeated and mixed-case references in ordinary parts and feedback notes", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const first = await createProject(actor, "Research");
    const second = await createProject(actor, "Launch");
    const document: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "text", text: "Compare " },
        mention(second.id, "Captured launch"),
        mention(first.id.toUpperCase(), "Uppercase research"),
        mention(second.id, "Repeated launch"),
        {
          type: "feedback",
          quote: "Review the dependencies",
          note: [
            mention(first.id, "Research note"),
            { type: "text", text: " then " },
            mention(second.id.toUpperCase(), "Launch note"),
          ],
        },
      ],
    };
    const eventId = randomUUID();
    const run = await fixture.sendChatRun(actor, {
      clientEventId: eventId,
      prompt: "Compare projects",
      userMessage: document,
    });
    const events = await fixture.chat.listThreadEvents(actor, run.threadId);
    expect(
      events.events.find((event) => {
        return event.id === eventId;
      }),
    ).toMatchObject({
      eventType: "input.prompt",
      userMessage: {
        ...document,
        parts: [
          ...document.parts,
          presentationPreferenceContextPart({ format: null }),
        ],
      },
    });
    const prepared = await fixture.api.readRun(actor, run.runId);
    expect(prepared.prompt).toContain(
      `[Captured launch](/projects/${second.id})[Uppercase research](/projects/${first.id.toUpperCase()})[Repeated launch](/projects/${second.id})`,
    );
    expect(prepared.prompt).toContain(
      `[Research note](/projects/${first.id}) then [Launch note](/projects/${second.id.toUpperCase()})`,
    );
    await fixture.cancelChatRun(actor, run.runId);
  });

  it("uses the Project name captured before attachment verification", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const project = await createProject(actor, "Research at send");
    const thread = await fixture.chat.createThread(actor, {
      projectId: project.id,
    });
    const storage = installS3Fixture(context);
    const filename = "project.txt";
    const contentType = "text/plain";
    const bytes = Buffer.from("Project context");
    const upload = await fixture.chat.prepareUpload(actor, {
      filename,
      contentType,
      size: bytes.length,
    });
    if (!("uploadUrl" in upload)) {
      throw new Error("Expected a single-part upload");
    }
    storage.put(upload.uploadUrl, bytes, contentType);
    const key = storage.signedKey(upload.uploadUrl);
    const send = context.mocks.s3.send.getMockImplementation();
    if (!key || !send) {
      throw new Error("Expected an attachment object and storage transport");
    }
    context.mocks.s3.send.mockImplementation(async (command: unknown) => {
      if (command instanceof HeadObjectCommand && command.input.Key === key) {
        await accept(
          projects().update({
            headers: fixture.sessionHeaders(actor),
            params: { id: project.id },
            body: {
              eventId: createProjectOperationId(now(), randomUUID()),
              name: "Research during verification",
            },
          }),
          [200],
        );
      }
      return await send(command);
    });
    const run = await fixture.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Use the referenced Project",
      userMessage: {
        version: 1,
        parts: [
          mention(project.id),
          {
            type: "file",
            fileId: upload.id,
            filenameSnapshot: filename,
            contentType,
          },
        ],
      },
    });
    const { execution } = await fixture.runExecution(run.runId);
    expect(execution.appendSystemPrompt).toContain(
      'current name="Research at send"',
    );
    expect(execution.appendSystemPrompt).toContain(
      `Current Project: "Research at send" (PROJECT_ID=${project.id})`,
    );
    const renamed = await accept(
      projects().get({
        headers: fixture.sessionHeaders(actor),
        params: { id: project.id },
      }),
      [200],
    );
    expect(renamed.body.name).toBe("Research during verification");
    await fixture.cancelChatRun(actor, run.runId);
  });

  it("stops attachment preparation when rejecting an unavailable Project", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const thread = await fixture.chat.createThread(actor, {});
    installS3Fixture(context);
    const fileId = randomUUID();
    const filename = "attachment.txt";
    const contentType = "text/plain";
    const key = buildArtifactKeyV2(fileId, filename);
    const prefix = buildArtifactPrefixV2(fileId);
    const send = context.mocks.s3.send.getMockImplementation();
    if (!send) {
      throw new Error("Expected an object storage transport");
    }
    let listedAttachment = false;
    const release = createDeferredPromise<void>(context.signal);
    context.mocks.s3.send.mockImplementation(async (command: unknown) => {
      if (command instanceof HeadObjectCommand && command.input.Key === key) {
        // A miss can only trigger a LIST after the Project rejection returns.
        await release.promise;
      }
      if (
        command instanceof ListObjectsV2Command &&
        command.input.Prefix === prefix
      ) {
        listedAttachment = true;
      }
      return await send(command);
    });
    const eventId = randomUUID();
    const response = await fixture.chat
      .requestSendEvent(
        actor,
        {
          threadId: thread.id,
          clientEventId: eventId,
          prompt: "Send with an unavailable Project",
          userMessage: {
            version: 1,
            parts: [
              mention(randomUUID()),
              {
                type: "file",
                fileId,
                filenameSnapshot: filename,
                contentType,
              },
            ],
          },
        },
        [404],
      )
      .finally(() => {
        release.resolve();
      });
    expect(response.body).toMatchObject({ error: { code: "NOT_FOUND" } });
    await flushWaitUntilForTest();
    expect(listedAttachment).toBeFalsy();
    const { events } = await fixture.chat.listThreadEvents(actor, thread.id);
    expect(
      events.some(({ id }) => {
        return id === eventId;
      }),
    ).toBeFalsy();
  });

  it("uses current Project names and missing references when a queued input launches", async () => {
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", "1");
    const { actor } = await fixture.entitledNativeChatActor();
    const bound = await createProject(actor, "Bound before pick");
    const linked = await createProject(actor, "Linked before pick");
    const deleted = await createProject(actor, "Deleted before pick");
    const thread = await fixture.chat.createThread(actor, {
      projectId: bound.id,
    });
    const blocking = await fixture.sendChatRun(actor, {
      threadId: thread.id,
      prompt: "Keep the thread busy",
    });
    const queued = await fixture.sendWaitingChatInput(actor, {
      threadId: thread.id,
      prompt: "Use these Projects",
      userMessage: {
        version: 1,
        parts: [
          mention(deleted.id, "Deleted link"),
          {
            type: "feedback",
            quote: "Check the linked Project",
            note: [mention(linked.id.toUpperCase(), "Feedback link")],
          },
        ],
      },
    });

    for (const [project, name] of [
      [bound, "Bound at pick"],
      [linked, "Linked at pick"],
    ] as const) {
      await accept(
        projects().update({
          headers: fixture.sessionHeaders(actor),
          params: { id: project.id },
          body: {
            eventId: createProjectOperationId(now(), randomUUID()),
            name,
          },
        }),
        [200],
      );
    }
    await accept(
      projects().delete({
        headers: fixture.sessionHeaders(actor),
        params: { id: deleted.id },
        body: { eventId: createProjectOperationId(now(), randomUUID()) },
      }),
      [204],
    );
    const { sandboxHeaders } = await fixture.runExecution(blocking.runId);
    await fixture.completeChatRunOk(blocking.runId, sandboxHeaders);
    const { runId } = await queued.launchedRun();
    const { execution } = await fixture.runExecution(runId);
    expect(execution.appendSystemPrompt).toContain(
      `Current Project: "Bound at pick" (PROJECT_ID=${bound.id})`,
    );
    expect(execution.appendSystemPrompt).toContain(
      'current name="Linked at pick"',
    );
    expect(execution.appendSystemPrompt).toContain(
      `Mentioned Project "Deleted link" (${deleted.id}) is unavailable.`,
    );
    await fixture.cancelChatRun(actor, runId);
  });

  it.each(["ordinary", "feedback"] as const)(
    "rejects a mixed valid/missing batch from %s without publishing an input",
    async (location) => {
      const { actor } = await fixture.entitledNativeChatActor();
      const project = await createProject(actor, "Available");
      const thread = await fixture.chat.createThread(actor, {});
      const before = await fixture.chat.listThreadEvents(actor, thread.id);
      const references = [mention(project.id), mention(randomUUID())];
      const result = await fixture.chat.requestSendEvent(
        actor,
        {
          threadId: thread.id,
          prompt: "Unavailable project",
          userMessage: {
            version: 1,
            parts:
              location === "ordinary"
                ? references
                : [{ type: "feedback", quote: "Review", note: references }],
          },
        },
        [404],
      );
      expect(result.body).toMatchObject({
        error: {
          code: "NOT_FOUND",
          message: "Project or conversation not found",
        },
      });
      expect(
        (await fixture.chat.listThreadEvents(actor, thread.id)).events,
      ).toStrictEqual(before.events);
    },
  );

  it.each(["user", "organization"] as const)(
    "rejects a batch containing a foreign %s project without leaking its existence",
    async (boundary) => {
      const { actor } = await fixture.entitledNativeChatActor();
      const own = await createProject(actor, "Own");
      const foreign = fixture.bdd.user(
        boundary === "user" ? { orgId: actor.orgId } : { userId: actor.userId },
      );
      const other = await createProject(foreign, "Private elsewhere");
      const result = await fixture.chat.requestSendEvent(
        actor,
        {
          prompt: "Cannot use a foreign project",
          userMessage: {
            version: 1,
            parts: [mention(own.id), mention(other.id)],
          },
        },
        [404],
      );
      expect(result.body).toMatchObject({
        error: {
          code: "NOT_FOUND",
          message: "Project or conversation not found",
        },
      });
    },
  );

  it("retains request validation for malformed reference IDs", async () => {
    const actor = fixture.bdd.user();
    const response = await setupRawAppRequest({
      context,
      routes: chatEventsRoutes,
    })("/api/chat/events", {
      method: "POST",
      headers: {
        ...fixture.sessionHeaders(actor),
        "content-type": "application/json",
      },
      body: JSON.stringify({
        prompt: "Malformed project",
        hasTextContent: true,
        userMessage: { version: 1, parts: [mention("not-a-uuid")] },
      }),
    });
    expect(response.status).toBe(400);
  });

  it("does not enqueue references for an already aborted application owner", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const project = await createProject(actor, "Available");
    const thread = await fixture.chat.createThread(actor, {});
    const response = await fixture.requestSendEventRaw(
      actor,
      {
        threadId: thread.id,
        prompt: "Aborted reference send",
        hasTextContent: true,
        userMessage: { version: 1, parts: [mention(project.id)] },
      },
      AbortSignal.abort(new DOMException("Application stopped", "AbortError")),
    );
    expect(response).toStrictEqual({
      status: 500,
      body: { error: "Internal server error" },
    });
    expect(
      (await fixture.chat.listThreadEvents(actor, thread.id)).events,
    ).toStrictEqual([]);
  });

  it("keeps the captured input or rejects admission when a referenced project is deleted concurrently", async () => {
    const { actor } = await fixture.entitledNativeChatActor();
    const project = await createProject(actor, "Deleting");
    const thread = await fixture.chat.createThread(actor, {});
    const eventId = randomUUID();
    const document: UserMessageInputDocument = {
      version: 1,
      parts: [mention(project.id), mention(project.id)],
    };
    const [sending, deletion] = await Promise.all([
      fixture.chat.requestSendEvent(
        actor,
        {
          threadId: thread.id,
          clientEventId: eventId,
          prompt: "Concurrent deletion",
          userMessage: document,
        },
        [201, 404],
      ),
      projects().delete({
        headers: fixture.sessionHeaders(actor),
        params: { id: project.id },
        body: { eventId: createProjectOperationId(now(), randomUUID()) },
      }),
    ]);
    expect(deletion.status).toBe(204);
    await flushWaitUntilForTest();
    const events = await fixture.chat.listThreadEvents(actor, thread.id);
    const input = events.events.find((event) => {
      return event.id === eventId;
    });
    if (sending.status === 201) {
      expect(input).toMatchObject({
        userMessage: {
          ...document,
          parts: [
            ...document.parts,
            presentationPreferenceContextPart({ format: null }),
          ],
        },
      });
    } else {
      expect(input).toBeUndefined();
      expect(sending.body).toMatchObject({
        error: {
          code: "NOT_FOUND",
          message: "Project or conversation not found",
        },
      });
    }
    await expect(
      projects().get({
        headers: fixture.sessionHeaders(actor),
        params: { id: project.id },
      }),
    ).resolves.toMatchObject({ status: 404 });
  });
});
