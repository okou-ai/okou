import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { randomUUID } from "node:crypto";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import type {
  ChatEvent,
  UserMessageInputPart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { findDocumentTemplateItem } from "@okouai/core/document-template-items";
import {
  findPresentationRunbookPackage,
  listImageStyles,
} from "@okouai/core/resource-registry";
import { findWebsiteTemplateItem } from "@okouai/core/website-template-items";
import { WORKFLOW_TEMPLATE_ITEMS } from "@okouai/core/workflow-template-items";
import { describe, expect, it, onTestFinished } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { settleIncludingAbort } from "../../utils";
import type { ApiTestUser } from "./helpers/api-bdd";
import { chatEventDisplayText } from "./helpers/chat-event";
import {
  createChatEventsFixture,
  eventBackedContents,
  userMessages,
  type PromptMessage,
} from "./helpers/chat-events-fixture";
import { setPaidToolDisabled } from "./helpers/paid-tools";
import {
  installS3Fixture,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const FABLE_MODEL = "claude-fable-5-1";
const PLAYFUL_LAUNCH_ID = "template:html-ppt-playful-launch";
const SCHOOLHOUSE_ID = "template:html-ppt-schoolhouse";
const TAPED_CONSULTING_ID = "template:html-ppt-taped-consulting";
const DOCUMENT_TEMPLATE_IDS = [
  "document-template:creative-brief",
  "document-template:fixed-price-contract",
  "document-template:design-services",
  "document-template:department-newsletter",
  "document-template:meeting-notes",
  "document-template:sidebar-report",
] as const;

function firstImageStyle() {
  const style = listImageStyles()[0];
  if (!style) {
    throw new Error("Expected at least one built-in illustration style");
  }
  return style;
}

function blackSlabsWebsiteTemplate() {
  const item = findWebsiteTemplateItem("website-template:black-slabs");
  if (!item) {
    throw new Error("Expected the Black Slabs website template");
  }
  return item;
}

function firstWorkflowTemplate() {
  const item = WORKFLOW_TEMPLATE_ITEMS[0];
  if (!item) {
    throw new Error("Expected at least one built-in workflow template");
  }
  return item;
}

function documentRawUrl(repo: string, ref: string, path: string): string {
  return `https://raw.githubusercontent.com/${repo}/${ref}/${path.split("/").map(encodeURIComponent).join("/")}`;
}

function findRunPromptEvent(
  events: readonly ChatEvent[],
  runId: string,
): PromptMessage {
  const event = events.find((candidate): candidate is PromptMessage => {
    return candidate.eventType === "input.prompt" && candidate.runId === runId;
  });
  if (!event) {
    throw new Error(`Expected stored input.prompt for run ${runId}`);
  }
  return event;
}

describe("CHAT-02: generation templates and attachments", () => {
  const context = testContext();
  const fixture = createChatEventsFixture(context);

  function createRunTracker(actor: ApiTestUser) {
    const activeRuns = new Map<string, string | undefined>();
    onTestFinished(async () => {
      if (activeRuns.size === 0) {
        return;
      }
      for (const [runId, sandboxToken] of activeRuns) {
        await settleIncludingAbort(async () => {
          await fixture.api.requestCancelRun(actor, runId, [200]);
        });
        if (sandboxToken) {
          await settleIncludingAbort(async () => {
            await fixture.failChatRun(
              runId,
              { authorization: `Bearer ${sandboxToken}` },
              "Run cancelled by test cleanup",
            );
          });
        }
      }
      await settleIncludingAbort(flushApiTasksForTest);
    });
    return {
      track(runId: string, sandboxToken?: string): void {
        activeRuns.set(runId, sandboxToken);
      },
      markDone(runId: string): void {
        activeRuns.delete(runId);
      },
    };
  }

  async function setupEntitledMemberWithStorage() {
    const entitled = await fixture.entitledNativeChatActor();
    const s3 = installS3Fixture(context);
    const tracker = createRunTracker(entitled.actor);
    return { ...entitled, s3, tracker };
  }

  it.each([
    {
      titleSnapshot: "In Motion",
      illustrationStyleId: "social-image:in-motion",
      size: "1280x720",
      additionalInfo:
        "Create an image. User-selected output size: 1280x720 px (YouTube thumbnail).",
      reference: "social-v1/in-motion/feed.webp",
    },
    {
      titleSnapshot: "Solar Veil",
      illustrationStyleId: "social-image:solar-veil:X:header",
      size: "1500x500",
      reference: "social-v1/solar-veil/header.webp",
    },
    {
      titleSnapshot: "Software · Folio",
      illustrationStyleId: "brand-guide:folio",
      size: "1500x500",
      additionalInfo:
        "Create an image. User-selected output size: 1500x500 px (X header).",
      reference: "brand-guides-v1/folio/6.webp",
    },
  ])(
    "uses the selected $titleSnapshot layout in the active image run when image categories are enabled",
    async ({
      titleSnapshot,
      illustrationStyleId,
      size,
      reference,
      additionalInfo,
    }) => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      await createAuthDeviceSupportApi(context).updateFeatureSwitches(actor, {
        [FeatureSwitchKey.ComposerImageCategories]: true,
      });
      const prompt = "Introduce the new collection.";
      const launched = await fixture.sendChatRun(actor, {
        prompt,
        userMessage: {
          version: 1,
          parts: [
            ...(additionalInfo
              ? [{ type: "additional_info" as const, text: additionalInfo }]
              : []),
            {
              type: "template",
              titleSnapshot,
              template: {
                type: "illustration",
                selection: {
                  illustrationStyleId,
                },
              },
            },
            { type: "text", text: prompt },
          ],
        },
      });
      const { execution } = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, execution.sandboxToken);
      expect(execution.prompt).toContain(prompt);
      expect(execution.prompt).toContain(size);
      expect(execution.prompt).toContain(reference);
      if (illustrationStyleId === "brand-guide:folio") {
        expect(execution.prompt).toContain(
          "Use the user-selected output size for all six images. If no size is specified, use 1600x900.",
        );
      }
    },
  );

  it(
    "chat-events-attachments-021 includes cover capture and publishing guidance for templates and revisions",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const website = blackSlabsWebsiteTemplate();

      const deckRun = await fixture.sendChatRun(actor, {
        prompt: "make a launch deck",
        template: {
          type: "presentation",
          selection: {
            templateId: PLAYFUL_LAUNCH_ID,
            colorSystemId: "color-system:carnival",
          },
        },
      });
      const deckExec = await fixture.runExecution(deckRun.runId);
      tracker.track(deckRun.runId, deckExec.execution.sandboxToken);

      const deckPrompt = deckExec.execution.prompt;
      expect(deckPrompt).toContain(
        "make a launch deck\n\n[Template #1: Playful Launch Presentation (presentation)]",
      );
      const deckSystem = deckExec.execution.appendSystemPrompt ?? "";
      const userInfoIdx = deckSystem.indexOf("# Current User Info");
      const integrationIdx = deckSystem.indexOf("# Current Integration");
      const imageModelIdx = deckSystem.indexOf("# Built-in image model");
      const restrictedIdx = deckSystem.indexOf("# Restricted Explicit Content");
      expect(userInfoIdx).toBeGreaterThanOrEqual(0);
      expect(integrationIdx).toBeGreaterThan(userInfoIdx);
      expect(imageModelIdx).toBeGreaterThan(integrationIdx);
      expect(restrictedIdx).toBeGreaterThan(imageModelIdx);
      expect(deckSystem.trimEnd().endsWith("alternative.")).toBeTruthy();
      expect(deckSystem).not.toContain("# Inline Templates");
      expect(deckSystem).toContain("okou host screenshot");
      expect(deckSystem).toContain("--preview");
      expect(deckPrompt).toContain("# Inline Templates");
      expect(deckPrompt).toContain(
        `Selected presentation template: Playful Launch Presentation (${PLAYFUL_LAUNCH_ID})`,
      );
      expect(deckPrompt).toContain(
        "okou resource pull template:html-ppt-playful-launch-runbook",
      );
      expect(deckPrompt).toContain("Color system token: carnival");
      expect(deckPrompt).toContain(
        "./generated/resources/playful-launch/SKILL.md",
      );
      expect(deckPrompt).toContain(
        "Keep all slides and visible content in index.html",
      );
      expect(deckPrompt).toContain("--artifact-kind presentation-html");

      await fixture.completeChatRunOk(deckRun.runId, deckExec.sandboxHeaders);
      tracker.markDone(deckRun.runId);

      const revisionRun = await fixture.sendChatRun(actor, {
        threadId: deckRun.threadId,
        prompt: "tighten slide 3 copy",
      });
      const revisionExec = await fixture.runExecution(revisionRun.runId);
      tracker.track(revisionRun.runId, revisionExec.execution.sandboxToken);

      const revisionSystem = revisionExec.execution.appendSystemPrompt ?? "";
      expect(revisionSystem).not.toContain("# Inline Templates");
      expect(revisionSystem).toContain("okou host screenshot");
      expect(revisionSystem).toContain("previewImageUrl");

      const siteRun = await fixture.sendChatRun(actor, {
        prompt: "make a campaign landing page",
        template: {
          type: "website",
          selection: { websiteTemplateId: website.id },
        },
      });
      const siteExec = await fixture.runExecution(siteRun.runId);
      tracker.track(siteRun.runId, siteExec.execution.sandboxToken);

      const siteSystem = siteExec.execution.appendSystemPrompt ?? "";
      const sitePrompt = siteExec.execution.prompt;
      expect(siteSystem).toContain("okou host screenshot");
      expect(siteSystem).toContain("--preview");
      expect(siteSystem).not.toContain("# Inline Templates");
      expect(sitePrompt).toContain("# Inline Templates");
      expect(sitePrompt).toContain(
        `Template: ${website.title} (${website.id})`,
      );
      expect(sitePrompt).toContain(
        "okou resource pull template:black-slabs --dir ./generated/resources",
      );
      expect(sitePrompt).toContain("Image workflow:");
      expect(sitePrompt).toContain("okou generate image-batch start");
      expect(sitePrompt).toContain("okou generate image-batch wait");
    },
  );

  it(
    "chat-events-attachments-041 preserves structured part order when a queued message is promoted",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const fileId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "ordered.txt", contentType: "text/plain" },
        Buffer.from("ordered content"),
      );

      const anchor = await fixture.sendChatRun(actor, {
        prompt: "Anchor run",
      });
      const anchorExec = await fixture.runExecution(anchor.runId);
      tracker.track(anchor.runId, anchorExec.execution.sandboxToken);

      const queuedParts: readonly UserMessageInputPart[] = [
        {
          type: "file",
          fileId,
          filenameSnapshot: "ordered.txt",
          contentType: "text/plain",
        },
        { type: "text", text: "Queued follow-up text" },
        {
          type: "feedback",
          quote: "Prior reply line",
          note: [{ type: "text", text: "Tighten the wording" }],
        },
      ];
      const queuedEventId = randomUUID();
      await fixture.chat.requestSendEvent(
        actor,
        {
          threadId: anchor.threadId,
          clientEventId: queuedEventId,
          prompt: "Queued follow-up text",
          hasTextContent: true,
          userMessage: { version: 1, parts: [...queuedParts] },
        },
        [201],
      );

      await fixture.completeChatRunOk(anchor.runId, anchorExec.sandboxHeaders);
      tracker.markDone(anchor.runId);

      const page = await fixture.waitForThreadMessages(
        actor,
        anchor.threadId,
        (items) => {
          return userMessages(items).some((message) => {
            return (
              message.eventType === "input.prompt" &&
              message.revokesEventId === queuedEventId &&
              message.runId !== undefined
            );
          });
        },
      );
      const promoted = userMessages(page.events).find(
        (message): message is PromptMessage => {
          return (
            message.eventType === "input.prompt" &&
            message.revokesEventId === queuedEventId &&
            message.runId !== undefined
          );
        },
      );
      if (!promoted?.runId) {
        throw new Error("Expected promoted queued input with runId");
      }

      const promotedExec = await fixture.runExecution(promoted.runId);
      tracker.track(promoted.runId, promotedExec.execution.sandboxToken);

      expect(promoted.userMessage.parts).toStrictEqual([
        ...queuedParts,
        presentationPreferenceContextPart({ format: null }),
        { type: "model", selectedModel: FABLE_MODEL },
      ]);
      expect(promotedExec.execution.prompt).toBe(
        [
          `[Web file] ordered.txt (text/plain)\n   [ID] ${fileId}`,
          "Queued follow-up text",
          "The user quoted this part of your reply:\n\n> Prior reply line\n\nTighten the wording",
        ].join("\n\n"),
      );
    },
  );

  it(
    "chat-events-attachments-042 carries queued attachments into the auto-sent follow-up run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const notesId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "notes.txt", contentType: "text/plain" },
        Buffer.from("release notes"),
      );
      const detailsId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "details.json", contentType: "application/json" },
        Buffer.from('{"ready":true}'),
      );

      const anchor = await fixture.sendChatRun(actor, {
        prompt: "Anchor task",
      });
      const anchorExec = await fixture.runExecution(anchor.runId);
      tracker.track(anchor.runId, anchorExec.execution.sandboxToken);

      const fileParts: readonly UserMessageInputPart[] = [
        {
          type: "file",
          fileId: notesId,
          filenameSnapshot: "notes.txt",
          contentType: "text/plain",
        },
        {
          type: "file",
          fileId: detailsId,
          filenameSnapshot: "details.json",
          contentType: "application/json",
        },
      ];
      const queuedEventId = randomUUID();
      await fixture.chat.requestSendEvent(
        actor,
        {
          threadId: anchor.threadId,
          clientEventId: queuedEventId,
          prompt: "queued with attachment",
          hasTextContent: true,
          userMessage: {
            version: 1,
            parts: [
              ...fileParts,
              { type: "text", text: "queued with attachment" },
            ],
          },
        },
        [201],
      );

      await fixture.completeChatRunOk(anchor.runId, anchorExec.sandboxHeaders);
      tracker.markDone(anchor.runId);

      const page = await fixture.waitForThreadMessages(
        actor,
        anchor.threadId,
        (items) => {
          return userMessages(items).some((message) => {
            return (
              message.eventType === "input.prompt" &&
              message.revokesEventId === queuedEventId &&
              message.runId !== undefined
            );
          });
        },
      );
      const originalQueued = page.events.find(
        (event): event is PromptMessage => {
          return (
            event.eventType === "input.prompt" && event.id === queuedEventId
          );
        },
      );
      const promoted = page.events.find((event): event is PromptMessage => {
        return (
          event.eventType === "input.prompt" &&
          event.revokesEventId === queuedEventId &&
          event.runId !== undefined
        );
      });
      if (!originalQueued || !promoted?.runId) {
        throw new Error("Expected original queued and promoted prompt events");
      }

      const promotedExec = await fixture.runExecution(promoted.runId);
      tracker.track(promoted.runId, promotedExec.execution.sandboxToken);

      expect(originalQueued.id).toBe(queuedEventId);
      expect(originalQueued.content).toBeNull();
      expect(originalQueued.runId).toBeUndefined();
      expect(chatEventDisplayText(originalQueued)).toBe(
        "queued with attachment",
      );

      expect(promoted.content).toBeNull();
      expect(chatEventDisplayText(promoted)).toBe("queued with attachment");
      expect(promoted.userMessage.parts).toContainEqual(fileParts[0]);
      expect(promoted.userMessage.parts).toContainEqual(fileParts[1]);

      expect(promotedExec.execution.prompt).toContain("queued with attachment");
      expect(promotedExec.execution.prompt).toContain(
        `[Web file] notes.txt (text/plain)\n   [ID] ${notesId}`,
      );
      expect(promotedExec.execution.prompt).toContain(
        `[Web file] details.json (application/json)\n   [ID] ${detailsId}`,
      );
    },
  );

  it(
    "chat-events-attachments-001 uses the userMessage document for the runtime prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const style = firstImageStyle();
      const fileId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "brief.pdf", contentType: "application/pdf" },
        Buffer.from("%PDF-1.4"),
      );
      const roadmap = await fixture.chat.createThread(actor, {
        title: "Roadmap",
      });

      const submittedParts: readonly UserMessageInputPart[] = [
        {
          type: "template",
          titleSnapshot: style.name,
          template: {
            type: "illustration",
            selection: { illustrationStyleId: style.id },
          },
        },
        {
          type: "file",
          fileId,
          filenameSnapshot: "brief.pdf",
          contentType: "application/pdf",
        },
        { type: "text", text: "Check " },
        {
          type: "chat_thread",
          threadId: roadmap.id,
          titleSnapshot: "Roadmap",
        },
        {
          type: "feedback",
          quote: "Draft opening line",
          note: [
            { type: "text", text: "Align with " },
            {
              type: "chat_thread",
              threadId: roadmap.id,
              titleSnapshot: "Roadmap",
            },
          ],
          source: { type: "mail", id: "draft-001", status: "draft" },
        },
        {
          type: "feedback",
          quote: "Draft closing line",
          note: [{ type: "text", text: "Shorten closing" }],
          source: { type: "mail", id: "draft-001", status: "draft" },
        },
        {
          type: "source",
          kind: "slack",
          href: "https://workspace.slack.com/archives/C123/p1",
        },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Check Roadmap",
        userMessage: { version: 1, parts: [...submittedParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toContain(
        [
          `[Template #1: ${style.name} (illustration)]`,
          `[Web file] brief.pdf (application/pdf)\n   [ID] ${fileId}`,
          `Check [Roadmap](/chats/${roadmap.id})`,
          [
            "The user quoted 2 parts of an email draft (mail draft ID: draft-001):",
            `> Draft opening line\n\nAlign with [Roadmap](/chats/${roadmap.id})`,
            "---",
            "> Draft closing line\n\nShorten closing",
          ].join("\n\n"),
        ].join("\n\n"),
      );
      expect(exec.execution.prompt).toContain("# Inline Templates");
      expect(exec.execution.prompt).toContain(style.id);
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "# Inline Templates",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.content).toBeNull();
      expect(stored.userMessage.parts).toStrictEqual([
        ...submittedParts,
        presentationPreferenceContextPart({ format: null }),
        { type: "model", selectedModel: FABLE_MODEL },
      ]);
    },
  );

  it(
    "chat-events-attachments-002 lists the chat threads the message links",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const title = 'Q3 "launch" plan';
      const linked = await fixture.chat.createThread(actor, { title });

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Reference linked chat",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Coordinate with " },
            {
              type: "chat_thread",
              threadId: linked.id,
              titleSnapshot: title,
            },
            {
              type: "feedback",
              quote: "Milestone dates",
              note: [
                { type: "text", text: "Double-check against " },
                {
                  type: "chat_thread",
                  threadId: linked.id,
                  titleSnapshot: title,
                },
              ],
            },
          ],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      const runPrompt = exec.execution.prompt;
      const expectedLine = `- Chat thread ${JSON.stringify(title)}: CHAT_THREAD_ID=${linked.id}`;
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "# Referenced conversations",
      );
      expect(runPrompt).toContain("# Referenced conversations");
      expect(runPrompt.split(expectedLine)).toHaveLength(2);
      expect(runPrompt).toContain(
        "Work sent to another chat with `okou chat send` runs independently and does not report back here. Use an authorized chat-run-finished Workflow automation when completion notifications are needed.",
      );
    },
  );

  it(
    "chat-events-attachments-003 projects referenced passages without requiring every feedback note",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const feedbackParts: readonly UserMessageInputPart[] = [
        {
          type: "feedback",
          quote: "Assign rollout lead",
          note: [{ type: "text", text: "Clarify the owner" }],
        },
        {
          type: "feedback",
          quote: "Confirm target date",
          note: [],
        },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Clarify the owner",
        userMessage: { version: 1, parts: [...feedbackParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toBe(
        [
          "The user quoted 2 parts of your reply:",
          "> Assign rollout lead\n\nClarify the owner",
          "---",
          "> Confirm target date",
        ].join("\n\n"),
      );
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "# Referenced conversations",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(feedbackParts[0]);
      expect(stored.userMessage.parts).toContainEqual(feedbackParts[1]);
    },
  );

  it(
    "chat-events-attachments-004 attributes artifact quotes to stored snapshots without granting file access",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const otherUser = fixture.bdd.user();
      const otherFileId = await uploadTemplateFile(
        context,
        otherUser,
        s3,
        { filename: "current-name.md", contentType: "text/markdown" },
        Buffer.from("# Private file"),
      );

      await fixture.chat.requestWebFileUrl(actor, otherFileId, [404]);

      const artifactId = `art_${randomUUID()}`;
      const feedbackParts: readonly UserMessageInputPart[] = [
        {
          type: "feedback",
          quote: "Line one\nLine two",
          note: [{ type: "text", text: "Keep both lines" }],
          source: {
            type: "artifact",
            fileId: otherFileId,
            filenameSnapshot: "quoted-name.md",
            artifactId,
          },
        },
        {
          type: "feedback",
          quote: "Second section",
          note: [{ type: "text", text: "Summarize this" }],
          source: {
            type: "artifact",
            fileId: otherFileId,
            filenameSnapshot: "quoted-name.md",
            artifactId,
          },
        },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Review quoted artifact",
        userMessage: { version: 1, parts: [...feedbackParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toBe(
        [
          `The user quoted 2 parts of a file "quoted-name.md" (file ID: ${otherFileId}):`,
          "> Line one\n> Line two\n\nKeep both lines",
          "---",
          "> Second section\n\nSummarize this",
        ].join("\n\n"),
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(feedbackParts[0]);
      expect(stored.userMessage.parts).toContainEqual(feedbackParts[1]);

      await fixture.chat.requestWebFileUrl(actor, otherFileId, [404]);
    },
  );

  it(
    "chat-events-attachments-008 keeps artifact, mail and source-less quotes in order",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const artifactFileId = randomUUID();
      const launched = await fixture.sendChatRun(actor, {
        prompt: "Compare quotes",
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "Artifact line",
              note: [{ type: "text", text: "Check artifact" }],
              source: {
                type: "artifact",
                fileId: artifactFileId,
                filenameSnapshot: "brief.md",
              },
            },
            {
              type: "feedback",
              quote: "Sent email line",
              note: [{ type: "text", text: "Check mail" }],
              source: {
                type: "mail",
                id: "mail-100",
                status: "sent",
                sentId: "provider-sent-99",
              },
            },
            {
              type: "feedback",
              quote: "Reply line",
              note: [{ type: "text", text: "Check reply" }],
            },
          ],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toBe(
        [
          "The user quoted 3 selected passages:",
          `Source: a file "brief.md" (file ID: ${artifactFileId})\n\n> Artifact line\n\nCheck artifact`,
          "---",
          "Source: a sent email (mail ID: mail-100, sent ID: provider-sent-99)\n\n> Sent email line\n\nCheck mail",
          "---",
          "> Reply line\n\nCheck reply",
        ].join("\n\n"),
      );
    },
  );

  it("forks through the selected output even when the source run has later messages", async () => {
    const { actor, tracker } = await setupEntitledMemberWithStorage();
    const source = await fixture.sendChatRun(actor, {
      prompt: "Draft the initial schedule",
    });
    const original = await fixture.runExecution(source.runId);
    tracker.track(source.runId, original.execution.sandboxToken);
    fixture.chatCallbacks.mockChatOutputEvents([
      {
        eventType: "assistant",
        sequenceNumber: 1,
        eventData: {
          message: {
            content: [{ type: "text", text: "Initial Wednesday deadline" }],
          },
        },
      },
      {
        eventType: "assistant",
        sequenceNumber: 2,
        eventData: {
          message: {
            content: [{ type: "text", text: "Later Friday revision" }],
          },
        },
      },
    ]);
    await fixture.completeChatRunOk(source.runId, original.sandboxHeaders);
    const history = await fixture.chat.listThreadEvents(actor, source.threadId);
    const replies = eventBackedContents(history.events, source.runId);
    expect(
      replies.map((event) => {
        return event.content;
      }),
    ).toStrictEqual(["Initial Wednesday deadline", "Later Friday revision"]);
    const reply = replies[0];
    if (!reply) {
      throw new Error("Missing first reply");
    }
    await fixture.chat.requestSendEvent(
      actor,
      {
        prompt: "Invalid fork",
        sourceRunId: source.runId,
        sourceEventId: source.runId,
      },
      [400],
    );
    const fork = await fixture.chat.sendAndLaunch(actor, {
      prompt: "Plan the milestones",
      sourceRunId: source.runId,
      sourceEventId: reply.id,
    });
    const launched = await fixture.runExecution(fork.runId);
    tracker.track(fork.runId, launched.execution.sandboxToken);
    expect(launched.execution.prompt).toContain("Draft the initial schedule");
    expect(launched.execution.prompt).toContain("Initial Wednesday deadline");
    expect(launched.execution.prompt).not.toContain("Later Friday revision");
    const { events } = await fixture.chat.listThreadEvents(
      actor,
      fork.threadId,
    );
    expect(
      findRunPromptEvent(events, fork.runId).userMessage.parts,
    ).toContainEqual(
      expect.objectContaining({
        type: "chat_fork",
        threadId: source.threadId,
        runId: source.runId,
        eventId: reply.id,
      }),
    );
  });

  it(
    "chat-events-attachments-009 projects forwarded passages from the authoritative source title",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const source = await fixture.sendChatRun(actor, {
        prompt: "Draft the source launch plan",
      });
      const sourceExec = await fixture.runExecution(source.runId);
      tracker.track(source.runId, sourceExec.execution.sandboxToken);

      await fixture.chat.renameThread(
        actor,
        source.threadId,
        "Source launch plan",
      );
      const targetThread = await fixture.chat.createThread(actor, {
        title: "Target chat",
      });

      const forwarded = await fixture.chat.sendAndLaunch(actor, {
        threadId: targetThread.id,
        prompt: "Ship milestone 2",
        sourceRunId: source.runId,
        hasTextContent: true,
        userMessage: {
          version: 1,
          parts: [
            {
              type: "feedback",
              quote: "Ship milestone 2 on Friday",
              note: [{ type: "text", text: "Turn this into tasks" }],
            },
          ],
        },
      });
      expect(forwarded.threadId).toBe(targetThread.id);

      const forwardedExec = await fixture.runExecution(forwarded.runId);
      tracker.track(forwarded.runId, forwardedExec.execution.sandboxToken);

      expect(forwardedExec.execution.prompt).toContain(
        'The user forwarded this from the chat "Source launch plan":\n\n> Ship milestone 2 on Friday\n\nTurn this into tasks',
      );
      expect(forwardedExec.execution.prompt).toContain("# This Run's Trigger");
      expect(forwardedExec.execution.appendSystemPrompt ?? "").not.toContain(
        "# This Run's Trigger",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        targetThread.id,
      );
      const stored = findRunPromptEvent(events, forwarded.runId);
      expect(stored.userMessage.parts).toContainEqual({
        type: "chat_thread",
        runId: source.runId,
        threadId: source.threadId,
        titleSnapshot: "Source launch plan",
      });
    },
  );

  it(
    "chat-events-attachments-011 projects multiple inline templates into one ordered prompt and one shared context",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const style = firstImageStyle();
      const workflow = firstWorkflowTemplate();

      const submittedParts: readonly UserMessageInputPart[] = [
        { type: "text", text: "Use " },
        {
          type: "template",
          titleSnapshot: style.name,
          template: {
            type: "illustration",
            selection: { illustrationStyleId: style.id },
          },
        },
        { type: "text", text: " for the dog, then " },
        {
          type: "template",
          titleSnapshot: workflow.title,
          template: {
            type: "workflow",
            selection: { workflowTemplateId: workflow.id },
          },
        },
        { type: "text", text: " for the follow-up" },
        {
          type: "feedback",
          quote: "Previous slide copy",
          note: [
            { type: "text", text: "Restyle with " },
            {
              type: "template",
              titleSnapshot: style.name,
              template: {
                type: "illustration",
                selection: { illustrationStyleId: style.id },
              },
            },
            { type: "text", text: " and " },
            {
              type: "template",
              titleSnapshot: "Taped Consulting",
              template: {
                type: "presentation",
                selection: { templateId: TAPED_CONSULTING_ID },
              },
            },
          ],
        },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Use templates in order",
        userMessage: { version: 1, parts: [...submittedParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toContain(
        `Use [Template #1: ${style.name} (illustration)] for the dog, then [Template #2: ${workflow.title} (workflow)] for the follow-up`,
      );
      expect(exec.execution.prompt).toContain(
        `Restyle with [Template #3: ${style.name} (illustration)] and [Template #4: Taped Consulting Presentation (presentation)]`,
      );

      const runPrompt = exec.execution.prompt;
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "# Inline Templates",
      );
      expect(runPrompt.split("# Inline Templates")).toHaveLength(2);
      expect(runPrompt).toContain("## Template #1 (illustration)");
      expect(runPrompt).toContain("## Template #2 (workflow)");
      expect(runPrompt).toContain("## Template #3 (illustration)");
      expect(runPrompt).toContain("## Template #4 (presentation)");
      expect(runPrompt).toContain(
        `Selected presentation template: Taped Consulting Presentation (${TAPED_CONSULTING_ID})`,
      );
      expect(runPrompt).toContain(style.id);
      expect(runPrompt).toContain(workflow.id);

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.content).toBeNull();
      expect(stored.userMessage.parts).toStrictEqual([
        ...submittedParts,
        presentationPreferenceContextPart({ format: null }),
        { type: "model", selectedModel: FABLE_MODEL },
      ]);
    },
  );

  it(
    "chat-events-attachments-012 routes an attached presentation to its undefined format package and preserves the selection",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const templatePart: UserMessageInputPart = {
        type: "template",
        titleSnapshot: "Schoolhouse Presentation",
        template: {
          type: "presentation",
          selection: {
            templateId: SCHOOLHOUSE_ID,
            colorSystemId: "color-system:bauhaus-primary",
          },
        },
      };

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Build a classroom overview",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Build a classroom overview" },
            templatePart,
          ],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      const runPrompt = exec.execution.prompt;
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "okou resource pull template:html-ppt-schoolhouse-runbook",
      );
      expect(runPrompt).toContain(
        "okou resource pull template:html-ppt-schoolhouse-runbook",
      );
      expect(runPrompt).toContain("Package output format: HTML");
      expect(runPrompt).toContain("./generated/resources/schoolhouse/SKILL.md");
      expect(runPrompt).toContain(
        "The message wins over the selected format preference.",
      );
      expect(runPrompt).toContain(
        "Keep all slides and visible content in index.html",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(templatePart);
    },
  );

  it(
    "chat-events-attachments-014 routes an attached presentation to its pptx format package and preserves the selection",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const templatePart: UserMessageInputPart = {
        type: "template",
        titleSnapshot: "Schoolhouse Presentation",
        template: {
          type: "presentation",
          selection: {
            templateId: SCHOOLHOUSE_ID,
            outputFormat: "pptx",
          },
        },
      };

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Build an editable classroom deck",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Build an editable classroom deck" },
            templatePart,
          ],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      const runPrompt = exec.execution.prompt;
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "okou resource pull template:pptx-schoolhouse-runbook",
      );
      expect(runPrompt).toContain(
        "okou resource pull template:pptx-schoolhouse-runbook",
      );
      expect(runPrompt).toContain("Package output format: PPTX");
      expect(runPrompt).toContain(
        "./generated/resources/pptx/schoolhouse-native/SKILL.md",
      );
      expect(runPrompt).toContain(
        "The message wins over the selected format preference.",
      );
      expect(runPrompt).toContain("Author an editable native PPTX");

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(templatePart);
    },
  );

  it(
    "chat-events-attachments-016 preserves the attachment userMessage order in the runtime prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const fileId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "api-input.txt", contentType: "text/plain" },
        Buffer.from("plain text body"),
      );
      const submittedParts: readonly UserMessageInputPart[] = [
        {
          type: "file",
          fileId,
          filenameSnapshot: "api-input.txt",
          contentType: "text/plain",
        },
        { type: "text", text: "plain API attachment" },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "plain API attachment",
        userMessage: { version: 1, parts: [...submittedParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toBe(
        `[Web file] api-input.txt (text/plain)\n   [ID] ${fileId}\n\nplain API attachment`,
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.content).toBeNull();
      expect(stored.userMessage.parts).toStrictEqual([
        ...submittedParts,
        presentationPreferenceContextPart({ format: null }),
        { type: "model", selectedModel: FABLE_MODEL },
      ]);
      expect(chatEventDisplayText(stored)).toBe("plain API attachment");
    },
  );

  it(
    "chat-events-attachments-018 preserves client-authored additional info in the agent prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const additionalInfo = "Create a presentation.\nNumber of slides: 10.";
      const submittedParts: readonly UserMessageInputPart[] = [
        { type: "additional_info", text: additionalInfo },
        { type: "text", text: "Our launch brief" },
      ];

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Our launch brief",
        userMessage: { version: 1, parts: [...submittedParts] },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toBe(
        `${additionalInfo}\n\nOur launch brief`,
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(submittedParts[0]);
      expect(stored.userMessage.parts).toContainEqual(submittedParts[1]);
      expect(chatEventDisplayText(stored)).toBe("Our launch brief");
    },
  );

  it(
    "chat-events-attachments-022 keeps selected templates usable without recommending disabled managed image generation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const website = blackSlabsWebsiteTemplate();
      const style = firstImageStyle();
      await setPaidToolDisabled(context, actor, "image-generation", true);

      const [deckRun, siteRun, styleRun] = await Promise.all([
        fixture.sendChatRun(actor, {
          prompt: "build deck",
          template: {
            type: "presentation",
            selection: { templateId: PLAYFUL_LAUNCH_ID },
          },
        }),
        fixture.sendChatRun(actor, {
          prompt: "build website",
          template: {
            type: "website",
            selection: { websiteTemplateId: website.id },
          },
        }),
        fixture.sendChatRun(actor, {
          prompt: "draw icon",
          template: {
            type: "illustration",
            selection: { illustrationStyleId: style.id },
          },
        }),
      ]);

      const [deckExec, siteExec, styleExec] = await Promise.all([
        fixture.runExecution(deckRun.runId),
        fixture.runExecution(siteRun.runId),
        fixture.runExecution(styleRun.runId),
      ]);
      tracker.track(deckRun.runId, deckExec.execution.sandboxToken);
      tracker.track(siteRun.runId, siteExec.execution.sandboxToken);
      tracker.track(styleRun.runId, styleExec.execution.sandboxToken);

      for (const exec of [deckExec, siteExec, styleExec]) {
        const systemPrompt = exec.execution.appendSystemPrompt ?? "";
        const runPrompt = exec.execution.prompt;
        expect(runPrompt).toContain("# Inline Templates");
        expect(systemPrompt).not.toContain("# Inline Templates");
        expect(systemPrompt).toContain("okou connector search");
        expect(runPrompt).not.toContain("okou generate image-batch");
        expect(systemPrompt).not.toContain("okou generate image-batch");
        expect(runPrompt).not.toContain("--provider built-in");
        expect(systemPrompt).not.toContain("--provider built-in");
        expect(systemPrompt).not.toContain("# Built-in image model");
      }

      const stylePrompt = styleExec.execution.prompt;
      expect(stylePrompt).toContain(`Style: ${style.name} (${style.id})`);
      expect(stylePrompt).toContain(`Style description: ${style.description}`);
      expect(style.description.trim().length).toBeGreaterThan(0);
    },
  );

  it(
    "chat-events-attachments-024 is one-shot: a follow-up without re-attaching the style gets no template context",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const style = firstImageStyle();
      const website = blackSlabsWebsiteTemplate();

      const firstRun = await fixture.sendChatRun(actor, {
        prompt: "draw a fox",
        template: {
          type: "illustration",
          selection: { illustrationStyleId: style.id },
        },
      });
      const firstExec = await fixture.runExecution(firstRun.runId);
      tracker.track(firstRun.runId, firstExec.execution.sandboxToken);

      const firstSystem = firstExec.execution.appendSystemPrompt ?? "";
      const firstPrompt = firstExec.execution.prompt;
      expect(firstSystem).not.toContain("# Inline Templates");
      expect(firstPrompt).toContain("# Inline Templates");
      expect(firstPrompt).toContain(
        `okou generate image --provider built-in --style ${style.id} --prompt "<user request>" --compile --style-source r2`,
      );
      expect(firstPrompt).toContain("Follow the returned packet completely");
      expect(firstPrompt).toContain("do not fall back to GitHub");
      expect(firstPrompt).toContain("--compiled-prompt");
      expect(firstPrompt).toContain(style.id);

      await fixture.completeChatRunOk(firstRun.runId, firstExec.sandboxHeaders);
      tracker.markDone(firstRun.runId);

      const followUpRun = await fixture.sendChatRun(actor, {
        threadId: firstRun.threadId,
        prompt: "another one",
      });
      const followUpExec = await fixture.runExecution(followUpRun.runId);
      tracker.track(followUpRun.runId, followUpExec.execution.sandboxToken);

      const followUpSystem = followUpExec.execution.appendSystemPrompt ?? "";
      expect(followUpSystem).toBe(firstSystem);
      expect(followUpExec.execution.prompt).not.toContain("# Inline Templates");
      expect(followUpExec.execution.prompt).not.toContain(style.id);
      const details =
        followUpExec.execution.platformEnvironment.OKOU_RUN_CONTEXT;
      expect(details).toContain("# This Chat Thread");
      expect(followUpSystem).toContain("okou run context");
      expect(details).toContain("okou chat messages --help");

      await fixture.completeChatRunOk(
        followUpRun.runId,
        followUpExec.sandboxHeaders,
      );
      tracker.markDone(followUpRun.runId);

      const websiteRun = await fixture.sendChatRun(actor, {
        threadId: firstRun.threadId,
        prompt: "now make a website",
        template: {
          type: "website",
          selection: { websiteTemplateId: website.id },
        },
      });
      const websiteExec = await fixture.runExecution(websiteRun.runId);
      tracker.track(websiteRun.runId, websiteExec.execution.sandboxToken);

      const websiteSystem = websiteExec.execution.appendSystemPrompt ?? "";
      const websitePrompt = websiteExec.execution.prompt;
      expect(websiteSystem).toBe(firstSystem);
      expect(websitePrompt).toContain(
        `Template: ${website.title} (${website.id})`,
      );
      expect(websitePrompt).toContain("When you produce a website");
      expect(websitePrompt).not.toContain(style.id);

      const newThreadRun = await fixture.sendChatRun(actor, {
        prompt: "draw a cat",
      });
      const newThreadExec = await fixture.runExecution(newThreadRun.runId);
      tracker.track(newThreadRun.runId, newThreadExec.execution.sandboxToken);

      const newThreadSystem = newThreadExec.execution.appendSystemPrompt ?? "";
      expect(newThreadSystem).not.toContain("# Inline Templates");
      expect(newThreadExec.execution.prompt).not.toContain(
        "# Inline Templates",
      );
      expect(newThreadExec.execution.prompt).not.toContain(
        "okou generate image --provider built-in --style",
      );
      expect(newThreadExec.execution.prompt).not.toContain(style.id);
    },
  );

  it(
    "chat-events-attachments-028 preserves multiple Document references and their pinned sources in the run",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker } = await setupEntitledMemberWithStorage();
      const items = DOCUMENT_TEMPLATE_IDS.map((id) => {
        const item = findDocumentTemplateItem(id);
        if (!item) {
          throw new Error(`Missing document template ${id}`);
        }
        return item;
      });
      const templateParts: readonly UserMessageInputPart[] = items.map(
        (item) => {
          return {
            type: "template",
            titleSnapshot: item.title,
            template: {
              type: "document",
              selection: { documentTemplateId: item.id },
            },
          };
        },
      );

      const launched = await fixture.sendChatRun(actor, {
        prompt: "Draft all six business documents",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Draft all six business documents" },
            ...templateParts,
          ],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      const runPrompt = exec.execution.prompt;
      expect(exec.execution.appendSystemPrompt ?? "").not.toContain(
        "# Inline Templates",
      );
      const headings = items.map((_item, index) => {
        return `## Template #${index + 1} (document)`;
      });
      let cursor = -1;
      for (const [index, heading] of headings.entries()) {
        const position = runPrompt.indexOf(heading);
        expect(position).toBeGreaterThan(cursor);
        cursor = position;
        const item = items[index];
        if (!item) {
          throw new Error("Expected indexed document template item");
        }
        expect(runPrompt).toContain(
          `Selected document template: ${item.title}`,
        );
        expect(runPrompt).toContain(
          documentRawUrl(item.source.repo, item.source.ref, item.source.path),
        );
        if (item.source.supportingPaths?.length) {
          for (const supportingPath of item.source.supportingPaths) {
            expect(runPrompt).toContain(
              documentRawUrl(item.source.repo, item.source.ref, supportingPath),
            );
          }
        }
        expect(runPrompt).toContain(
          `Layout previews: ${item.previewPages.join(", ")}`,
        );
      }
      expect(runPrompt).not.toContain("## Template #7 (document)");
      expect(runPrompt).toContain(
        "Preserve its content organization and visual design together",
      );
      expect(runPrompt).toContain(
        "Replace sample content, branding, and payment links with the user's facts",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      for (const templatePart of templateParts) {
        expect(stored.userMessage.parts).toContainEqual(templatePart);
      }
    },
  );

  it(
    "chat-events-attachments-037 persists attachments and injects them into the run prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const fileId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "diagram final 100%.png", contentType: "image/png" },
        Buffer.from([0x89, 0x50, 0x4e, 0x47]),
      );
      const filePart: UserMessageInputPart = {
        type: "file",
        fileId,
        filenameSnapshot: "diagram final 100%.png",
        contentType: "image/png",
      };

      const launched = await fixture.sendChatRun(actor, {
        prompt: "read this file",
        userMessage: {
          version: 1,
          parts: [filePart, { type: "text", text: "read this file" }],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toContain(
        `[Web file] diagram final 100%.png (image/png)\n   [ID] ${fileId}`,
      );
      expect(exec.execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        "okou web download-file -h",
      );
      expect(exec.execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        "okou web upload-file -h",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(filePart);
    },
  );

  it(
    "chat-events-attachments-039 projects one structured annotated file through its rendered derivative",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, s3, tracker } = await setupEntitledMemberWithStorage();
      const originalId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "billing-page.png", contentType: "image/png" },
        Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x01]),
      );
      const annotatedId = await uploadTemplateFile(
        context,
        actor,
        s3,
        { filename: "billing-page.annotated.png", contentType: "image/png" },
        Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x02]),
      );

      const annotatedFilePart: UserMessageInputPart = {
        type: "file",
        fileId: originalId,
        filenameSnapshot: "billing-page.png",
        contentType: "image/png",
        annotatedFileId: annotatedId,
        annotations: {
          marks: [
            {
              id: "mark-1",
              ordinal: 1,
              shape: "box",
              rect: { x: 0.1, y: 0.2, width: 0.3, height: 0.4 },
              ink: "#EF4444",
              note: "Fix total alignment",
            },
          ],
        },
      };

      const launched = await fixture.sendChatRun(actor, {
        prompt: "fix this",
        userMessage: {
          version: 1,
          parts: [annotatedFilePart, { type: "text", text: "fix this" }],
        },
      });
      const exec = await fixture.runExecution(launched.runId);
      tracker.track(launched.runId, exec.execution.sandboxToken);

      expect(exec.execution.prompt).toContain(
        `[Web file] billing-page.annotated.png (image/png)\n   [ID] ${annotatedId}`,
      );
      expect(exec.execution.prompt).toContain(
        `[Image annotations]\n${JSON.stringify(annotatedFilePart)}`,
      );
      expect(exec.execution.prompt).not.toContain(
        "[Web file] billing-page.png",
      );

      const { events } = await fixture.chat.listThreadEvents(
        actor,
        launched.threadId,
      );
      const stored = findRunPromptEvent(events, launched.runId);
      expect(stored.userMessage.parts).toContainEqual(annotatedFilePart);
      expect(findPresentationRunbookPackage(PLAYFUL_LAUNCH_ID)).toBeDefined();
    },
  );
});
