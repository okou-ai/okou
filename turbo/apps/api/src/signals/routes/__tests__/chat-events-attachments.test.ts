import { threadEventCursor } from "./helpers/api-bdd-chat-files";
import {
  HeadObjectCommand,
  ListObjectsV2Command,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import type {
  GenerationTemplateRequest,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { presentationTemplatesContract } from "@okouai/api-contracts/contracts/presentation-templates";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import {
  ILLUSTRATION_TEMPLATE_ITEMS,
  PRESENTATION_TEMPLATE_PICKER_ITEMS,
  WEBSITE_TEMPLATE_ITEMS,
  WORKFLOW_TEMPLATE_ITEMS,
} from "@okouai/core";
import { DOCUMENT_TEMPLATE_ITEMS } from "@okouai/core/document-template-items";
import {
  formatUserPresentationTemplateId,
  userPresentationTemplateDirectory,
} from "@okouai/core/presentation-template-selection";
import { findPresentationRunbookPackage } from "@okouai/core/resource-registry";
import { userTemplateDirectory } from "@okouai/core/user-template-selection";
import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  buildArtifactKeyV2,
  buildArtifactPrefixV2,
} from "../../../lib/file-url";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { presentationTemplatesRoutes } from "../presentation-templates";
import { userTemplatesRoutes } from "../user-templates";
import { expectApiError, type ApiTestUser } from "./helpers/api-bdd";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { chatEventDisplayText } from "./helpers/chat-event";
import {
  assistantEvent,
  createChatEventsFixture,
  eventBackedContents,
  userMessageWithTemplate,
  userMessages,
  type PromptMessage,
} from "./helpers/chat-events-fixture";
import { setPaidToolDisabled } from "./helpers/paid-tools";
import { createRouteMocks } from "./helpers/route-test";
import {
  installS3Fixture,
  tarGz,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const context = testContext();
const reads = createRunReadsApi(context);
const {
  bdd,
  api,
  chat,
  chatCallbacks,
  entitledChatActor: createEntitledChatActor,
  sendChatRun,
  runExecution,
  waitForThreadMessages,
  waitForRunUserMessage,
  completeChatRunOk,
  cancelAndCompleteChatRun,
  requestSendEventRaw,
} = createChatEventsFixture(context);

// These sends observe native Runner execution runs; Sonnet's Pi route can
// finish API-first before the Runner execution, cancel, and callback steps run.
async function entitledChatActor() {
  const result = await createEntitledChatActor();
  await api.updateUserModelPreference(result.actor, "claude-fable-5-1");
  return result;
}

/**
 * A send only enqueues its input; the background pick replaces it with an
 * `input.prompt` that carries the launched run.
 */
async function waitForLaunchedRunId(
  actor: ApiTestUser,
  threadId: string,
  clientEventId: string,
): Promise<string> {
  await flushWaitUntilForTest();
  const messages = await chat.listThreadEvents(actor, threadId);
  const runId = userMessages(messages.events).find((message) => {
    return message.revokesEventId === clientEventId;
  })?.runId;
  if (runId === undefined) {
    throw new Error("Expected the picked input to launch a run");
  }
  return runId;
}

async function publishPrivateChatTemplates(actor: ApiTestUser) {
  const fixture = installS3Fixture(context);
  const sourceFileId = await uploadTemplateFile(
    context,
    actor,
    fixture,
    { filename: "brand.pdf", contentType: "application/pdf" },
    Buffer.from("%PDF-1.7 brand source"),
  );
  const pageFileId = await uploadTemplateFile(
    context,
    actor,
    fixture,
    { filename: "page-001.png", contentType: "image/png" },
    Buffer.from("cover"),
  );
  const packageFileId = await uploadTemplateFile(
    context,
    actor,
    fixture,
    { filename: "package.tar.gz", contentType: "application/gzip" },
    tarGz([
      { path: "SKILL.md", content: "# Apply this brand\n" },
      { path: "design-system.md", content: "Ink on warm paper.\n" },
    ]),
  );
  const body = {
    title: "Private brand",
    sourceFileId,
    pageFileIds: [pageFileId],
    packageFileId,
  };
  const headers = { authorization: "Bearer clerk-session" };
  const presentations = setupApp({
    context,
    routes: presentationTemplatesRoutes,
  })(presentationTemplatesContract);
  const customs = setupApp({ context, routes: userTemplatesRoutes })(
    userTemplatesContract,
  );
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  const presentation = await accept(
    presentations.publish({ headers, body }),
    [200],
  );
  const custom = await accept(
    customs.publish({ headers, body: { ...body, kind: "presentation" } }),
    [200],
  );
  return {
    presentations,
    customs,
    presentationId: presentation.body.id,
    customId: custom.body.id,
  };
}

describe("CHAT-02: generation templates and attachments", () => {
  it("uses the userMessage document for the runtime prompt", async () => {
    const { actor } = await entitledChatActor();

    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    if (!style) {
      throw new Error("Expected a registered illustration style");
    }
    const generationTemplate: GenerationTemplateRequest = {
      type: "illustration",
      selection: { illustrationStyleId: style.illustrationStyleId },
    };
    const fileId = randomUUID();
    const referencedThreadId = randomUUID();
    const mailDraftId = randomUUID();
    const feedbackPrompt =
      `The user quoted 2 parts of an email draft (mail draft ID: ${mailDraftId}):\n\n` +
      "> First quote\n\nClarify this point\n\n---\n\n" +
      `> Second quote\n\nAdd supporting evidence from [Roadmap](/chats/${referencedThreadId})`;
    const prompt =
      `Review [Roadmap](/chats/${referencedThreadId}) now\n\n` + feedbackPrompt;
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "template",
          titleSnapshot: style.title,
          template: generationTemplate,
        },
        {
          type: "file",
          fileId,
          filenameSnapshot: "brief.pdf",
          contentType: "application/pdf",
        },
        { type: "text", text: "Review " },
        {
          type: "chat_thread",
          threadId: referencedThreadId,
          titleSnapshot: "Roadmap",
        },
        { type: "text", text: " now" },
        {
          type: "feedback",
          quote: "First quote",
          note: [{ type: "text", text: "Clarify this point" }],
          eventId: "assistant-event-first-quote",
          range: { start: 0, end: 11 },
          source: {
            type: "mail",
            id: mailDraftId,
            status: "draft",
          },
        },
        {
          type: "feedback",
          quote: "Second quote",
          note: [
            { type: "text", text: "Add supporting evidence from " },
            {
              type: "chat_thread",
              threadId: referencedThreadId,
              titleSnapshot: "Roadmap",
            },
          ],
          source: {
            type: "mail",
            id: mailDraftId,
            status: "draft",
          },
        },
        {
          type: "source",
          kind: "slack",
          href: "https://vm0.slack.com/archives/C123/p456",
        },
      ],
    };
    chat.mockCompletedUploadObject(actor, fileId, "brief.pdf", 42);

    const sent = await sendChatRun(actor, {
      prompt,
      userMessage,
    });

    const run = await api.executionInput(sent.runId);
    expect(run.prompt).toBe(
      [
        `[Template #1: ${style.title} (illustration)]`,
        `[Web file] brief.pdf (application/pdf)\n   [ID] ${fileId}`,
        prompt,
      ].join("\n\n"),
    );
    expect(run.appendSystemPrompt).toContain("# Inline Templates");
    expect(run.appendSystemPrompt).toContain(style.illustrationStyleId);

    const messages = await waitForThreadMessages(
      actor,
      sent.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return message.runId === sent.runId;
        });
      },
    );
    const message = userMessages(messages.events).find(
      (item): item is PromptMessage => {
        return item.eventType === "input.prompt" && item.runId === sent.runId;
      },
    );
    expect(message).toMatchObject({
      content: null,
      userMessage: {
        version: 1,
        parts: [
          ...userMessage.parts,
          presentationPreferenceContextPart({ format: null }),
          { type: "model", selectedModel: "claude-fable-5-1" },
        ],
      },
    });

    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it("lists the chat threads the message links", async () => {
    const { actor } = await entitledChatActor();

    const referencedThreadId = randomUUID();
    const referencedThread = {
      type: "chat_thread",
      threadId: referencedThreadId,
      titleSnapshot: 'Q3 "launch" plan',
    } as const;
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        referencedThread,
        {
          type: "feedback",
          quote: "Draft",
          note: [{ type: "text", text: "Compare with " }, referencedThread],
        },
      ],
    };

    const thread = await chat.createThread(actor, {});
    const sent = await sendChatRun(actor, {
      threadId: thread.id,
      prompt: "legacy fallback",
      userMessage,
    });

    const run = await api.executionInput(sent.runId);
    expect(run.appendSystemPrompt).toContain(
      [
        "# Referenced conversations",
        "",
        "The current message links:",
        `- Chat thread "Q3 \\"launch\\" plan": CHAT_THREAD_ID=${referencedThreadId}`,
        "",
        "Work sent to another chat with `okou chat send` runs independently and does not report back here. Use an authorized chat-run-finished Workflow automation when completion notifications are needed.",
      ].join("\n"),
    );

    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it("projects referenced passages without requiring every feedback note", async () => {
    const { actor } = await entitledChatActor();

    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "feedback",
          quote: "First quote",
          note: [{ type: "text", text: "Clarify the owner" }],
        },
        {
          type: "feedback",
          quote: "Second quote",
          note: [],
        },
      ],
    };
    const prompt =
      "The user quoted 2 parts of your reply:\n\n" +
      "> First quote\n\nClarify the owner\n\n---\n\n" +
      "> Second quote";

    const sent = await sendChatRun(actor, {
      prompt: "legacy fallback",
      userMessage,
    });

    const run = await api.executionInput(sent.runId);
    expect(run.prompt).toBe(prompt);
    expect(run.appendSystemPrompt).not.toContain("# Referenced conversations");

    const messages = await waitForThreadMessages(
      actor,
      sent.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return message.runId === sent.runId;
        });
      },
    );
    const message = userMessages(messages.events).find(
      (item): item is PromptMessage => {
        return item.eventType === "input.prompt" && item.runId === sent.runId;
      },
    );
    expect(message?.userMessage?.parts.slice(0, 2)).toStrictEqual(
      userMessage.parts,
    );

    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it("attributes artifact quotes to stored snapshots without granting file access", async () => {
    const { actor } = await entitledChatActor();
    const owner = bdd.user();
    const storage = installS3Fixture(context);
    const bytes = Buffer.from("The file currently has a different name.");
    const uploaded = await chat.prepareUpload(owner, {
      filename: "current-name.md",
      contentType: "text/markdown",
      size: bytes.length,
    });
    if (!("uploadUrl" in uploaded)) {
      throw new Error("Expected a single-part upload");
    }
    storage.put(uploaded.uploadUrl, bytes, "text/markdown");
    await chat.completeUpload(owner, { id: uploaded.id });
    await chat.requestWebFileUrl(actor, uploaded.id, [404]);
    const source = {
      type: "artifact" as const,
      fileId: uploaded.id,
      filenameSnapshot: "quoted-name.md",
      artifactId: randomUUID(),
    };
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "feedback", quote: "First passage", note: [], source },
        {
          type: "feedback",
          quote: "Second passage\nwith another line",
          note: [{ type: "text", text: "Clarify this" }],
          source,
        },
      ],
    };
    const sent = await sendChatRun(actor, {
      prompt: "legacy fallback",
      userMessage,
    });
    const run = await api.executionInput(sent.runId);
    expect(run.prompt).toBe(
      `The user quoted 2 parts of a file "quoted-name.md" (file ID: ${uploaded.id}):\n\n` +
        "> First passage\n\n---\n\n> Second passage\n> with another line\n\nClarify this",
    );
    expect(run.prompt).not.toContain(source.artifactId);
    expect(run.prompt).not.toContain(uploaded.uploadUrl);
    const messages = await chat.listThreadEvents(actor, sent.threadId);
    const message = userMessages(messages.events).find((item) => {
      return item.eventType === "input.prompt" && item.runId === sent.runId;
    });
    if (message?.eventType !== "input.prompt") {
      throw new Error("Expected the submitted user message in history");
    }
    expect(message.userMessage?.parts.slice(0, 2)).toStrictEqual(
      userMessage.parts,
    );
    await chat.requestWebFileUrl(actor, uploaded.id, [404]);
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it.each(["fileId", "filenameSnapshot", "artifactId"] as const)(
    "keeps artifact quotes separate when %s differs",
    async (difference) => {
      const { actor } = await entitledChatActor();
      const source = {
        type: "artifact" as const,
        fileId: randomUUID(),
        filenameSnapshot: "brief.md",
      };
      const otherSource = {
        ...source,
        ...(difference === "fileId" ? { fileId: randomUUID() } : {}),
        ...(difference === "filenameSnapshot"
          ? { filenameSnapshot: "renamed.md" }
          : {}),
        ...(difference === "artifactId" ? { artifactId: randomUUID() } : {}),
      };
      const sent = await sendChatRun(actor, {
        prompt: "legacy fallback",
        userMessage: {
          version: 1,
          parts: [
            { type: "feedback", quote: "First passage", note: [], source },
            {
              type: "feedback",
              quote: "Second passage",
              note: [],
              source: otherSource,
            },
          ],
        },
      });
      const run = await api.executionInput(sent.runId);
      expect(run.prompt).toBe(
        "The user quoted 2 selected passages:\n\n" +
          `Source: a file "brief.md" (file ID: ${source.fileId})\n\n> First passage\n\n---\n\n` +
          `Source: a file "${otherSource.filenameSnapshot}" (file ID: ${otherSource.fileId})\n\n> Second passage`,
      );
      if (otherSource.artifactId !== undefined) {
        expect(run.prompt).not.toContain(otherSource.artifactId);
      }
      await cancelAndCompleteChatRun(actor, sent.runId);
    },
    90_000,
  );

  it("keeps artifact, mail and source-less quotes in order", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const mailId = randomUUID();
    const sentId = `gmail-${randomUUID()}`;
    const sent = await sendChatRun(actor, {
      prompt: "legacy fallback",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "feedback",
            quote: "Artifact passage",
            note: [],
            source: { type: "artifact", fileId, filenameSnapshot: "brief.md" },
          },
          {
            type: "feedback",
            quote: "Email passage",
            note: [],
            source: { type: "mail", id: mailId, status: "sent", sentId },
          },
          { type: "feedback", quote: "Reply passage", note: [] },
        ],
      },
    });
    const run = await api.executionInput(sent.runId);
    expect(run.prompt).toBe(
      "The user quoted 3 selected passages:\n\n" +
        `Source: a file "brief.md" (file ID: ${fileId})\n\n> Artifact passage\n\n---\n\n` +
        `Source: a sent email (mail ID: ${mailId}, sent ID: ${sentId})\n\n> Email passage\n\n---\n\n` +
        "> Reply passage",
    );
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it("projects forwarded passages from the authoritative source title", async () => {
    const { actor } = await entitledChatActor();

    const source = await sendChatRun(actor, {
      prompt: "source content selected for forwarding",
    });
    await chat.renameThread(actor, source.threadId, "Source launch plan");
    const targetThread = await chat.createThread(actor, {});
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "feedback",
          quote: "The deployment window is fifteen minutes.",
          note: [],
        },
      ],
    };
    const expectedPrompt =
      'The user forwarded this from the chat "Source launch plan":\n\n' +
      "> The deployment window is fifteen minutes.";
    const forwardedEventId = randomUUID();
    const forwarded = await chat.requestSendEvent(
      actor,
      {
        threadId: targetThread.id,
        prompt: "legacy fallback",
        userMessage,
        sourceRunId: source.runId,
        clientEventId: forwardedEventId,
      },
      [201],
    );
    expect(forwarded.body).toMatchObject({
      threadId: targetThread.id,
    });
    const forwardedRunId = await waitForLaunchedRunId(
      actor,
      targetThread.id,
      forwardedEventId,
    );

    const run = await api.readRun(actor, forwardedRunId);
    expect(run.prompt).toBe(expectedPrompt);
    const messages = await chat.listThreadEvents(actor, targetThread.id);
    const forwardedMessage = userMessages(messages.events).find(
      (message): message is PromptMessage => {
        return (
          message.eventType === "input.prompt" &&
          message.runId === forwardedRunId
        );
      },
    );
    expect(forwardedMessage?.userMessage?.parts).toContainEqual({
      type: "chat_thread",
      runId: source.runId,
      threadId: source.threadId,
      titleSnapshot: "Source launch plan",
    });

    await cancelAndCompleteChatRun(actor, forwardedRunId);
    await cancelAndCompleteChatRun(actor, source.runId);
  }, 90_000);

  it("preserves common source labels in forwarded prompts", async () => {
    const { actor } = await entitledChatActor();

    const source = await chat.sendAndLaunch(actor, {
      prompt: "source content selected for forwarded mail feedback",
    });
    await chat.renameThread(actor, source.threadId, "Source launch plan");
    const draftMailId = randomUUID();
    const sentMailId = randomUUID();
    const sentProviderId = `gmail-${randomUUID()}`;
    const multiMailId = randomUUID();
    const cases: readonly {
      readonly name: string;
      readonly userMessage: UserMessageInputDocument;
      readonly expectedPrompt: string;
    }[] = [
      {
        name: "artifact snapshot without a note",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "The file launch date is Wednesday.",
              note: [],
              source: {
                type: "artifact",
                fileId: "forwarded-file-id",
                filenameSnapshot: "launch-plan.md",
                artifactId: "private-artifact-id",
              },
            },
          ],
        },
        expectedPrompt:
          'The user forwarded this from the chat "Source launch plan":\n\n' +
          'Source: a file "launch-plan.md" (file ID: forwarded-file-id)\n\n' +
          "> The file launch date is Wednesday.",
      },
      {
        name: "draft feedback with a note",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "The draft launch date is Thursday.",
              note: [{ type: "text", text: "Please update this email draft." }],
              source: {
                type: "mail",
                id: draftMailId,
                status: "draft",
              },
            },
          ],
        },
        expectedPrompt:
          'The user forwarded this from the chat "Source launch plan":\n\n' +
          `Source: an email draft (mail draft ID: ${draftMailId})\n\n` +
          "> The draft launch date is Thursday.\n\n" +
          "Please update this email draft.",
      },
      {
        name: "sent quote without a note",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "The sent launch date is Friday.",
              note: [],
              source: {
                type: "mail",
                id: sentMailId,
                status: "sent",
                sentId: sentProviderId,
              },
            },
          ],
        },
        expectedPrompt:
          'The user forwarded this from the chat "Source launch plan":\n\n' +
          `Source: a sent email (mail ID: ${sentMailId}, sent ID: ${sentProviderId})\n\n` +
          "> The sent launch date is Friday.",
      },
      {
        name: "multiple passages from one draft",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "The first draft passage.",
              note: [],
              source: {
                type: "mail",
                id: multiMailId,
                status: "draft",
              },
            },
            {
              type: "feedback",
              quote: "The second draft passage.",
              note: [{ type: "text", text: "Keep these passages together." }],
              source: {
                type: "mail",
                id: multiMailId,
                status: "draft",
              },
            },
          ],
        },
        expectedPrompt:
          'The user forwarded 2 parts from the chat "Source launch plan":\n\n' +
          `Source: an email draft (mail draft ID: ${multiMailId})\n\n` +
          "> The first draft passage.\n\n---\n\n" +
          "> The second draft passage.\n\n" +
          "Keep these passages together.",
      },
    ];

    for (const scenario of cases) {
      const targetThread = await chat.createThread(actor, {});
      const forwardedEventId = randomUUID();
      const forwarded = await chat.requestSendEvent(
        actor,
        {
          threadId: targetThread.id,
          prompt: "legacy fallback",
          userMessage: scenario.userMessage,
          sourceRunId: source.runId,
          clientEventId: forwardedEventId,
        },
        [201],
      );
      expect(forwarded.body, scenario.name).toMatchObject({
        threadId: targetThread.id,
      });
      const forwardedRunId = await waitForLaunchedRunId(
        actor,
        targetThread.id,
        forwardedEventId,
      );

      const run = await api.readRun(actor, forwardedRunId);
      expect(run.prompt).toBe(scenario.expectedPrompt);
      const messages = await chat.listThreadEvents(actor, targetThread.id);
      const forwardedMessage = userMessages(messages.events).find(
        (message): message is PromptMessage => {
          return (
            message.eventType === "input.prompt" &&
            message.runId === forwardedRunId
          );
        },
      );
      expect(forwardedMessage?.userMessage?.parts).toStrictEqual(
        expect.arrayContaining([
          ...scenario.userMessage.parts,
          expect.objectContaining({
            type: "chat_thread",
            runId: source.runId,
          }),
        ]),
      );

      await cancelAndCompleteChatRun(actor, forwardedRunId);
    }
    await cancelAndCompleteChatRun(actor, source.runId);
  }, 90_000);

  it("projects multiple inline templates into one ordered prompt and one shared context", async () => {
    const { actor } = await entitledChatActor();

    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    const workflow = WORKFLOW_TEMPLATE_ITEMS[0];
    const presentation = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
      return item.slug === "taped-consulting";
    });
    if (!style || !workflow || !presentation) {
      throw new Error("Expected registered inline templates");
    }
    const illustrationTemplate: GenerationTemplateRequest = {
      type: "illustration",
      selection: { illustrationStyleId: style.illustrationStyleId },
    };
    const workflowTemplate: GenerationTemplateRequest = {
      type: "workflow",
      selection: { workflowTemplateId: workflow.id },
    };
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "text", text: "Use " },
        {
          type: "template",
          titleSnapshot: style.title,
          template: illustrationTemplate,
        },
        { type: "text", text: " for the dog, then " },
        {
          type: "template",
          titleSnapshot: workflow.title,
          template: workflowTemplate,
        },
        { type: "text", text: " for the follow-up" },
        {
          type: "feedback",
          quote: "Earlier answer",
          note: [
            { type: "text", text: "Restyle with " },
            {
              type: "template",
              titleSnapshot: style.title,
              template: illustrationTemplate,
            },
            { type: "text", text: " and " },
            {
              type: "template",
              titleSnapshot: presentation.title,
              template: {
                type: "presentation",
                selection: {
                  templateId: presentation.templateId,
                  colorSystemId: presentation.colorSystemId,
                },
              },
            },
          ],
        },
      ],
    };

    const sent = await sendChatRun(actor, {
      prompt: "legacy fallback",
      userMessage,
    });
    const run = await api.executionInput(sent.runId);
    const firstMarker = `[Template #1: ${style.title} (illustration)]`;
    const secondMarker = `[Template #2: ${workflow.title} (workflow)]`;
    const feedbackMarker = `[Template #3: ${style.title} (illustration)]`;
    const presentationMarker =
      "[Template #4: Taped Consulting Presentation (presentation)]";
    expect(run.prompt).toContain(
      `Use ${firstMarker} for the dog, then ${secondMarker} for the follow-up`,
    );
    expect(run.prompt).toContain(
      `Restyle with ${feedbackMarker} and ${presentationMarker}`,
    );
    expect(run.prompt.indexOf(firstMarker)).toBeLessThan(
      run.prompt.indexOf(secondMarker),
    );

    const systemPrompt = run.appendSystemPrompt ?? "";
    expect(systemPrompt.match(/^# Inline Templates$/gm)).toHaveLength(1);
    expect(systemPrompt).toContain("## Template #1 (illustration)");
    expect(systemPrompt).toContain("## Template #2 (workflow)");
    expect(systemPrompt).toContain("## Template #3 (illustration)");
    expect(systemPrompt).toContain("## Template #4 (presentation)");
    expect(systemPrompt).toContain(
      "Selected presentation template: Taped Consulting Presentation (template:html-ppt-taped-consulting)",
    );
    expect(systemPrompt).toContain(style.illustrationStyleId);
    expect(systemPrompt).toContain(workflow.id);

    const messages = await waitForThreadMessages(
      actor,
      sent.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return message.runId === sent.runId;
        });
      },
    );
    const message = userMessages(messages.events).find(
      (item): item is PromptMessage => {
        return item.eventType === "input.prompt" && item.runId === sent.runId;
      },
    );
    expect(message).toMatchObject({
      content: null,
      userMessage: {
        version: 1,
        parts: [
          ...userMessage.parts,
          presentationPreferenceContextPart({ format: null }),
          { type: "model", selectedModel: "claude-fable-5-1" },
        ],
      },
    });
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it.each([undefined, "html", "pptx"] as const)(
    "routes an attached presentation to its %s format package and preserves the selection",
    async (outputFormat) => {
      const { actor } = await entitledChatActor();
      const template: GenerationTemplateRequest = {
        type: "presentation",
        selection: {
          templateId: "template:html-ppt-schoolhouse",
          colorSystemId: "color-system:bauhaus-primary",
          ...(outputFormat ? { outputFormat } : {}),
        },
      };
      const userMessage: UserMessageInputDocument = {
        version: 1,
        parts: [
          { type: "text", text: "Prepare a school community briefing using " },
          { type: "template", titleSnapshot: "Schoolhouse", template },
        ],
      };
      const sent = await sendChatRun(actor, {
        prompt: "Prepare a school community briefing",
        userMessage,
      });
      const run = await api.executionInput(sent.runId);
      const native = outputFormat === "pptx";
      const resourceId = native
        ? "template:pptx-schoolhouse-runbook"
        : "template:html-ppt-schoolhouse-runbook";
      expect(run.appendSystemPrompt).toContain(
        `Pull the selected package once: okou resource pull ${resourceId}`,
      );
      expect(run.appendSystemPrompt).toContain(
        `Package output format: ${native ? "PPTX" : "HTML"}`,
      );
      expect(run.appendSystemPrompt).toContain(
        native
          ? "./generated/resources/pptx/schoolhouse-native/SKILL.md"
          : "./generated/resources/schoolhouse/SKILL.md",
      );
      expect(run.appendSystemPrompt).toContain(
        "The message wins over the selected format preference",
      );
      expect(run.appendSystemPrompt).toContain(
        native
          ? "Author an editable native PPTX directly with the selected package"
          : "Keep all slides and visible content in index.html",
      );
      const messages = await chat.listThreadEvents(actor, sent.threadId);
      const message = userMessages(messages.events).find(
        (event): event is PromptMessage => {
          return (
            event.eventType === "input.prompt" && event.runId === sent.runId
          );
        },
      );
      expect(message?.userMessage?.parts).toContainEqual({
        type: "template",
        titleSnapshot: "Schoolhouse",
        template,
      });
      await cancelAndCompleteChatRun(actor, sent.runId);
    },
    90_000,
  );

  it("uses runbook names for presentation prompts while preserving picker titles in chat history", async () => {
    const { actor } = await entitledChatActor();
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "text", text: "Compare these presentation templates: " },
        ...PRESENTATION_TEMPLATE_PICKER_ITEMS.map(
          (item): UserMessageInputDocument["parts"][number] => {
            return {
              type: "template",
              titleSnapshot: item.title,
              template: {
                type: "presentation",
                selection: {
                  templateId: item.templateId,
                  colorSystemId: item.colorSystemId,
                  previewUrl: item.embedUrl,
                },
              },
            };
          },
        ),
      ],
    };
    const sent = await sendChatRun(actor, {
      prompt: "Compare these presentation templates",
      userMessage,
    });
    const run = await api.executionInput(sent.runId);

    for (const [index, item] of PRESENTATION_TEMPLATE_PICKER_ITEMS.entries()) {
      const runbook = findPresentationRunbookPackage(item.templateId);
      if (!runbook) {
        throw new Error(
          `Expected a presentation runbook for ${item.templateId}`,
        );
      }
      expect(run.prompt).toContain(
        `[Template #${index + 1}: ${runbook.name} (presentation)]`,
      );
      expect(run.appendSystemPrompt).toContain(
        `Selected presentation template: ${runbook.name} (${item.templateId})`,
      );
    }

    const messages = await chat.listThreadEvents(actor, sent.threadId);
    const message = userMessages(messages.events).find(
      (item): item is PromptMessage => {
        return item.eventType === "input.prompt" && item.runId === sent.runId;
      },
    );
    expect(message?.userMessage?.parts).toStrictEqual([
      ...userMessage.parts,
      presentationPreferenceContextPart({ format: null }),
      { type: "model", selectedModel: "claude-fable-5-1" },
    ]);
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it("preserves the attachment userMessage order in the runtime prompt", async () => {
    const { actor } = await entitledChatActor();

    const fileId = randomUUID();
    chat.mockCompletedUploadObject(actor, fileId, "api-input.txt", 12);
    const sent = await sendChatRun(actor, {
      prompt: "plain API attachment",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: "api-input.txt",
            contentType: "text/plain",
          },
          { type: "text", text: "plain API attachment" },
        ],
      },
    });

    const run = await api.readRun(actor, sent.runId);
    expect(run.prompt).toBe(
      [
        `[Web file] api-input.txt (text/plain)\n   [ID] ${fileId}`,
        "plain API attachment",
      ].join("\n\n"),
    );
    const messages = await waitForThreadMessages(
      actor,
      sent.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return message.runId === sent.runId;
        });
      },
    );
    expect(
      userMessages(messages.events).find((message) => {
        return message.runId === sent.runId;
      }),
    ).toMatchObject({
      content: null,
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: "api-input.txt",
            contentType: "text/plain",
          },
          { type: "text", text: "plain API attachment" },
          presentationPreferenceContextPart({ format: null }),
          { type: "model", selectedModel: "claude-fable-5-1" },
        ],
      },
    });
    expect(
      chatEventDisplayText(
        userMessages(messages.events).find((message) => {
          return message.runId === sent.runId;
        })!,
      ),
    ).toBe("plain API attachment");
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 60_000);

  it("uses only the canonical template part", async () => {
    const { actor } = await entitledChatActor();

    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    if (!style) {
      throw new Error("Expected a registered illustration style");
    }
    const generationTemplate: GenerationTemplateRequest = {
      type: "illustration",
      selection: { illustrationStyleId: style.illustrationStyleId },
    };
    const sent = await sendChatRun(actor, {
      prompt: "draw a dog",
      template: generationTemplate,
    });

    const run = await api.executionInput(sent.runId);
    expect(run.prompt).toBe(
      "draw a dog\n\n[Template #1: Illustration template (illustration)]",
    );
    const systemPrompt = run.appendSystemPrompt ?? "";
    expect(systemPrompt).toContain("# Inline Templates");
    expect(systemPrompt).toContain(style.illustrationStyleId);
    const messages = await chat.listThreadEvents(actor, sent.threadId);
    const message = userMessages(messages.events).find((event) => {
      return event.eventType === "input.prompt" && event.runId === sent.runId;
    });
    expect(message).toMatchObject({
      userMessage: {
        version: 1,
        parts: expect.arrayContaining([
          {
            type: "template",
            titleSnapshot: "Illustration template",
            template: generationTemplate,
          },
        ]),
      },
    });
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 90_000);

  it.each([
    "Create a presentation.\nNumber of slides: 10.",
    "Create a video.\nDuration: 6s.\nAudio: off.",
    "Create an image.\nAspect ratio: 1:1.",
  ])(
    "preserves client-authored additional info in the agent prompt: %s",
    async (additionalInfo) => {
      const { actor } = await entitledChatActor();
      const prompt = "Our launch brief";
      const userMessage: UserMessageInputDocument = {
        version: 1,
        parts: [
          { type: "additional_info", text: additionalInfo },
          { type: "text", text: prompt },
        ],
      };
      const sent = await sendChatRun(actor, { prompt, userMessage });
      const run = await api.readRun(actor, sent.runId);
      expect(run.prompt).toBe(`${additionalInfo}\n\n${prompt}`);
      const messages = await chat.listThreadEvents(actor, sent.threadId);
      const message = userMessages(messages.events).find((event) => {
        return event.eventType === "input.prompt" && event.runId === sent.runId;
      });
      if (!message) {
        throw new Error("Expected the sent message to be persisted");
      }
      expect(message).toMatchObject({
        userMessage: { parts: expect.arrayContaining(userMessage.parts) },
      });
      expect(chatEventDisplayText(message)).toBe(prompt);
      await cancelAndCompleteChatRun(actor, sent.runId);
    },
    90_000,
  );

  it("includes cover capture and publishing guidance for templates and revisions", async () => {
    const { actor: owner } = await entitledChatActor();
    if (!owner.orgId) {
      throw new Error("Expected an organization");
    }
    const actor = { ...owner, orgId: owner.orgId };
    // Pinned by slug because the assertions below quote this runbook by name.
    const template = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
      return item.slug === "playful-launch-presentation";
    });
    if (!template) {
      throw new Error("Expected a registered presentation runbook item");
    }
    const colorSystemId = template.colorSystemId;
    if (!colorSystemId) {
      throw new Error(
        "Expected the presentation template to have a color system",
      );
    }

    const presentation = await sendChatRun(actor, {
      prompt: "make a launch deck",
      template: {
        type: "presentation",
        selection: {
          colorSystemId,
          templateId: template.templateId,
        },
      },
    });
    const presentationRun = await api.executionInput(presentation.runId);
    expect(presentationRun.prompt).toBe(
      "make a launch deck\n\n[Template #1: Playful Launch Presentation (presentation)]",
    );
    const presentationPrompt = presentationRun.appendSystemPrompt ?? "";
    expect(presentationPrompt).toMatch(
      /# Current User Info[\s\S]+# Current Integration[\s\S]+# Inline Templates[\s\S]+# Built-in image model[\s\S]+# Restricted Explicit Content/,
    );
    expect(presentationPrompt.match(/^# .+$/gm)?.at(-1)).toBe(
      "# Restricted Explicit Content",
    );
    expect(presentationPrompt).toContain("okou host screenshot");
    expect(presentationPrompt).toContain(" --preview ");
    expect(presentationPrompt).toContain("# Inline Templates");
    expect(presentationPrompt).toContain(
      "Selected presentation template: Playful Launch Presentation (template:html-ppt-playful-launch)",
    );
    expect(presentationPrompt).toContain(
      `okou resource pull ${template.templateId}-runbook --dir ./generated/resources`,
    );
    const colorToken = colorSystemId
      .replace("color-system:", "")
      .replaceAll("-", "_");
    expect(presentationPrompt).toContain(`Color system token: ${colorToken}`);
    expect(presentationPrompt).toContain(
      "./generated/resources/playful-launch/SKILL.md",
    );
    expect(presentationPrompt).toContain(
      "Keep all slides and visible content in index.html; render the first slide without JavaScript",
    );
    expect(presentationPrompt).toContain("--artifact-kind presentation-html");
    await cancelAndCompleteChatRun(actor, presentation.runId);

    const revision = await sendChatRun(actor, {
      threadId: presentation.threadId,
      prompt: "Revise the deck and publish the updated HTML",
    });
    const revisionPrompt =
      (await api.executionInput(revision.runId)).appendSystemPrompt ?? "";
    expect(revisionPrompt).not.toContain("# Inline Templates");
    expect(revisionPrompt).toContain("okou host screenshot");
    expect(revisionPrompt).toContain("previewImageUrl");
    await cancelAndCompleteChatRun(actor, revision.runId);

    const websiteTemplate = WEBSITE_TEMPLATE_ITEMS[0];
    if (!websiteTemplate) {
      throw new Error("Expected a registered website template");
    }
    const website = await sendChatRun(actor, {
      prompt: "make a campaign landing page",
      template: {
        type: "website",
        selection: { websiteTemplateId: websiteTemplate.id },
      },
    });
    const websiteRun = await api.executionInput(website.runId);
    const websitePrompt = websiteRun.appendSystemPrompt ?? "";
    expect(websitePrompt).toContain("okou host screenshot");
    expect(websitePrompt).toContain(" --preview ");
    expect(websitePrompt).toContain("# Inline Templates");
    expect(websitePrompt).toContain(
      `Template: ${websiteTemplate.title} (${websiteTemplate.id})`,
    );
    expect(websitePrompt).toContain(
      "okou resource pull template:black-slabs --dir ./generated/resources",
    );
    expect(websitePrompt).toContain(
      "Image workflow: use supplied images first;",
    );
    expect(websitePrompt).toMatch(
      /run `okou generate image-batch start <manifest\.tsv> <state-dir>`/,
    );
    expect(websitePrompt).toMatch(
      /with `okou generate image-batch wait <state-dir>`/,
    );
    await cancelAndCompleteChatRun(actor, website.runId);
  }, 90_000);

  it("keeps selected templates usable without recommending disabled managed image generation", async () => {
    const { actor } = await entitledChatActor();
    await setPaidToolDisabled(context, actor, "image-generation", true);
    const presentation = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
      return item.slug === "playful-launch-presentation";
    });
    const website = WEBSITE_TEMPLATE_ITEMS[0];
    const illustration = ILLUSTRATION_TEMPLATE_ITEMS[0];
    if (!presentation || !website || !illustration) {
      throw new Error("Expected registered templates");
    }
    const templates: readonly GenerationTemplateRequest[] = [
      {
        type: "presentation",
        selection: { templateId: presentation.templateId },
      },
      { type: "website", selection: { websiteTemplateId: website.id } },
      {
        type: "illustration",
        selection: { illustrationStyleId: illustration.illustrationStyleId },
      },
    ];
    for (const template of templates) {
      const run = await sendChatRun(actor, {
        prompt: "use this template",
        template,
      });
      const prompt =
        (await api.executionInput(run.runId)).appendSystemPrompt ?? "";
      expect(prompt).toContain("# Inline Templates");
      expect(prompt).not.toContain("okou generate image-batch");
      expect(prompt).not.toContain("--provider built-in");
      expect(prompt).not.toContain("# Built-in image model");
      expect(prompt).toContain("okou connector search");
      if (template.type === "illustration") {
        expect(prompt).toContain(
          `Style: ${illustration.title} (${illustration.illustrationStyleId})`,
        );
        expect(prompt).toMatch(/- Style description: \S/);
      }
      await cancelAndCompleteChatRun(actor, run.runId);
    }
  });

  it("uses R2 for archive-backed styles", async () => {
    const { actor } = await entitledChatActor();
    const style = ILLUSTRATION_TEMPLATE_ITEMS.find((item) => {
      return item.illustrationStyleId === "image-style:ink-storefront";
    });
    if (!style) {
      throw new Error("Expected the ink-storefront illustration style");
    }

    const defaultR2Run = await sendChatRun(actor, {
      prompt: "draw a flower shop from the default R2 source",
      template: {
        type: "illustration",
        selection: { illustrationStyleId: style.illustrationStyleId },
      },
    });
    const defaultR2Prompt =
      (await api.executionInput(defaultR2Run.runId)).appendSystemPrompt ?? "";
    expect(defaultR2Prompt).toContain(
      "Style source: private R2 registry resource image-style:ink-storefront",
    );
    expect(defaultR2Prompt).toContain("--compile --style-source r2");
    await cancelAndCompleteChatRun(actor, defaultR2Run.runId);
  }, 90_000);

  it("is one-shot: a follow-up without re-attaching the style gets no template context", async () => {
    const { actor } = await entitledChatActor();
    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    if (!style) {
      throw new Error("Expected a registered illustration style");
    }

    // Turn 1: the user explicitly attaches the style — the live block is present.
    const first = await sendChatRun(actor, {
      prompt: "draw a fox",
      template: {
        type: "illustration",
        selection: { illustrationStyleId: style.illustrationStyleId },
      },
    });
    const firstPrompt = (await api.executionInput(first.runId))
      .appendSystemPrompt;
    expect(firstPrompt).toContain("# Inline Templates");
    expect(firstPrompt).toContain(
      `okou generate image --provider built-in --style ${style.illustrationStyleId} --prompt "<user request>" --compile`,
    );
    expect(firstPrompt).toContain("Follow the returned packet completely");
    expect(firstPrompt).toContain(
      "If the R2 source is unavailable, stop without generating; do not fall back to GitHub.",
    );
    expect(firstPrompt).toContain("--compiled-prompt");
    expect(firstPrompt).toContain(style.illustrationStyleId);

    const firstExecution = await runExecution(first.runId);
    chatCallbacks.mockChatOutputEvents([assistantEvent(0, "here is a fox")]);
    await completeChatRunOk(first.runId, firstExecution.sandboxHeaders, {
      lastEventSequence: 0,
    });
    await waitForThreadMessages(actor, first.threadId, (items) => {
      return eventBackedContents(items, first.runId).some((message) => {
        return message.content === "here is a fox";
      });
    });

    // Turn 2: a follow-up without re-attaching the style gets no template
    // context.
    const second = await sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "another one",
    });
    const secondPrompt = (await api.executionInput(second.runId))
      .appendSystemPrompt;
    expect(secondPrompt).not.toContain("# Inline Templates");
    expect(secondPrompt).toContain("# This Chat Thread");
    expect(secondPrompt).not.toContain(style.illustrationStyleId);
    await waitForRunUserMessage(
      actor,
      first.threadId,
      second.runId,
      "another one",
    );
    await cancelAndCompleteChatRun(actor, second.runId);

    // Turn 3: attaching a website template resolves only that selection.
    const websiteTemplate = WEBSITE_TEMPLATE_ITEMS[0];
    if (!websiteTemplate) {
      throw new Error("Expected a registered website template");
    }
    const third = await sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "now make a website",
      template: {
        type: "website",
        selection: { websiteTemplateId: websiteTemplate.id },
      },
    });
    const thirdPrompt = (await api.executionInput(third.runId))
      .appendSystemPrompt;
    expect(thirdPrompt).toContain(
      `Template: ${websiteTemplate.title} (${websiteTemplate.id})`,
    );
    expect(thirdPrompt).toContain("When you produce a website");
    // The illustration style is not attached to this message; only the selected
    // website template supplies live instructions for this turn.
    expect(thirdPrompt).not.toContain(style.illustrationStyleId);
    await cancelAndCompleteChatRun(actor, third.runId);

    // A brand-new thread starts clean: neither template carries over.
    const fresh = await sendChatRun(actor, { prompt: "draw a cat" });
    const freshPrompt = (await api.executionInput(fresh.runId))
      .appendSystemPrompt;
    expect(freshPrompt).not.toContain("# Inline Templates");
    expect(freshPrompt).not.toContain(
      "okou generate image --provider built-in --style",
    );
    expect(freshPrompt).not.toContain(style.illustrationStyleId);
    await cancelAndCompleteChatRun(actor, fresh.runId);
  }, 120_000);

  it("injects workflow templates as one-shot context without prior template selections", async () => {
    const { actor } = await entitledChatActor();
    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    const workflowTemplate = WORKFLOW_TEMPLATE_ITEMS[0];
    if (!style) {
      throw new Error("Expected a registered illustration style");
    }
    if (!workflowTemplate) {
      throw new Error("Expected a registered workflow template");
    }

    const illustration = await sendChatRun(actor, {
      prompt: "draw a labeled inbox",
      template: {
        type: "illustration",
        selection: { illustrationStyleId: style.illustrationStyleId },
      },
    });
    const illustrationPrompt = (await api.executionInput(illustration.runId))
      .appendSystemPrompt;
    expect(illustrationPrompt).toContain("# Inline Templates");
    expect(illustrationPrompt).toContain(style.illustrationStyleId);
    await cancelAndCompleteChatRun(actor, illustration.runId);

    const workflow = await sendChatRun(actor, {
      threadId: illustration.threadId,
      prompt: "create the workflow version",
      template: {
        type: "workflow",
        selection: { workflowTemplateId: workflowTemplate.id },
      },
    });
    const workflowPrompt = (await api.executionInput(workflow.runId))
      .appendSystemPrompt;
    expect(workflowPrompt).toContain("# Inline Templates");
    expect(workflowPrompt).toContain(
      `Auto-inbox label (${workflowTemplate.id})`,
    );
    expect(workflowPrompt).toContain("Use the workflow-setup skill");
    expect(workflowPrompt).toContain(
      "Save the reusable workflow draft as soon as the template behavior is clear.",
    );
    expect(workflowPrompt).toContain("Gmail label-applied automation");
    // The cancelled illustration run remains incomplete context with the
    // same model and runtime, without carrying over its template selection.
    expect(workflowPrompt).toContain("# Incomplete Rounds Context");
    expect(workflowPrompt).toContain("User: draw a labeled inbox");
    expect(workflowPrompt).not.toContain(style.illustrationStyleId);
    await cancelAndCompleteChatRun(actor, workflow.runId);

    const followUp = await sendChatRun(actor, {
      threadId: illustration.threadId,
      prompt: "continue the thread",
    });
    const followUpPrompt = (await api.executionInput(followUp.runId))
      .appendSystemPrompt;
    // Both cancelled runs remain incomplete context without carrying either
    // prior template selection into this run.
    expect(followUpPrompt).not.toContain("# Inline Templates");
    expect(followUpPrompt).not.toContain(workflowTemplate.id);
    expect(followUpPrompt).toContain("# Incomplete Rounds Context");
    expect(followUpPrompt).toContain("User: draw a labeled inbox");
    expect(followUpPrompt).toContain("User: create the workflow version");
    expect(followUpPrompt).not.toContain(style.illustrationStyleId);
    await cancelAndCompleteChatRun(actor, followUp.runId);
  }, 120_000);

  it("rejects unavailable templates at pick and launches all templates once they are shared", async () => {
    const { actor } = await entitledChatActor();
    const orgId = actor.orgId;
    if (!orgId) {
      throw new Error("Expected a chat organization");
    }
    const owner = bdd.user({ orgId });
    const { presentations, customs, presentationId, customId } =
      await publishPrivateChatTemplates(owner);
    const style = ILLUSTRATION_TEMPLATE_ITEMS[0];
    if (!style) {
      throw new Error("Expected an illustration template");
    }
    const illustration: GenerationTemplateRequest = {
      type: "illustration",
      selection: { illustrationStyleId: style.illustrationStyleId },
    };
    const presentation: GenerationTemplateRequest = {
      type: "presentation",
      selection: {
        templateId: formatUserPresentationTemplateId(presentationId),
      },
    };
    const custom: GenerationTemplateRequest = {
      type: "custom",
      selection: { userTemplateId: customId },
    };
    const arms: readonly {
      readonly template: GenerationTemplateRequest;
      readonly message: string;
    }[] = [
      { template: presentation, message: "Presentation template not found" },
      {
        template: {
          type: "presentation",
          selection: {
            templateId: formatUserPresentationTemplateId(randomUUID()),
          },
        },
        message: "Presentation template not found",
      },
      { template: custom, message: "Custom template not found" },
      {
        template: {
          type: "custom",
          selection: { userTemplateId: randomUUID() },
        },
        message: "Custom template not found",
      },
    ];
    const credits = (await api.readBillingStatus(actor)).credits;
    await flushWaitUntilForTest();
    const storageWrites = context.mocks.s3.send.mock.calls.filter(
      ([command]) => {
        return command instanceof PutObjectCommand;
      },
    ).length;
    const storageSignatures = context.mocks.s3.getSignedUrl.mock.calls.length;
    for (const arm of arms) {
      const clientEventId = randomUUID();
      const rejected = await chat.requestSendEvent(
        actor,
        {
          clientEventId,
          prompt: "use both selected templates",
          userMessage: {
            version: 1,
            parts: [
              {
                type: "template",
                titleSnapshot: style.title,
                template: illustration,
              },
              {
                type: "template",
                titleSnapshot: "Selected brand",
                template: arm.template,
              },
              { type: "text", text: "use both selected templates" },
            ],
          },
        },
        [201],
      );
      if (rejected.status !== 201) {
        throw new Error("Expected the selection to enqueue before pick");
      }
      const settled = await waitForThreadMessages(
        actor,
        rejected.body.threadId,
        (events) => {
          return events.some((event) => {
            return (
              event.eventType === "input.rejected" &&
              event.revokesEventId === clientEventId
            );
          });
        },
      );
      expect(settled.events).toContainEqual(
        expect.objectContaining({
          eventType: "input.rejected",
          revokesEventId: clientEventId,
          error: "bad_request",
        }),
      );
      expect(settled.events).toContainEqual(
        expect.objectContaining({
          eventType: "output.error",
          content: arm.message,
          error: "bad_request",
        }),
      );
      expect(
        settled.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();
    }
    await flushWaitUntilForTest();
    // Rejected inputs must not initialize runner storage or sign its URLs.
    expect(
      context.mocks.s3.send.mock.calls.filter(([command]) => {
        return command instanceof PutObjectCommand;
      }),
    ).toHaveLength(storageWrites);
    expect(context.mocks.s3.getSignedUrl).toHaveBeenCalledTimes(
      storageSignatures,
    );
    expect((await api.readBillingStatus(actor)).credits).toBe(credits);

    // Sharing through the owner APIs makes both packages readable. The same
    // pick must now preserve every selected template, including the built-in.
    createRouteMocks(context).clerk.session(owner.userId, orgId);
    const headers = { authorization: "Bearer clerk-session" };
    await accept(
      presentations.update({
        headers,
        params: { templateId: presentationId },
        body: { visibility: "public" },
      }),
      [200],
    );
    await accept(
      customs.update({
        headers,
        params: { templateId: customId },
        body: { visibility: "organization" },
      }),
      [200],
    );
    const sent = await sendChatRun(actor, {
      prompt: "use all three selected templates",
      userMessage: {
        version: 1,
        parts: [
          ...[illustration, presentation, custom].map((template) => {
            return {
              type: "template" as const,
              titleSnapshot: "Selected template",
              template,
            };
          }),
          { type: "text", text: "use all three selected templates" },
        ],
      },
    });
    const systemPrompt = (await api.executionInput(sent.runId))
      .appendSystemPrompt;
    expect(systemPrompt).toContain("# Inline Templates");
    expect(systemPrompt).toContain(style.illustrationStyleId);
    expect(systemPrompt).toContain(
      `./${userPresentationTemplateDirectory(presentationId)}/SKILL.md`,
    );
    expect(systemPrompt).toContain(
      `./${userTemplateDirectory(customId)}/SKILL.md`,
    );
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 60_000);

  it("injects the pinned public source for a Document template", async () => {
    const { actor } = await entitledChatActor();
    const template: GenerationTemplateRequest = {
      type: "document",
      selection: { documentTemplateId: "document-template:simple-invoice" },
    };
    const sent = await sendChatRun(actor, {
      prompt: "Prepare my invoice",
      template,
    });
    const run = await api.executionInput(sent.runId);
    expect(run.appendSystemPrompt).toContain(
      "https://raw.githubusercontent.com/sparksuite/simple-html-invoice-template/7d74fe34c862b7712f1a23a3f12147a4a8bd53e1/invoice.html",
    );
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 60_000);

  it("preserves multiple Document references and their pinned sources in the run", async () => {
    const { actor } = await entitledChatActor();
    const references = [
      {
        id: "document-template:creative-brief",
        source:
          "rampstackco/claude-skills/482c9bf74697fc1e311bd4dca5ce301f046c4b76/skills/creative-brief/references/creative-brief-template.md",
      },
      {
        id: "document-template:fixed-price-contract",
        source:
          "Oak-Harbor-Kits/Contract-Templates/4e49c669fa1e856d583723f0a60175533645b680/Lump%20Sum%20Contract%20Template.docx",
      },
      {
        id: "document-template:design-services",
        source:
          "studionaeo/design-services-standard-agreement/df71218eb1d5c5a59efb1ceb80de56a9935d6420/%E5%8D%8F%E8%AE%AE/%E8%AE%BE%E8%AE%A1%E6%9C%8D%E5%8A%A1%E6%A0%87%E5%87%86%E5%8D%8F%E8%AE%AE%E4%B9%A6.md",
      },
      {
        id: "document-template:department-newsletter",
        source:
          "typst/templates/71b01c6b0a828649c7a0a38e8167cd82aab76efc/dashing-dept-news/template/main.typ",
        supportingSources: [
          "typst/templates/71b01c6b0a828649c7a0a38e8167cd82aab76efc/dashing-dept-news/lib.typ",
          "typst/templates/71b01c6b0a828649c7a0a38e8167cd82aab76efc/dashing-dept-news/typst.toml",
        ],
      },
      {
        id: "document-template:meeting-notes",
        source:
          "nexu-io/open-design/3fb620af423534643677c7c6fae76be088fa770a/design-templates/meeting-notes/example.html",
      },
      {
        id: "document-template:sidebar-report",
        source:
          "RelaxedJS/ReLaXed-examples/378a2d4f34ffe8ffd61e956e02a50b15564fc9f6/examples/report/report.pug",
        supportingSources: [
          "RelaxedJS/ReLaXed-examples/378a2d4f34ffe8ffd61e956e02a50b15564fc9f6/examples/report/report.scss",
          "RelaxedJS/ReLaXed-examples/378a2d4f34ffe8ffd61e956e02a50b15564fc9f6/examples/report/report.pdf",
        ],
      },
    ];
    const prompt = "Prepare these documents";
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "text", text: prompt },
        ...references.map(
          ({ id }): UserMessageInputDocument["parts"][number] => {
            return {
              type: "template",
              titleSnapshot: id,
              template: {
                type: "document",
                selection: { documentTemplateId: id },
              },
            };
          },
        ),
      ],
    };
    const sent = await sendChatRun(actor, { prompt, userMessage });
    const run = await api.executionInput(sent.runId);
    const systemPrompt = run.appendSystemPrompt;
    expect(systemPrompt).toBeDefined();
    if (!systemPrompt) {
      throw new Error("Expected document template guidance");
    }
    const documentSections = systemPrompt
      .split(/(?=^#)/m)
      .filter((section) => {
        return section.startsWith("## Template #");
      })
      .map((section) => {
        return section.trim();
      });
    expect(documentSections).toStrictEqual(
      references.map((reference, index) => {
        const item = DOCUMENT_TEMPLATE_ITEMS.find((candidate) => {
          return candidate.id === reference.id;
        });
        if (!item) {
          throw new Error(`Expected document template ${reference.id}`);
        }
        return [
          `## Template #${index + 1} (document)`,
          "",
          `Selected document template: ${item.title}`,
          `- Public upstream original (fixed commit/path): https://raw.githubusercontent.com/${reference.source}`,
          ...(reference.supportingSources
            ? [
                `- Supporting upstream files (same fixed commit): ${reference.supportingSources
                  .map((source) => {
                    return `https://raw.githubusercontent.com/${source}`;
                  })
                  .join(", ")}`,
              ]
            : []),
          `- Layout previews: ${item.previewPages.join(", ")}`,
          "- Read the complete upstream template, including its supporting files and referenced content, styles, fonts, and assets at their pinned versions. Preserve its content organization and visual design together: typography, color, columns, tables, charts, and callouts. Use the previews to check fidelity to the original.",
          "- Replace sample content, branding, and payment links with the user's facts; leave missing details as placeholders. Recalculate totals and keep dates, units, identifiers, and repeated values consistent.",
        ].join("\n");
      }),
    );
    const events = await chat.listThreadEvents(actor, sent.threadId);
    const launched = events.events.find((event) => {
      return event.eventType === "input.prompt" && event.runId === sent.runId;
    });
    if (launched?.eventType !== "input.prompt") {
      throw new Error("Expected the launched input prompt");
    }
    expect(
      launched.userMessage.parts.filter((part) => {
        return part.type === "template";
      }),
    ).toStrictEqual(
      userMessage.parts.filter((part) => {
        return part.type === "template";
      }),
    );
    await cancelAndCompleteChatRun(actor, sent.runId);
  }, 60_000);

  it("rejects unknown generation template selections", async () => {
    const { actor } = await entitledChatActor();
    const sinceSeqId = await threadEventCursor(context, actor);
    const template = PRESENTATION_TEMPLATE_PICKER_ITEMS[0];
    if (!template) {
      throw new Error("Expected a registered presentation runbook item");
    }

    const arms: readonly {
      readonly template: GenerationTemplateRequest;
      readonly message: string;
    }[] = [
      {
        template: {
          type: "presentation",
          selection: {
            templateId: "template:html-ppt-missing",
          },
        },
        message: "Unknown generation template",
      },
      {
        // A runbook with an unknown color system is still rejected by the
        // runbook flow.
        template: {
          type: "presentation",
          selection: {
            colorSystemId: "color-system:missing",
            templateId: template.templateId,
          },
        },
        message: "Unknown generation template color system",
      },
      {
        template: {
          type: "workflow",
          selection: { workflowTemplateId: "workflow-template:missing" },
        },
        message: "Unknown workflow template",
      },
      {
        template: {
          type: "website",
          selection: { websiteTemplateId: "website-template:missing" },
        },
        message: "Unknown website template",
      },
      {
        template: {
          type: "document",
          selection: { documentTemplateId: "document-template:missing" },
        },
        message: "Unknown document template",
      },
    ];
    for (const arm of arms) {
      const rejected = await chat.requestSendEvent(
        actor,
        {
          prompt: "make something from a bad template",
          userMessage: userMessageWithTemplate(
            "make something from a bad template",
            arm.template,
          ),
        },
        [400],
      );
      expectApiError(rejected.body);
      expect(rejected.body.error.message).toBe(arm.message);
    }

    const events = await chat.requestThreadEvents(actor, { sinceSeqId }, [200]);
    expect(events.status).toBe(200);
    if (events.status !== 200) {
      throw new Error("Expected chat thread events to load");
    }
    expect(events.body.events).toStrictEqual([]);
  }, 60_000);

  it("rejects an unknown thread before accessing attachment storage", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filename = "unknown-thread.txt";
    const exactKey = buildArtifactKeyV2(fileId, filename);
    let startedHeads = 0;
    context.mocks.s3.send.mockImplementation(
      (command: unknown): Promise<unknown> => {
        if (
          command instanceof HeadObjectCommand &&
          command.input.Key === exactKey
        ) {
          startedHeads += 1;
        }
        return Promise.resolve({ Contents: [] });
      },
    );

    const response = await chat.requestSendEvent(
      actor,
      {
        threadId: randomUUID(),
        prompt: "report the missing thread",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId,
              filenameSnapshot: filename,
              contentType: "text/plain",
            },
            { type: "text", text: "report the missing thread" },
          ],
        },
      },
      [404],
    );
    expectApiError(response.body);
    expect(response.body.error.message).toBe("Chat thread not found");
    expect(startedHeads).toBe(0);
  }, 30_000);

  it("refills attachment lookup slots while preserving order and concurrency four", async () => {
    const { actor } = await entitledChatActor();
    const files = Array.from({ length: 5 }, (_, index) => {
      return {
        id: randomUUID(),
        filename: `bounded-${index + 1}.txt`,
        contentType: `text/x-bounded-${index + 1}`,
        size: 100 + index,
      };
    });
    const objects = files.map((file) => {
      return {
        ...file,
        key: buildArtifactKeyV2(file.id, file.filename),
        prefix: buildArtifactPrefixV2(file.id),
      };
    });
    const objectsByPrefix = new Map(
      objects.map((object) => {
        return [object.prefix, object];
      }),
    );
    const objectsByKey = new Map(
      objects.map((object) => {
        return [object.key, object];
      }),
    );
    const firstWaveStarted = createDeferredPromise<void>(context.signal);
    const releaseFirstWave = createDeferredPromise<void>(context.signal);
    const releaseSecond = createDeferredPromise<void>(context.signal);
    const fifthStarted = createDeferredPromise<void>(context.signal);
    let matchingListRequests = 0;
    let startedHeads = 0;
    let activeHeads = 0;
    let peakActiveHeads = 0;
    context.mocks.s3.send.mockImplementation(
      async (command: unknown): Promise<unknown> => {
        if (command instanceof ListObjectsV2Command) {
          const prefix = command.input.Prefix;
          const object =
            typeof prefix === "string"
              ? objectsByPrefix.get(prefix)
              : undefined;
          if (!object) {
            return { Contents: [] };
          }
          matchingListRequests += 1;
          return {
            Contents: [
              {
                Key: object.key,
                Size: object.size,
                LastModified: new Date("2026-08-18T00:00:00.000Z"),
              },
            ],
          };
        }
        if (command instanceof HeadObjectCommand) {
          const key = command.input.Key;
          const object =
            typeof key === "string" ? objectsByKey.get(key) : undefined;
          if (!object) {
            return {};
          }
          startedHeads += 1;
          activeHeads += 1;
          peakActiveHeads = Math.max(peakActiveHeads, activeHeads);
          if (startedHeads === 4) {
            firstWaveStarted.resolve(undefined);
          }
          if (startedHeads === 5) {
            fifthStarted.resolve(undefined);
          }
          await (object === objects[1]
            ? releaseSecond.promise
            : releaseFirstWave.promise);
          activeHeads -= 1;
          return {
            ContentLength: object.size,
            ContentType: object.contentType,
            LastModified: new Date("2026-08-18T00:00:00.000Z"),
            Metadata: {
              "artifact-id": object.id,
              filename: encodeURIComponent(object.filename),
              "user-id": encodeURIComponent(actor.userId),
            },
          };
        }
        return {};
      },
    );

    const prompt = "read the bounded attachment set";
    const clientEventId = randomUUID();
    const send = chat.requestSendEvent(
      actor,
      {
        prompt,
        clientEventId,
        userMessage: {
          version: 1,
          parts: [
            ...files.map((file) => {
              return {
                type: "file" as const,
                fileId: file.id,
                filenameSnapshot: file.filename,
                contentType: file.contentType,
              };
            }),
            { type: "text", text: prompt },
          ],
        },
      },
      [201],
    );
    onTestFinished(async () => {
      if (!releaseSecond.settled()) {
        releaseSecond.resolve(undefined);
      }
      if (!releaseFirstWave.settled()) {
        releaseFirstWave.resolve(undefined);
      }
      await send;
    });

    await firstWaveStarted.promise;
    expect(startedHeads).toBe(4);
    expect(activeHeads).toBe(4);
    expect(peakActiveHeads).toBe(4);
    releaseSecond.resolve(undefined);
    await fifthStarted.promise;
    expect(activeHeads).toBe(4);
    releaseFirstWave.resolve(undefined);

    const sent = await send;
    if (sent.status !== 201) {
      throw new Error("Expected the bounded attachment send to be accepted");
    }
    expect(startedHeads).toBe(5);
    expect(peakActiveHeads).toBe(4);
    expect(matchingListRequests).toBe(0);

    const runId = await waitForLaunchedRunId(
      actor,
      sent.body.threadId,
      clientEventId,
    );
    const run = await api.readRun(actor, runId);
    const promptPositions = files.map((file) => {
      return run.prompt.indexOf(`[ID] ${file.id}`);
    });
    expect(
      promptPositions.every((position) => {
        return position >= 0;
      }),
    ).toBeTruthy();
    expect(promptPositions).toStrictEqual(
      [...promptPositions].sort((a, b) => {
        return a - b;
      }),
    );

    // An attachment is not a catalog artifact, so each one is read back at the
    // address the App resolves for it: bounded scheduling must leave every file
    // pointing at its own stored object rather than a neighbour's.
    for (const file of files) {
      const resolved = await chat.resolveWebFileUrl(actor, file.id);
      const objectName = buildArtifactKeyV2(file.id, file.filename).replace(
        /^artifacts\//u,
        "",
      );
      expect(resolved.publicUrl).toContain(objectName);
      expect(resolved.url).toContain(objectName);
    }
    await cancelAndCompleteChatRun(actor, runId);
  }, 60_000);

  it("falls back to v2 listing when the attachment filename hint is stale", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filenameSnapshot = "stale-extension.txt";
    const storedFilename = "current-extension.png";
    const exactKey = buildArtifactKeyV2(fileId, filenameSnapshot);
    const storedKey = buildArtifactKeyV2(fileId, storedFilename);
    const prefix = buildArtifactPrefixV2(fileId);
    const operations: string[] = [];
    context.mocks.s3.send.mockImplementation(
      (command: unknown): Promise<unknown> => {
        if (command instanceof HeadObjectCommand) {
          if (command.input.Key === exactKey) {
            operations.push("head:exact");
            const notFound = new Error("exact attachment key not found");
            notFound.name = "NotFound";
            return Promise.reject(notFound);
          }
          if (command.input.Key === storedKey) {
            operations.push("head:listed");
            return Promise.resolve({
              ContentLength: 42,
              ContentType: "image/png",
              LastModified: new Date("2026-08-24T00:00:00.000Z"),
              Metadata: {
                "artifact-id": fileId,
                filename: encodeURIComponent(storedFilename),
                "user-id": encodeURIComponent(actor.userId),
              },
            });
          }
          return Promise.resolve({});
        }
        if (
          command instanceof ListObjectsV2Command &&
          command.input.Prefix === prefix
        ) {
          operations.push("list:v2");
          return Promise.resolve({
            Contents: [
              {
                Key: storedKey,
                Size: 42,
                LastModified: new Date("2026-08-24T00:00:00.000Z"),
              },
            ],
          });
        }
        return Promise.resolve({ Contents: [] });
      },
    );

    const run = await sendChatRun(actor, {
      prompt: "read the stale filename attachment",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot,
            contentType: "image/png",
          },
          { type: "text", text: "read the stale filename attachment" },
        ],
      },
    });

    expect(operations).toStrictEqual(["head:exact", "list:v2", "head:listed"]);
    const created = await api.readRun(actor, run.runId);
    expect(created.prompt).toContain(`[Web file] ${filenameSnapshot}`);
  }, 60_000);

  it("uses the v2 listing size with one head of the attachment", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filename = "incomplete-head.txt";
    const key = buildArtifactKeyV2(fileId, filename);
    const prefix = buildArtifactPrefixV2(fileId);
    const operations: string[] = [];
    context.mocks.s3.send.mockImplementation(
      (command: unknown): Promise<unknown> => {
        if (command instanceof HeadObjectCommand && command.input.Key === key) {
          operations.push("head");
          return Promise.resolve({
            ContentType: "text/plain",
            LastModified: new Date("2026-08-24T00:00:00.000Z"),
            Metadata: {
              "artifact-id": fileId,
              filename: encodeURIComponent(filename),
              "user-id": encodeURIComponent(actor.userId),
            },
          });
        }
        if (
          command instanceof ListObjectsV2Command &&
          command.input.Prefix === prefix
        ) {
          operations.push("list:v2");
          return Promise.resolve({
            Contents: [
              {
                Key: key,
                Size: 73,
                LastModified: new Date("2026-08-24T00:00:00.000Z"),
              },
            ],
          });
        }
        return Promise.resolve({ Contents: [] });
      },
    );

    const run = await sendChatRun(actor, {
      prompt: "read the incomplete head attachment",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: filename,
            contentType: "text/plain",
          },
          { type: "text", text: "read the incomplete head attachment" },
        ],
      },
    });

    expect(operations).toStrictEqual(["head", "list:v2"]);
    // A size the exact head never returned is what the listing recovers, and an
    // attachment whose size stays unresolved blocks the send outright, so the
    // created run and its rendered file block are the observable result.
    const created = await api.readRun(actor, run.runId);
    expect(created.prompt).toContain(`[Web file] ${filename}`);
    const resolved = await chat.resolveWebFileUrl(actor, fileId);
    expect(resolved.publicUrl).toContain(key.replace(/^artifacts\//u, ""));
  }, 60_000);

  it("does not create a run when an attachment is missing", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filename = "missing.txt";
    const exactKey = buildArtifactKeyV2(fileId, filename);
    let exactHeadRequests = 0;
    context.mocks.s3.send.mockImplementation(
      (command: unknown): Promise<unknown> => {
        if (
          command instanceof HeadObjectCommand &&
          command.input.Key === exactKey
        ) {
          exactHeadRequests += 1;
          return Promise.resolve({
            ContentLength: 42,
            ContentType: "text/plain",
            LastModified: new Date("2026-08-24T00:00:00.000Z"),
            Metadata: {
              "artifact-id": fileId,
              filename: encodeURIComponent(filename),
              "user-id": encodeURIComponent(`${actor.userId}-other`),
            },
          });
        }
        return Promise.resolve({ Contents: [] });
      },
    );
    const model = await chat.getDefaultCreateThreadModel(actor);
    const prompt = "reject the missing attachment";
    const response = await requestSendEventRaw(actor, {
      model,
      prompt,
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: filename,
            contentType: "text/plain",
          },
          { type: "text", text: prompt },
        ],
      },
      hasTextContent: true,
    });

    expect(response).toStrictEqual({
      status: 500,
      body: { error: "Internal server error" },
    });
    expect(exactHeadRequests).toBe(1);
    const runs = await reads.requestListLogs(actor, { limit: 100 }, [200]);
    expect(
      runs.body.data.some((run) => {
        return run.prompt === prompt;
      }),
    ).toBeFalsy();
  }, 60_000);

  it("does not create a run when attachment storage fails", async () => {
    const { actor } = await entitledChatActor();
    const model = await chat.getDefaultCreateThreadModel(actor);
    context.mocks.s3.send.mockRejectedValue(
      new Error("object storage unavailable"),
    );
    const prompt = "reject the failed attachment lookup";
    const response = await requestSendEventRaw(actor, {
      model,
      prompt,
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId: randomUUID(),
            filenameSnapshot: "unavailable.txt",
            contentType: "text/plain",
          },
          { type: "text", text: prompt },
        ],
      },
      hasTextContent: true,
    });

    expect(response).toStrictEqual({
      status: 500,
      body: { error: "Internal server error" },
    });
    const runs = await reads.requestListLogs(actor, { limit: 100 }, [200]);
    expect(
      runs.body.data.some((run) => {
        return run.prompt === prompt;
      }),
    ).toBeFalsy();
  }, 60_000);

  it("does not create a run when attachment resolution is aborted", async () => {
    const { actor } = await entitledChatActor();
    const model = await chat.getDefaultCreateThreadModel(actor);
    const controller = new AbortController();
    const abortError = new Error(
      "client disconnected during attachment lookup",
    );
    abortError.name = "AbortError";
    context.mocks.s3.send.mockImplementation((command: unknown) => {
      if (command instanceof ListObjectsV2Command) {
        controller.abort(abortError);
      }
      return Promise.resolve({ Contents: [] });
    });
    const prompt = "abort the attachment lookup";
    const response = await requestSendEventRaw(
      actor,
      {
        model,
        prompt,
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId: randomUUID(),
              filenameSnapshot: "aborted.txt",
              contentType: "text/plain",
            },
            { type: "text", text: prompt },
          ],
        },
        hasTextContent: true,
      },
      controller.signal,
    );

    expect(controller.signal.aborted).toBeTruthy();
    expect(response).toStrictEqual({
      status: 500,
      body: { error: "Internal server error" },
    });
    const runs = await reads.requestListLogs(actor, { limit: 100 }, [200]);
    expect(
      runs.body.data.some((run) => {
        return run.prompt === prompt;
      }),
    ).toBeFalsy();
  }, 60_000);

  it("persists attachments and injects them into the run prompt", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filename = "diagram final 100%.png";
    chat.mockCompletedUploadObject(actor, fileId, filename, 42);

    const run = await sendChatRun(actor, {
      prompt: "read this file",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: filename,
            contentType: "image/png",
          },
          { type: "text", text: "read this file" },
        ],
      },
    });

    const created = await api.executionInput(run.runId);
    expect(created.prompt).toContain(`[Web file] ${filename} (image/png)`);
    expect(created.prompt).toContain(`[ID] ${fileId}`);
    expect(created.appendSystemPrompt).toContain("okou web download-file -h");
    expect(created.appendSystemPrompt).toContain("okou web upload-file -h");

    const messages = await waitForThreadMessages(
      actor,
      run.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return (
            message.eventType === "input.prompt" &&
            message.userMessage?.parts.some((part) => {
              return part.type === "file";
            }) === true
          );
        });
      },
    );
    const attachedMessage = userMessages(messages.events).find((message) => {
      return message.eventType === "input.prompt";
    });
    const attached = attachedMessage?.userMessage?.parts.find((part) => {
      return part.type === "file";
    });
    expect(attached).toMatchObject({
      type: "file",
      fileId,
      filenameSnapshot: filename,
      contentType: "image/png",
    });
    await cancelAndCompleteChatRun(actor, run.runId);
  }, 60_000);

  it("accepts repeated references to one uploaded file in the same input", async () => {
    const { actor } = await entitledChatActor();
    const filename = "repeated attachment.png";
    const fixture = installS3Fixture(context);
    const fileId = await uploadTemplateFile(
      context,
      actor,
      fixture,
      { filename, contentType: "image/png" },
      Buffer.alloc(42),
    );
    const originalSend = context.mocks.s3.send.getMockImplementation();
    if (!originalSend) {
      throw new Error("Expected the external object store");
    }
    let heads = 0;
    context.mocks.s3.send.mockImplementation(async (request: unknown) => {
      if (request instanceof HeadObjectCommand) {
        heads += 1;
      }
      return await originalSend(request);
    });
    const file = {
      type: "file" as const,
      fileId,
      filenameSnapshot: filename,
      contentType: "image/png",
    };
    const otherSnapshot = { ...file, contentType: "application/octet-stream" };
    const run = await sendChatRun(actor, {
      prompt: "compare both references",
      userMessage: {
        version: 1,
        parts: [
          file,
          { type: "text", text: "compare both references" },
          otherSnapshot,
          file,
        ],
      },
    });
    expect(heads).toBe(0);
    const messages = await waitForThreadMessages(
      actor,
      run.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return message.runId === run.runId;
        });
      },
    );
    const input = userMessages(messages.events).find((message) => {
      return message.runId === run.runId;
    });
    if (!input || input.eventType !== "input.prompt") {
      throw new Error("Expected the accepted repeated-file input");
    }
    expect(
      input.userMessage.parts.filter((part) => {
        return part.type === "file";
      }),
    ).toStrictEqual([file, otherSnapshot, file]);
    expect((await api.readRun(actor, run.runId)).prompt).toContain(filename);
    await cancelAndCompleteChatRun(actor, run.runId);

    const next = await sendChatRun(actor, {
      prompt: "resolve the object again in a new send",
      userMessage: { version: 1, parts: [file] },
    });
    expect(heads).toBe(0);
    expect((await api.readRun(actor, next.runId)).prompt).toContain(filename);
    await cancelAndCompleteChatRun(actor, next.runId);
  }, 60_000);

  it("projects one structured annotated file through its rendered derivative", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const annotatedFileId = randomUUID();
    const filename = "billing-page.png";
    chat.mockCompletedUploadObjects(actor, [
      { id: fileId, filename, size: 42 },
      { id: annotatedFileId, filename: "billing-page.annotated.png", size: 54 },
    ]);
    const filePart = {
      type: "file" as const,
      fileId,
      filenameSnapshot: filename,
      contentType: "image/png",
      annotatedFileId,
      annotations: {
        marks: [
          {
            id: "spacing-mark",
            ordinal: 1,
            shape: "box" as const,
            rect: { x: 0.1, y: 0.2, width: 0.3, height: 0.4 },
            ink: "#5E6AD2",
            note: "Tighten this spacing",
          },
        ],
      },
    };

    const run = await sendChatRun(actor, {
      prompt: "fix this",
      userMessage: {
        version: 1,
        parts: [filePart, { type: "text", text: "fix this" }],
      },
    });

    const created = await api.readRun(actor, run.runId);
    expect(created.prompt).toContain(
      `[Web file] billing-page.annotated.png (image/png)\n   [ID] ${annotatedFileId}`,
    );
    expect(created.prompt).toContain(
      `[Image annotations]\n${JSON.stringify(filePart)}`,
    );
    expect(created.prompt).not.toContain(
      `[Web file] ${filename} (image/png)\n   [ID] ${fileId}`,
    );

    const messages = await waitForThreadMessages(
      actor,
      run.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return (
            message.eventType === "input.prompt" &&
            message.userMessage.parts.some((part) => {
              return part.type === "file" && part.fileId === fileId;
            })
          );
        });
      },
    );
    const attached = userMessages(messages.events)
      .filter((message) => {
        return message.eventType === "input.prompt";
      })
      .flatMap((message) => {
        return message.eventType === "input.prompt"
          ? message.userMessage.parts
          : [];
      })
      .find((part) => {
        return part.type === "file";
      });
    expect(attached).toStrictEqual(filePart);
    await cancelAndCompleteChatRun(actor, run.runId);
  }, 60_000);

  it("keeps a legacy-layout attachment on the legacy CDN for a new send", async () => {
    const { actor } = await entitledChatActor();
    const fileId = randomUUID();
    const filename = "legacy-brand.txt";
    chat.mockCompletedUploadObject(actor, fileId, filename, 24);

    const run = await sendChatRun(actor, {
      prompt: "read the legacy attachment",
      userMessage: {
        version: 1,
        parts: [
          {
            type: "file",
            fileId,
            filenameSnapshot: filename,
            contentType: "text/plain",
          },
          { type: "text", text: "read the legacy attachment" },
        ],
      },
    });
    await flushWaitUntilForTest();

    const resolved = await chat.resolveWebFileUrl(actor, fileId);
    expect(resolved.publicUrl).toMatch(/^https:\/\/cdn\.vm7\.io\//);

    await cancelAndCompleteChatRun(actor, run.runId);
  }, 60_000);
});

describe("CHAT-02: queued attachments on auto-send", () => {
  it("preserves structured part order when a queued message is promoted", async () => {
    const { actor } = await entitledChatActor();

    const anchor = await sendChatRun(actor, {
      prompt: "anchor before the structured queue item",
    });
    const anchorExecution = await runExecution(anchor.runId);

    const fileId = randomUUID();
    const queuedId = randomUUID();
    const queuedPrompt =
      "queued structured text\n\n" +
      "The user quoted this part of your reply:\n\n" +
      "> Queued quote\n\nRevise after the anchor completes";
    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "file",
          fileId,
          filenameSnapshot: "ordered.txt",
          contentType: "text/plain",
        },
        { type: "text", text: "queued structured text" },
        {
          type: "feedback",
          quote: "Queued quote",
          note: [{ type: "text", text: "Revise after the anchor completes" }],
        },
      ],
    };
    chat.mockCompletedUploadObject(actor, fileId, "ordered.txt", 12);
    await chat.requestSendEvent(
      actor,
      {
        threadId: anchor.threadId,
        prompt: queuedPrompt,
        userMessage,
        clientEventId: queuedId,
      },
      [201],
    );

    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(anchor.runId, anchorExecution.sandboxHeaders);
    await flushWaitUntilForTest();
    const messages = await waitForThreadMessages(
      actor,
      anchor.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return (
            message.revokesEventId === queuedId && message.runId !== undefined
          );
        });
      },
    );
    const promoted = userMessages(messages.events).find(
      (message): message is PromptMessage => {
        return (
          message.eventType === "input.prompt" &&
          message.revokesEventId === queuedId
        );
      },
    );
    if (!promoted?.runId) {
      throw new Error("Expected the structured queued message to auto-send");
    }
    expect(promoted.userMessage).toStrictEqual({
      version: 1,
      parts: [
        ...userMessage.parts,
        presentationPreferenceContextPart({ format: null }),
        {
          type: "model",
          selectedModel: "claude-fable-5-1",
        },
      ],
    });

    const run = await api.readRun(actor, promoted.runId);
    expect(run.prompt).toBe(
      [
        `[Web file] ordered.txt (text/plain)\n   [ID] ${fileId}`,
        queuedPrompt,
      ].join("\n\n"),
    );
    await cancelAndCompleteChatRun(actor, promoted.runId);
  }, 90_000);

  it("carries queued attachments into the auto-sent follow-up run", async () => {
    const { actor } = await entitledChatActor();

    const anchor = await sendChatRun(actor, {
      prompt: "anchor before the queued attachment",
    });
    const anchorExecution = await runExecution(anchor.runId);

    const fileId = randomUUID();
    const secondFileId = randomUUID();
    const queuedId = randomUUID();
    chat.mockCompletedUploadObjects(actor, [
      { id: fileId, filename: "notes.txt", size: 12 },
      { id: secondFileId, filename: "details.json", size: 24 },
    ]);
    await chat.requestSendEvent(
      actor,
      {
        threadId: anchor.threadId,
        prompt: "queued with attachment",
        clientEventId: queuedId,
        realAgentInPreview: true,
        userMessage: {
          version: 1,
          parts: [
            {
              type: "file",
              fileId,
              filenameSnapshot: "notes.txt",
              contentType: "text/plain",
            },
            {
              type: "file",
              fileId: secondFileId,
              filenameSnapshot: "details.json",
              contentType: "application/json",
            },
            { type: "text", text: "queued with attachment" },
          ],
        },
      },
      [201],
    );
    // Completing the anchor run promotes the queued message into a fresh
    // run whose prompt carries the resolved attachment references.
    chatCallbacks.mockChatOutputEvents([]);
    await completeChatRunOk(anchor.runId, anchorExecution.sandboxHeaders);
    await flushWaitUntilForTest();
    const messages = await waitForThreadMessages(
      actor,
      anchor.threadId,
      (items) => {
        return userMessages(items).some((message) => {
          return (
            message.revokesEventId === queuedId && message.runId !== undefined
          );
        });
      },
    );
    const promoted = userMessages(messages.events).find(
      (message): message is PromptMessage => {
        return (
          message.eventType === "input.prompt" &&
          message.revokesEventId === queuedId
        );
      },
    );
    if (!promoted?.runId) {
      throw new Error("Expected the queued message to auto-send into a run");
    }
    expect(promoted.content).toBeNull();
    expect(chatEventDisplayText(promoted)).toBe("queued with attachment");
    expect(promoted.userMessage?.parts).toStrictEqual(
      expect.arrayContaining([
        {
          type: "file",
          fileId,
          filenameSnapshot: "notes.txt",
          contentType: "text/plain",
        },
        {
          type: "file",
          fileId: secondFileId,
          filenameSnapshot: "details.json",
          contentType: "application/json",
        },
      ]),
    );
    const original = userMessages(messages.events).find((message) => {
      return message.id === queuedId;
    });
    if (!original) {
      throw new Error("Expected the original queued message");
    }
    expect(original).toMatchObject({
      id: queuedId,
      content: null,
    });
    expect(chatEventDisplayText(original)).toBe("queued with attachment");
    expect(original.runId).toBeUndefined();

    const followUp = await api.readRun(actor, promoted.runId);
    expect(followUp.prompt).toContain("queued with attachment");
    expect(followUp.prompt).toContain("[Web file] notes.txt (text/plain)");
    expect(followUp.prompt).toContain(`[ID] ${fileId}`);
    expect(followUp.prompt).toContain(
      "[Web file] details.json (application/json)",
    );
    expect(followUp.prompt).toContain(`[ID] ${secondFileId}`);
    await cancelAndCompleteChatRun(actor, promoted.runId);
  }, 90_000);
});
