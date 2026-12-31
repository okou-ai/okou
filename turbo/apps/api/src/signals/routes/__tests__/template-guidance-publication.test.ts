import { pullTemplate } from "./helpers/run-resources";
import { randomUUID } from "node:crypto";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { presentationTemplatesContract } from "@okouai/api-contracts/contracts/presentation-templates";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { formatUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import { readTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv, optionalEnv } from "../../../lib/env";
import { settleIncludingAbort } from "../../utils";
import { chatEventsRoutes } from "../chat-events";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { presentationTemplatesRoutes } from "../presentation-templates";
import { userTemplatesRoutes } from "../user-templates";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createRouteMocks } from "./helpers/route-test";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { tarGz } from "./helpers/template-publish-fixture";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chat = createChatFilesBddApi(context);
const webhooks = createWebhookCallbackApi(context);

const PPTX =
  "application/vnd.openxmlformats-officedocument.presentationml.presentation";
const DOCX =
  "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
const PNG = "image/png";
const GZIP = "application/gzip";
const SESSION_HEADERS = Object.freeze({
  authorization: "Bearer clerk-session",
});

const CLAUDE_MODEL = "claude-fable-5-1";

type PackageFileEntry = {
  readonly path: string;
  readonly content: string | Buffer;
};

interface TrackedRun {
  readonly actor: ApiTestUser;
  readonly runId: string;
  readonly sandboxToken: string;
  done: boolean;
}

async function uploadTemplateFile(
  actor: ApiTestUser,
  file: { readonly filename: string; readonly contentType: string },
  body: Buffer,
) {
  const prepared = await chat.prepareUpload(actor, {
    ...file,
    size: body.length,
  });
  if (!("uploadUrl" in prepared)) {
    throw new Error("Expected a single-part template upload");
  }
  const transfer = await fetch(prepared.uploadUrl, {
    method: "PUT",
    headers: { "content-type": file.contentType, ...prepared.uploadHeaders },
    body: new Uint8Array(body),
  });
  expect(transfer.status).toBe(200);
  return (await chat.completeUpload(actor, { id: prepared.id })).id;
}

describe("POST /api/user-templates", () => {
  it("template-guidance-publication-027 rejects conflicting file and directory names before publication", async () => {
    installArtifactStorageHttp(context);
    const member = bdd.user();

    const sourceFileId = await uploadTemplateFile(
      member,
      { filename: "deck.pptx", contentType: PPTX },
      Buffer.from("deck"),
    );
    const pageFileId = await uploadTemplateFile(
      member,
      { filename: "page-1.png", contentType: PNG },
      Buffer.from("png-1"),
    );
    const packageFileId = await uploadTemplateFile(
      member,
      { filename: "package.tar.gz", contentType: GZIP },
      tarGz([
        { path: "SKILL.md", content: "# Deck guidance" },
        { path: "design-system.md", content: "Use the brand palette." },
        { path: "assets", content: "conflicting file" },
        { path: "assets/logo.png", content: Buffer.from("png-logo") },
      ]),
    );

    createRouteMocks(context).clerk.session(
      member.userId,
      member.orgId,
      member.orgRole,
    );
    const response = await accept(
      setupApp({ context, routes: userTemplatesRoutes })(
        userTemplatesContract,
      ).publish({
        headers: { authorization: "Bearer clerk-session" },
        body: {
          kind: "presentation",
          title: "Conflicting package",
          sourceFileId,
          pageFileIds: [pageFileId],
          packageFileId,
        },
      }),
      [400],
    );

    expect(response.body.error.message).toBe(
      "Invalid template guidance package",
    );
  });
});

describe("template guidance publication in Runs", () => {
  function signIn(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const emailId = `email_${actor.userId}`;
    mockClerkUsers(context, [
      {
        id: actor.userId,
        emailAddresses: [{ id: emailId, emailAddress: actor.email }],
        primaryEmailAddressId: emailId,
        firstName: "Template",
        lastName: "Owner",
      },
    ]);
    const memberships = actor.orgId
      ? [
          {
            id: `membership-${actor.userId}-${actor.orgId}`,
            createdAt: Date.parse("2020-01-01T00:00:00.000Z"),
            role: actor.orgRole ?? "org:admin",
            organization: { id: actor.orgId },
            publicUserData: { userId: actor.userId },
          },
        ]
      : [];
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: memberships,
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      { data: memberships },
    );
    return SESSION_HEADERS;
  }

  function userTemplatesApi() {
    return setupApp({ context, routes: userTemplatesRoutes })(
      userTemplatesContract,
    );
  }

  function presentationTemplatesApi() {
    return setupApp({ context, routes: presentationTemplatesRoutes })(
      presentationTemplatesContract,
    );
  }

  function personalProvidersApi() {
    return setupApp({ context, routes: meModelProvidersUpsertRoutes })(
      personalModelProvidersMainContract,
    );
  }

  function chatEventsApi() {
    return setupApp({ context, routes: chatEventsRoutes })(chatEventsContract);
  }

  function createRunTracker() {
    const tracked: TrackedRun[] = [];
    const previousCap = optionalEnv("CONCURRENT_RUN_LIMIT_CAP");

    onTestFinished(async () => {
      context.mocks.ably.publish.mockResolvedValue(undefined);
      runs.acceptTelemetryIngest();
      const errors: unknown[] = [];
      for (const entry of tracked) {
        if (entry.done) {
          continue;
        }
        const cleaned = await settleIncludingAbort(async () => {
          await runs.requestCancelRun(entry.actor, entry.runId, [200, 404]);
          await webhooks.requestAgentComplete(
            { runId: entry.runId, exitCode: 1, error: "Run cancelled" },
            { authorization: `Bearer ${entry.sandboxToken}` },
            [200, 400],
          );
          entry.done = true;
        });
        if (!cleaned.ok) {
          errors.push(cleaned.error);
        }
      }
      mockOptionalEnv("CONCURRENT_RUN_LIMIT_CAP", previousCap);
      if (errors.length === 1) {
        throw errors[0];
      }
      if (errors.length > 1) {
        throw new AggregateError(
          errors,
          "Template guidance Run cleanup failed",
        );
      }
    });

    return {
      track(
        actor: ApiTestUser,
        runId: string,
        sandboxToken: string,
      ): TrackedRun {
        const entry: TrackedRun = { actor, runId, sandboxToken, done: false };
        tracked.push(entry);
        return entry;
      },
      async finishRun(entry: TrackedRun): Promise<void> {
        if (entry.done) {
          return;
        }
        await runs.requestCancelRun(entry.actor, entry.runId, [200, 404]);
        await webhooks.requestAgentComplete(
          { runId: entry.runId, exitCode: 1, error: "Run cancelled" },
          { authorization: `Bearer ${entry.sandboxToken}` },
          [200, 400],
        );
        entry.done = true;
      },
    };
  }

  async function readTemplateFiles(bundle: {
    readonly sha256: string;
    readonly archiveBytes: number;
    readonly downloadUrl: string;
  }): Promise<Record<string, string>> {
    const response = await fetch(bundle.downloadUrl);
    expect(response.status).toBe(200);
    const archive = Buffer.from(await response.arrayBuffer());
    const decoded = readTemplateGuidanceBundle(archive, {
      sha256: bundle.sha256,
      archiveBytes: bundle.archiveBytes,
    });
    return Object.fromEntries(
      decoded.map((file) => {
        return [file.path, file.content.toString("utf8")];
      }),
    );
  }

  async function publishUserPresentationTemplate(
    actor: ApiTestUser,
    title: string,
    files: readonly PackageFileEntry[],
  ) {
    const sourceFileId = await uploadTemplateFile(
      actor,
      { filename: "deck.pptx", contentType: PPTX },
      Buffer.from("deck-bytes"),
    );
    const pageFileId = await uploadTemplateFile(
      actor,
      { filename: "page-1.png", contentType: PNG },
      Buffer.from("png-1"),
    );
    const packageFileId = await uploadTemplateFile(
      actor,
      { filename: "package.tar.gz", contentType: GZIP },
      tarGz(files),
    );
    const published = await accept(
      userTemplatesApi().publish({
        headers: signIn(actor),
        body: {
          kind: "presentation",
          title,
          sourceFileId,
          pageFileIds: [pageFileId],
          packageFileId,
        },
      }),
      [200],
    );
    return published.body;
  }

  async function publishPresentationTemplate(
    actor: ApiTestUser,
    title: string,
    files: readonly PackageFileEntry[],
  ) {
    const sourceFileId = await uploadTemplateFile(
      actor,
      { filename: "deck.pptx", contentType: PPTX },
      Buffer.from("deck-bytes"),
    );
    const pageFileId = await uploadTemplateFile(
      actor,
      { filename: "page-1.png", contentType: PNG },
      Buffer.from("png-1"),
    );
    const packageFileId = await uploadTemplateFile(
      actor,
      { filename: "package.tar.gz", contentType: GZIP },
      tarGz(files),
    );
    const published = await accept(
      presentationTemplatesApi().publish({
        headers: signIn(actor),
        body: {
          title,
          sourceFileId,
          pageFileIds: [pageFileId],
          packageFileId,
        },
      }),
      [200],
    );
    return published.body;
  }

  async function setupMember() {
    const tracker = createRunTracker();
    installArtifactStorageHttp(context);
    const actor = bdd.user();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    mockClaudeCodeTokenEndpoint();
    await runs.configureRunnerGroup({ maxConcurrent: 4 });
    await runs.grantProEntitlement(actor, { stripeTransport: "http" });
    await accept(
      personalProvidersApi().upsert({
        headers: signIn(actor),
        body: {
          type: "claude-code-oauth-token",
          secret: `claude-token-${randomUUID()}`,
        },
      }),
      [201],
    );
    async function sendTemplateRun(args: {
      readonly prompt: string;
      readonly model: string;
      readonly userMessage: UserMessageInputDocument;
      readonly threadId?: string;
    }) {
      const clientEventId = randomUUID();
      const sent = await accept(
        chatEventsApi().send({
          headers: signIn(actor),
          body: {
            prompt: args.prompt,
            hasTextContent: true,
            clientEventId,
            model: args.model,
            ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
            userMessage: args.userMessage,
          },
        }),
        [201],
      );
      const { events } = await chat.listThreadEvents(actor, sent.body.threadId);
      const launched = events.find((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.revokesEventId === clientEventId &&
          event.runId !== undefined
        );
      });
      if (!launched?.runId) {
        throw new Error("Expected template chat send to launch a Run");
      }
      const execution = await runs.executionInput(launched.runId);
      const entry = tracker.track(
        actor,
        launched.runId,
        execution.sandboxToken,
      );
      return {
        threadId: sent.body.threadId,
        runId: launched.runId,
        execution,
        entry,
        events,
      };
    }

    return { actor, tracker, sendTemplateRun };
  }

  function userTemplateMessage(
    prompt: string,
    userTemplateId: string,
  ): UserMessageInputDocument {
    return {
      version: 1,
      parts: [
        { type: "text", text: prompt },
        {
          type: "template",
          titleSnapshot: "Custom template",
          template: {
            type: "custom",
            selection: { userTemplateId },
          },
        },
      ],
    };
  }

  function presentationTemplateMessage(
    prompt: string,
    templateId: string,
  ): UserMessageInputDocument {
    return {
      version: 1,
      parts: [
        { type: "text", text: prompt },
        {
          type: "template",
          titleSnapshot: "Imported presentation",
          template: {
            type: "presentation",
            selection: {
              templateId: formatUserPresentationTemplateId(templateId),
            },
          },
        },
      ],
    };
  }

  it(
    "template-guidance-publication-011 keeps each queued template with its own input across template kinds",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, tracker, sendTemplateRun } = await setupMember();
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);

      const headFiles = [
        { path: "SKILL.md", content: "# Head template guidance" },
        { path: "design-system.md", content: "Head palette." },
      ] as const;
      const laterFiles = [
        { path: "SKILL.md", content: "# Later template guidance" },
        { path: "design-system.md", content: "Later palette." },
      ] as const;

      const headTemplate = await publishUserPresentationTemplate(
        actor,
        "Head template",
        headFiles,
      );
      const laterTemplate = await publishPresentationTemplate(
        actor,
        "Later template",
        laterFiles,
      );

      // Occupy the single concurrent slot with a blocker Run on another thread.
      await sendTemplateRun({
        prompt: "Hold the single concurrency slot",
        model: CLAUDE_MODEL,
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "Hold the single concurrency slot" }],
        },
      });

      const headClientEventId = randomUUID();
      const headUserMessage = userTemplateMessage(
        "Use the head template",
        headTemplate.id,
      );
      const queuedHead = await accept(
        chatEventsApi().send({
          headers: signIn(actor),
          body: {
            prompt: "Use the head template",
            hasTextContent: true,
            clientEventId: headClientEventId,
            model: CLAUDE_MODEL,
            userMessage: headUserMessage,
          },
        }),
        [201],
      );
      const targetThreadId = queuedHead.body.threadId;

      // Raise capacity without triggering a pick yet.
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 4);

      const laterClientEventId = randomUUID();
      const laterUserMessage = presentationTemplateMessage(
        "Use the later template",
        laterTemplate.id,
      );
      await accept(
        chatEventsApi().send({
          headers: signIn(actor),
          body: {
            threadId: targetThreadId,
            prompt: "Use the later template",
            hasTextContent: true,
            clientEventId: laterClientEventId,
            model: CLAUDE_MODEL,
            userMessage: laterUserMessage,
          },
        }),
        [201],
      );

      const afterLaterSend = await chat.listThreadEvents(actor, targetThreadId);
      const headLaunched = afterLaterSend.events.find((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.revokesEventId === headClientEventId &&
          event.runId !== undefined
        );
      });
      if (!headLaunched?.runId) {
        throw new Error("Expected FIFO head template input to launch first");
      }
      const headExecution = await runs.executionInput(headLaunched.runId);
      const headEntry = tracker.track(
        actor,
        headLaunched.runId,
        headExecution.sandboxToken,
      );
      expect(headExecution.prompt).not.toContain("Give each slide one job");
      const headBundle = await pullTemplate(
        context,
        headExecution,
        headTemplate.id,
        "custom",
      );
      expect(headBundle.templateKind).toBe("presentation");
      await expect(readTemplateFiles(headBundle)).resolves.toStrictEqual({
        "SKILL.md": "# Head template guidance",
        "design-system.md": "Head palette.",
      });

      await tracker.finishRun(headEntry);

      const afterCancel = await chat.listThreadEvents(actor, targetThreadId);
      const laterLaunched = afterCancel.events.find((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.revokesEventId === laterClientEventId &&
          event.runId !== undefined
        );
      });
      if (!laterLaunched?.runId) {
        throw new Error("Expected later template input to launch after cancel");
      }
      const laterExecution = await runs.executionInput(laterLaunched.runId);
      tracker.track(actor, laterLaunched.runId, laterExecution.sandboxToken);
      expect(laterExecution.prompt).not.toContain("Give each slide one job");
      const laterBundle = await pullTemplate(
        context,
        laterExecution,
        laterTemplate.id,
        "presentation",
      );
      expect(laterBundle.templateKind).toBe("presentation");
      await expect(readTemplateFiles(laterBundle)).resolves.toStrictEqual({
        "SKILL.md": "# Later template guidance",
        "design-system.md": "Later palette.",
      });
    },
  );

  it(
    "template-guidance-publication-022 resolves each selected template on demand in message order",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, sendTemplateRun } = await setupMember();

      const presUserFiles = [
        { path: "SKILL.md", content: "# User presentation template" },
        { path: "design-system.md", content: "User deck tokens." },
      ] as const;
      const presLegacyFiles = [
        { path: "SKILL.md", content: "# Presentation template" },
        { path: "design-system.md", content: "Imported deck tokens." },
      ] as const;
      const docFiles = [
        { path: "SKILL.md", content: "# Document template" },
        { path: "reference.txt", content: "Document reference." },
      ] as const;
      const illusFiles = [
        { path: "SKILL.md", content: "# Illustration template" },
        { path: "style.txt", content: "Ink linework." },
      ] as const;

      const presUser = await publishUserPresentationTemplate(
        actor,
        "User deck",
        presUserFiles,
      );
      const presLegacy = await publishPresentationTemplate(
        actor,
        "Imported deck",
        presLegacyFiles,
      );

      const docSourceId = await uploadTemplateFile(
        actor,
        { filename: "brief.docx", contentType: DOCX },
        Buffer.from("docx-bytes"),
      );
      const docPackageId = await uploadTemplateFile(
        actor,
        { filename: "doc-package.tar.gz", contentType: GZIP },
        tarGz(docFiles),
      );
      const docTemplate = await accept(
        userTemplatesApi().publish({
          headers: signIn(actor),
          body: {
            kind: "document",
            title: "Doc template",
            sourceFileId: docSourceId,
            packageFileId: docPackageId,
          },
        }),
        [200],
      );

      const illusSourceId = await uploadTemplateFile(
        actor,
        { filename: "style.png", contentType: PNG },
        Buffer.from("style-png"),
      );
      const illusExampleId = await uploadTemplateFile(
        actor,
        { filename: "example.png", contentType: PNG },
        Buffer.from("example-png"),
      );
      const illusPackageId = await uploadTemplateFile(
        actor,
        { filename: "illus-package.tar.gz", contentType: GZIP },
        tarGz(illusFiles),
      );
      const illusTemplate = await accept(
        userTemplatesApi().publish({
          headers: signIn(actor),
          body: {
            kind: "illustration",
            title: "Illustration template",
            sourceFileId: illusSourceId,
            exampleFileIds: [illusExampleId],
            packageFileId: illusPackageId,
          },
        }),
        [200],
      );

      const orderedSelectionParts: UserMessageInputDocument["parts"] = [
        { type: "text", text: "Combine all four templates" },
        {
          type: "template",
          titleSnapshot: "Doc template",
          template: {
            type: "custom",
            selection: { userTemplateId: docTemplate.body.id },
          },
        },
        {
          type: "template",
          titleSnapshot: "Illustration template",
          template: {
            type: "custom",
            selection: { userTemplateId: illusTemplate.body.id },
          },
        },
        {
          type: "template",
          titleSnapshot: "User deck",
          template: {
            type: "custom",
            selection: { userTemplateId: presUser.id },
          },
        },
        {
          type: "template",
          titleSnapshot: "Imported deck",
          template: {
            type: "presentation",
            selection: {
              templateId: formatUserPresentationTemplateId(presLegacy.id),
            },
          },
        },
      ];

      const nonDeckPrompt = "Use the document and illustration templates";
      const nonDeck = await sendTemplateRun({
        prompt: nonDeckPrompt,
        model: CLAUDE_MODEL,
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: nonDeckPrompt },
            ...orderedSelectionParts.slice(1, 3),
          ],
        },
      });
      expect(nonDeck.execution.prompt).not.toContain("Give each slide one job");

      const eventId = randomUUID();
      const followUp = "Add a deck and a companion site";
      await chat.requestSendEvent(
        actor,
        {
          threadId: nonDeck.threadId,
          clientEventId: eventId,
          prompt: followUp,
          model: CLAUDE_MODEL,
          userMessage: {
            version: 1,
            parts: [
              ...userTemplateMessage(followUp, presUser.id).parts,
              {
                type: "template",
                titleSnapshot: "Black Slabs",
                template: {
                  type: "website",
                  selection: {
                    websiteTemplateId: "website-template:black-slabs",
                  },
                },
              },
            ],
          },
        },
        [201],
      );
      const { sandboxToken } = nonDeck.execution;
      const { input } = await runs.nextSteerableInput(
        sandboxToken,
        nonDeck.runId,
      );
      expect(input?.eventId).toBe(eventId);
      expect(input?.prompt).toContain(`okou template pull ${presUser.id}`);
      expect(input?.prompt).toContain("website-template:black-slabs");
      expect(input?.prompt).not.toContain("Give each slide one job");
      await runs.declareSteeredInput(sandboxToken, nonDeck.runId, eventId);

      const launched = await sendTemplateRun({
        prompt: "Combine all four templates",
        model: CLAUDE_MODEL,
        userMessage: {
          version: 1,
          parts: [...orderedSelectionParts, ...orderedSelectionParts.slice(1)],
        },
      });

      const order = [
        docTemplate.body.id,
        illusTemplate.body.id,
        presUser.id,
        presLegacy.id,
      ];
      expect(launched.execution.prompt).not.toContain(
        "Give each slide one job",
      );
      expect(
        [
          ...launched.execution.prompt.matchAll(
            /okou template pull ([a-f0-9-]+)/gu,
          ),
        ].map((match) => {
          return match[1];
        }),
      ).toStrictEqual([...order, ...order]);
      const expectedTemplates = [
        [
          presLegacy.id,
          "presentation",
          {
            "SKILL.md": "# Presentation template",
            "design-system.md": "Imported deck tokens.",
          },
        ],
        [
          docTemplate.body.id,
          "document",
          {
            "SKILL.md": "# Document template",
            "reference.txt": "Document reference.",
          },
        ],
        [
          illusTemplate.body.id,
          "illustration",
          {
            "SKILL.md": "# Illustration template",
            "style.txt": "Ink linework.",
          },
        ],
        [
          presUser.id,
          "presentation",
          {
            "SKILL.md": "# User presentation template",
            "design-system.md": "User deck tokens.",
          },
        ],
      ] as const;

      for (const [id, kind, expected] of expectedTemplates) {
        const bundle = await pullTemplate(
          context,
          launched.execution,
          id,
          id === presLegacy.id ? "presentation" : "custom",
        );
        expect(bundle.templateKind).toBe(kind);
        await expect(readTemplateFiles(bundle)).resolves.toStrictEqual(
          expected,
        );
      }
    },
  );

  it(
    "template-guidance-publication-023 allows package replacement and retry after a completed metadata edit",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, sendTemplateRun } = await setupMember();

      const published = await publishUserPresentationTemplate(
        actor,
        "Initial template",
        [
          { path: "SKILL.md", content: "# Guidance A" },
          { path: "design-system.md", content: "Palette A." },
        ],
      );

      await accept(
        userTemplatesApi().update({
          headers: signIn(actor),
          params: { templateId: published.id },
          body: {
            title: "Renamed before replacement",
            visibility: "organization",
          },
        }),
        [200],
      );

      const packageBId = await uploadTemplateFile(
        actor,
        { filename: "package-b.tar.gz", contentType: GZIP },
        tarGz([
          { path: "SKILL.md", content: "# Guidance B" },
          { path: "design-system.md", content: "Palette B." },
        ]),
      );

      const firstReplace = await accept(
        userTemplatesApi().replacePackage({
          headers: signIn(actor),
          params: { templateId: published.id },
          body: { packageFileId: packageBId },
        }),
        [200],
      );
      const secondReplace = await accept(
        userTemplatesApi().replacePackage({
          headers: signIn(actor),
          params: { templateId: published.id },
          body: { packageFileId: packageBId },
        }),
        [200],
      );

      for (const replaced of [firstReplace.body, secondReplace.body]) {
        expect(replaced).toMatchObject({
          id: published.id,
          title: "Renamed before replacement",
          visibility: "organization",
        });
      }

      const detail = await accept(
        userTemplatesApi().get({
          headers: signIn(actor),
          params: { templateId: published.id },
        }),
        [200],
      );
      expect(detail.body).toMatchObject({
        id: published.id,
        title: "Renamed before replacement",
        visibility: "organization",
      });

      const launched = await sendTemplateRun({
        prompt: "Run with replaced guidance B",
        model: CLAUDE_MODEL,
        userMessage: userTemplateMessage(
          "Run with replaced guidance B",
          published.id,
        ),
      });

      const bundle = await pullTemplate(
        context,
        launched.execution,
        published.id,
        "custom",
      );
      await expect(readTemplateFiles(bundle)).resolves.toStrictEqual({
        "SKILL.md": "# Guidance B",
        "design-system.md": "Palette B.",
      });
    },
  );
});
