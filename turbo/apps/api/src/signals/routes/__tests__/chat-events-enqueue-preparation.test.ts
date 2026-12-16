import { randomUUID } from "node:crypto";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { readTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { userTemplatesRoutes } from "../user-templates";
import { manualHttpCustomConnectorCreateBody } from "./helpers/api-bdd-connectors";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import {
  createChatEventsFixture,
  userMessages,
} from "./helpers/chat-events-fixture";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createRouteMocks } from "./helpers/route-test";
import {
  installS3Fixture,
  tarGz,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const context = testContext();
const {
  chat,
  connectors,
  misc,
  webhooks,
  entitledNativeChatActor,
  sendChatRun,
  runExecution,
  waitForThreadMessages,
  completeChatRunOk,
  failChatRun,
  cancelChatRun,
} = createChatEventsFixture(context);
const connectorAccess = createChatConnectorAccessApi(context);

async function completeRunWithReply(
  runId: string,
  sandboxHeaders: { readonly authorization: string },
  replyText: string,
) {
  await webhooks.requestAgentEvents(
    {
      runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: { content: [{ type: "text", text: replyText }] },
        },
      ],
    },
    sandboxHeaders,
    [200],
  );
  await completeChatRunOk(runId, sandboxHeaders, {
    lastEventSequence: 0,
  });
  await flushWaitUntilForTest();
}

describe("chat enqueue preparation receipts", () => {
  it("preserves thread continuity and memory on idle follow-up sends in an existing chat", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "first turn in an existing chat",
    });
    const firstExecution = await runExecution(first.runId);
    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "first reply",
    );

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "idle follow-up turn in the same chat",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.isFirstRun).toBeFalsy();
    expect(followUpExecution.execution.prompt).toContain(
      "idle follow-up turn in the same chat",
    );
    expect(followUpExecution.execution.appendSystemPrompt ?? "").not.toContain(
      "# Incomplete Rounds Context",
    );
    expect(followUpExecution.execution.startupInputs.memory).toStrictEqual(
      firstExecution.execution.startupInputs.memory,
    );

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("recovers incomplete-round context on an idle follow-up after a cancelled run", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const cancelled = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "unfinished turn before cancellation",
    });
    const cancelledExecution = await runExecution(cancelled.runId);
    await cancelChatRun(
      actor,
      cancelled.runId,
      cancelledExecution.sandboxHeaders,
    );
    await flushWaitUntilForTest();

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "continue after cancelled turn",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.prompt).toContain(
      "continue after cancelled turn",
    );
    expect(followUpExecution.execution.prompt).toContain(
      "# Incomplete Rounds Context",
    );
    expect(followUpExecution.execution.prompt).toContain(
      "unfinished turn before cancellation",
    );
    expect(followUpExecution.execution.appendSystemPrompt).toBe(
      cancelledExecution.execution.appendSystemPrompt,
    );

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("recovers only incomplete rounds after the latest completed terminal event", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const cancelled = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "cancelled turn before completed boundary",
    });
    const cancelledExecution = await runExecution(cancelled.runId);
    await cancelChatRun(
      actor,
      cancelled.runId,
      cancelledExecution.sandboxHeaders,
    );
    await flushWaitUntilForTest();

    const completed = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "turn that completes and resets boundary",
    });
    const completedExecution = await runExecution(completed.runId);
    await completeRunWithReply(
      completed.runId,
      completedExecution.sandboxHeaders,
      "completed boundary reply",
    );

    const failed = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "failed turn after completed boundary",
    });
    const failedExecution = await runExecution(failed.runId);
    await failChatRun(
      failed.runId,
      failedExecution.sandboxHeaders,
      "Sandbox failed after boundary",
    );
    await flushWaitUntilForTest();

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "follow-up after completed and failed turns",
    });
    const followUpExecution = await runExecution(followUp.runId);
    const followUpPrompt = followUpExecution.execution.prompt;
    expect(followUpPrompt).toContain("# Incomplete Rounds Context");
    expect(followUpPrompt).toContain("(cancelled or failed)");
    expect(followUpPrompt).toContain("- RUN_STATUS: failed");
    expect(followUpPrompt).toContain("failed turn after completed boundary");
    expect(followUpPrompt).not.toContain(
      "cancelled turn before completed boundary",
    );
    expect(followUpExecution.execution.appendSystemPrompt).toBe(
      completedExecution.execution.appendSystemPrompt,
    );

    await completeRunWithReply(
      followUp.runId,
      followUpExecution.sandboxHeaders,
      "recovered cleanly",
    );

    const afterRecovery = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "follow-up after recovery completed",
    });
    const afterRecoveryExecution = await runExecution(afterRecovery.runId);
    expect(afterRecoveryExecution.execution.prompt).not.toContain(
      "# Incomplete Rounds Context",
    );
    expect(afterRecoveryExecution.execution.appendSystemPrompt).toBe(
      followUpExecution.execution.appendSystemPrompt,
    );

    await cancelChatRun(
      actor,
      afterRecovery.runId,
      afterRecoveryExecution.sandboxHeaders,
    );
  });

  it("applies effort-only thread updates without losing memory or access settings on idle follow-ups", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    const initial = await chat.readThreadMetadata(actor, thread.id);

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "initial turn before effort update",
    });
    const firstExecution = await runExecution(first.runId);
    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "initial reply",
    );

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      runOptions: { reasoningEffort: "high" },
      prompt: "raise effort without changing computer access",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.prompt).toContain(
      "raise effort without changing computer access",
    );
    expect(followUpExecution.execution.startupInputs.memory).toStrictEqual(
      firstExecution.execution.startupInputs.memory,
    );
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      cloudBrowserEnabled: initial.cloudBrowserEnabled,
      modelSettings: { "claude-fable-5-1": { effort: "high" } },
    });

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("launches a queued follow-up in FIFO order after an active run completes", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "active run blocking the chat",
    });
    const firstExecution = await runExecution(first.runId);

    await chat.requestSendEvent(
      actor,
      {
        threadId: thread.id,
        model: "claude-fable-5-1",
        prompt: "queued behind the active run",
      },
      [201],
    );

    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "done blocking",
    );

    const events = await waitForThreadMessages(actor, thread.id, (items) => {
      return userMessages(items).some((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.runId !== undefined &&
          event.runId !== first.runId
        );
      });
    });
    const queuedLaunch = userMessages(events.events).find((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.runId !== undefined &&
        event.runId !== first.runId
      );
    });
    const queuedRunId = queuedLaunch?.runId;
    if (!queuedRunId) {
      throw new Error("Expected the queued follow-up to launch after run 1");
    }
    const queuedExecution = await runExecution(queuedRunId);
    expect(queuedExecution.execution.prompt).toContain(
      "queued behind the active run",
    );

    await cancelChatRun(actor, queuedRunId, queuedExecution.sandboxHeaders);
  });

  it("launches a new-thread send with deferred admit prefetches and preserves pre-publication 404 rejection precedence", async () => {
    const { actor } = await entitledNativeChatActor();

    const sent = await sendChatRun(actor, {
      model: "claude-fable-5-1",
      prompt: "start a brand new thread with deferred admit prefetch",
    });
    const execution = await runExecution(sent.runId);
    expect(execution.execution.isFirstRun).toBeTruthy();
    expect(execution.execution.prompt).toContain(
      "start a brand new thread with deferred admit prefetch",
    );
    expect(execution.execution.startupInputs.memory).toBeDefined();

    await chat.requestSendEvent(
      actor,
      {
        threadId: "00000000-0000-4000-8000-000000000000",
        model: "unknown-model-after-missing-thread",
        prompt: "missing thread should reject before publication",
      },
      [404],
    );

    await cancelChatRun(actor, sent.runId, execution.sandboxHeaders);
  });

  it("preserves built-in connectors, custom firewalls, and workflows across idle existing-thread sends and busy queued follow-ups", async () => {
    const { actor } = await entitledNativeChatActor();
    await connectors.connectManualGrant(actor, "openai", "api-token", {
      apiKey: "sk-folded-openai-token",
    });
    const customConnector = await connectors.createCustomConnector(
      actor,
      manualHttpCustomConnectorCreateBody({
        displayName: "Folded Custom Slack",
        prefixTemplates: ["https://folded-slack.example.test/api"],
        permissionBundleRef: "builtin:slack@1",
      }),
    );
    await connectors.setCustomConnectorSecret(
      actor,
      customConnector.id,
      "folded-custom-slack-secret",
    );
    await connectorAccess.applyPermissions(actor, {
      target: { kind: "custom", customConnectorId: customConnector.id },
      mode: "patch",
      grants: [{ permission: "chat:write", action: "allow", expiresIn: "1h" }],
    });
    await misc.createWorkflow(
      actor,
      "folded-env-workflow",
      { content: "# Folded Env Workflow\nVerify folded workflow mounting." },
      [201],
    );
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "idle existing-thread send with folded environment",
    });
    const firstExecution = await runExecution(first.runId);

    const expectRunEnvironmentParity = (
      execution: typeof firstExecution.execution,
    ) => {
      expect(execution.secretConnectorMap?.OPENAI_TOKEN).toBe("openai");
      expect(
        execution.connectorRuntimeTargets.find((target) => {
          return (
            target.kind === "custom" &&
            target.customConnectorId === customConnector.id
          );
        }),
      ).toBeDefined();
      const customFirewall = execution.firewalls?.find((entry) => {
        return (
          entry.kind === "inline" &&
          entry.customConnectorId === customConnector.id
        );
      });
      if (!customFirewall || customFirewall.kind !== "inline") {
        throw new Error(
          "Expected inline custom firewall on dispatched Run execution",
        );
      }
      expect(
        execution.networkPolicies?.[customFirewall.firewall.name]?.allow,
      ).toContain("chat:write");
      expect(
        execution.startupInputs.contentBundles.skills.map((skill) => {
          return skill.name;
        }),
      ).toContain("folded-env-workflow");
    };

    expectRunEnvironmentParity(firstExecution.execution);

    const queuedClientEventId = randomUUID();
    const queuedFirst = await chat.requestSendEvent(
      actor,
      {
        threadId: thread.id,
        model: "claude-fable-5-1",
        clientEventId: queuedClientEventId,
        prompt: "queued follow-up behind active run",
      },
      [201],
    );
    const queuedReplay = await chat.requestSendEvent(
      actor,
      {
        threadId: thread.id,
        model: "claude-fable-5-1",
        clientEventId: queuedClientEventId,
        prompt: "queued follow-up behind active run",
      },
      [201],
    );
    expect(queuedFirst).toMatchObject({
      status: 201,
      body: { threadId: thread.id },
    });
    expect(queuedReplay).toMatchObject({
      status: 201,
      body: { threadId: thread.id },
    });

    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "done with folded run",
    );

    const eventsPage = await waitForThreadMessages(
      actor,
      thread.id,
      (items) => {
        return userMessages(items).some((event) => {
          return (
            event.eventType === "input.prompt" &&
            event.revokesEventId === queuedClientEventId &&
            event.runId !== undefined
          );
        });
      },
    );
    const queuedMatches = userMessages(eventsPage.events).filter((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.revokesEventId === queuedClientEventId
      );
    });
    expect(queuedMatches).toHaveLength(1);
    const queuedRunId = queuedMatches[0]?.runId;
    if (!queuedRunId) {
      throw new Error("Expected queued follow-up to launch after run 1");
    }
    const queuedExecution = await runExecution(queuedRunId);
    expectRunEnvironmentParity(queuedExecution.execution);

    await cancelChatRun(actor, queuedRunId, queuedExecution.sandboxHeaders);
  });

  it("mounts user template guidance on an idle existing-thread send with folded environment", async () => {
    const { actor } = await entitledNativeChatActor();
    const s3Fixture = installS3Fixture(context);
    const sourceFileId = await uploadTemplateFile(
      context,
      actor,
      s3Fixture,
      {
        filename: "folded-deck.pptx",
        contentType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      },
      Buffer.from("deck-bytes"),
    );
    const pageFileId = await uploadTemplateFile(
      context,
      actor,
      s3Fixture,
      { filename: "folded-page-1.png", contentType: "image/png" },
      Buffer.from("png-1"),
    );
    const packageFileId = await uploadTemplateFile(
      context,
      actor,
      s3Fixture,
      { filename: "folded-package.tar.gz", contentType: "application/gzip" },
      tarGz([
        { path: "SKILL.md", content: "# Folded template guidance" },
        { path: "design-system.md", content: "Use the folded palette." },
      ]),
    );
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
    const published = await accept(
      setupApp({ context, routes: userTemplatesRoutes })(
        userTemplatesContract,
      ).publish({
        headers: { authorization: "Bearer clerk-session" },
        body: {
          kind: "presentation",
          title: "Folded Existing-Thread Template",
          sourceFileId,
          pageFileIds: [pageFileId],
          packageFileId,
        },
      }),
      [200],
    );
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "text", text: "build deck using folded template" },
        {
          type: "template",
          titleSnapshot: "Folded Existing-Thread Template",
          template: {
            type: "custom",
            selection: { userTemplateId: published.body.id },
          },
        },
      ],
    };
    const sent = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "build deck using folded template",
      userMessage,
    });
    const execution = await runExecution(sent.runId);
    const templateBundles =
      execution.execution.startupInputs.contentBundles.templates ?? [];
    expect(templateBundles).toHaveLength(1);
    const templateBundle = templateBundles[0];
    if (!templateBundle) {
      throw new Error("Expected mounted template bundle");
    }
    const archive = s3Fixture.readSignedObject(templateBundle.downloadUrl);
    const decodedFiles = Object.fromEntries(
      readTemplateGuidanceBundle(archive, {
        sha256: templateBundle.sha256,
        archiveBytes: templateBundle.archiveBytes,
      }).map((file) => {
        return [file.path, file.content.toString("utf8")];
      }),
    );
    expect(decodedFiles).toStrictEqual({
      "SKILL.md": "# Folded template guidance",
      "design-system.md": "Use the folded palette.",
    });

    await cancelChatRun(actor, sent.runId, execution.sandboxHeaders);
  });

  it("preserves connector environment and attachment delivery when an unverified private attachment is verified before publication", async () => {
    const { actor } = await entitledNativeChatActor();
    await connectors.connectManualGrant(actor, "openai", "api-token", {
      apiKey: "sk-attachment-fallback-openai",
    });
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    const { headPaths } = installArtifactStorageHttp(context);
    const bytes = Buffer.from("pending note");
    const pendingUpload = await chat.prepareUpload(actor, {
      filename: "pending-note.txt",
      contentType: "text/plain",
      size: bytes.byteLength,
    });
    if (!("uploadUrl" in pendingUpload)) {
      throw new Error("Expected a single-part upload");
    }
    const uploaded = await fetch(pendingUpload.uploadUrl, {
      method: "PUT",
      headers: {
        "content-type": pendingUpload.contentType,
        ...pendingUpload.uploadHeaders,
      },
      body: bytes,
    });
    expect(uploaded.status).toBe(200);
    // Skip upload completion so the send must verify the stored object.

    const userMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "file",
          fileId: pendingUpload.id,
          filenameSnapshot: pendingUpload.filename,
          contentType: pendingUpload.contentType,
        },
        { type: "text", text: "inspect pending attachment" },
      ],
    };
    const headCountBeforeSend = headPaths.length;
    const sent = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "inspect pending attachment",
      userMessage,
    });
    expect(headPaths.slice(headCountBeforeSend)).toStrictEqual([
      new URL(pendingUpload.uploadUrl).pathname,
    ]);
    const execution = await runExecution(sent.runId);
    expect(execution.execution.secretConnectorMap?.OPENAI_TOKEN).toBe("openai");
    expect(execution.execution.prompt).toContain("pending-note.txt");
    expect(execution.execution.prompt).toContain(`[ID] ${pendingUpload.id}`);

    await cancelChatRun(actor, sent.runId, execution.sandboxHeaders);
  });
});
