import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  feishuConnectContract,
  larkConnectContract,
} from "@okouai/api-contracts/contracts/feishu-connect";
import {
  integrationsFeishuMessageContract,
  integrationsLarkMessageContract,
  integrationsFeishuUploadInitContract,
  integrationsLarkUploadInitContract,
  integrationsFeishuUploadCompleteContract,
  integrationsLarkUploadCompleteContract,
} from "@okouai/api-contracts/contracts/integrations";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { feishuConnectRoutes } from "../feishu-connect";
import { integrationsFeishuMessageRoutes } from "../integrations-feishu-message";
import { integrationsFeishuFileRoutes } from "../integrations-feishu-files";
import { createBddApi } from "./helpers/api-bdd";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { mockEnv } from "../../../lib/env";

import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  createFeishuPublicInbox,
  feishuSession,
  expectFeishuFile,
  feishuFileKey,
} from "./helpers/public-feishu-inbox";

const context = testContext();

test.each(["feishu", "lark"] as const)(
  "%s preserves shared personal bindings across bot removal and verified reconfiguration",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (platform) => {
    const orgId = `org_retained_${randomUUID()}`;
    const actor = { ...createBddApi(context).user({ orgId }), orgId };
    const external = await publicChatActor(context, {
      actor,
      skipPersonalModel: true,
    });
    external.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.FeishuIntegration]: true,
      [FeatureSwitchKey.LarkIntegration]: true,
    });
    const openId = `ou_retained_${randomUUID()}`;
    const inbox = await createFeishuPublicInbox(context, platform, {
      skipPersonalModel: true,
      extraMembers: [{ user: actor, openId }],
    });
    const incoming = inbox.message("Prepare the retained account report", {
      group: true,
      mention: true,
      author: openId,
    });
    const execution = await inbox.owner.run(async () => {
      await incoming.deliver();
      const dispatched = await createRunsApi(context).nextReceivedExecution(
        inbox.owner.runnerGroup,
      );
      external.rememberExecution(dispatched.runId, dispatched.sandboxToken);
      return dispatched;
    });
    await inbox.installation.remove();
    const settings = setupApp({ context, routes: feishuConnectRoutes });
    const client =
      platform === "feishu"
        ? settings(feishuConnectContract)
        : settings(larkConnectContract);
    const removed = await accept(
      client.getStatus({ headers: feishuSession(context, actor) }),
      [200],
    );
    expect(removed.body.isInstalled).toBeFalsy();
    const delivery = setupApp({
      context,
      routes: integrationsFeishuMessageRoutes,
    });
    const messages =
      platform === "feishu"
        ? delivery(integrationsFeishuMessageContract)
        : delivery(integrationsLarkMessageContract);
    const request = {
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
      body: {
        installationId: inbox.installation.installationId,
        chat: inbox.chatId,
        text: "Do not send through an uninstalled bot",
      },
    };
    await accept(messages.sendMessage(request), [404]);
    await inbox.installation.restore();
    const restored = await accept(
      client.getStatus({ headers: feishuSession(context, actor) }),
      [200],
    );
    expect(restored.body).toMatchObject({
      isInstalled: true,
      isConnected: true,
      installationId: inbox.installation.installationId,
    });
    await accept(messages.sendMessage(request), [200]);
    await inbox.finish(execution, "The same connected account can continue");
  },
);

test.each(["feishu", "lark"] as const)(
  "%s runs a shared bot as the connected account and confines that bot to the consumed source",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (platform) => {
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const orgId = `org_external_${randomUUID()}`;
    const actor = { ...bdd.user({ orgId }), orgId };
    const external = await publicChatActor(context, {
      actor,
      skipPersonalModel: true,
    });
    external.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.FeishuIntegration]: true,
      [FeatureSwitchKey.LarkIntegration]: true,
    });
    const openId = `ou_external_${randomUUID()}`;
    const inbox = await createFeishuPublicInbox(context, platform, {
      skipPersonalModel: true,
      extraMembers: [{ user: actor, openId }],
    });
    const incoming = inbox.message("Analyze this request using my workspace", {
      group: true,
      mention: true,
      author: openId,
    });
    const execution = await inbox.owner.run(async () => {
      await incoming.deliver();
      const dispatched = await runs.nextReceivedExecution(
        inbox.owner.runnerGroup,
      );
      external.rememberExecution(dispatched.runId, dispatched.sandboxToken);
      return dispatched;
    });
    expect(execution.prompt).toContain("Analyze this request");
    expect(JSON.stringify(await inbox.projected(execution, actor))).toContain(
      "Analyze this request",
    );
    const ownerQueue = await runs.readRunQueue(inbox.admin);
    expect(
      ownerQueue.body.runningTasks.some((task) => {
        return task.runId === execution.runId;
      }),
    ).toBeFalsy();

    const integrations = setupApp({
      context,
      routes: integrationsFeishuMessageRoutes,
    });
    const messages =
      platform === "feishu"
        ? integrations(integrationsFeishuMessageContract)
        : integrations(integrationsLarkMessageContract);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const source = {
      installationId: inbox.installation.installationId,
      chat: inbox.chatId,
      text: "The report is ready",
    };
    await accept(messages.sendMessage({ headers, body: source }), [200]);
    await accept(
      messages.sendMessage({
        headers,
        body: { ...source, chat: "oc_unrelated" },
      }),
      [404],
    );
    await accept(
      messages.sendMessage({
        headers,
        body: {
          installationId: source.installationId,
          user: inbox.installation.ownerOpenId,
          text: "Unauthorized DM",
        },
      }),
      [404],
    );
    await accept(
      messages.sendMessage({
        headers: feishuSession(context, actor),
        body: source,
      }),
      [404],
    );

    const settings = setupApp({ context, routes: feishuConnectRoutes });
    const connect =
      platform === "feishu"
        ? settings(feishuConnectContract)
        : settings(larkConnectContract);
    const status = await accept(
      connect.getStatus({ headers: feishuSession(context, actor) }),
      [200],
    );
    expect(status.body).toMatchObject({
      isConnected: true,
      isAdmin: true,
      installationId: source.installationId,
      installations: [expect.objectContaining({ canManage: false })],
    });
    await accept(
      connect.updateInstallation({
        headers: feishuSession(context, actor),
        params: { installationId: source.installationId },
        body: { setupCompleted: false },
      }),
      [404],
    );
    await inbox.finish(execution, "Your workspace report is complete");
    expect(
      JSON.stringify(inbox.installation.replies(incoming.messageId)),
    ).toContain("Your workspace report is complete");
    const pending = inbox.message("Prepare a second report", {
      group: true,
      mention: true,
      author: openId,
    });
    const pendingExecution = await inbox.owner.run(async () => {
      await pending.deliver();
      const dispatched = await runs.nextReceivedExecution(
        inbox.owner.runnerGroup,
      );
      external.rememberExecution(dispatched.runId, dispatched.sandboxToken);
      return dispatched;
    });
    await accept(
      connect.disconnectInstallation({
        headers: feishuSession(context, actor),
        params: { installationId: source.installationId },
      }),
      [200],
    );
    await accept(
      messages.sendMessage({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(pendingExecution)}`,
        },
        body: source,
      }),
      [404],
    );
    await inbox.finish(
      pendingExecution,
      "This reply must not be delivered after disconnect",
    );
    expect(
      JSON.stringify(inbox.installation.replies(pending.messageId)),
    ).not.toContain("This reply must not be delivered after disconnect");
    const ownerStatus = await accept(
      connect.getStatus({ headers: feishuSession(context, inbox.admin) }),
      [200],
    );
    expect(ownerStatus.body.isConnected).toBeTruthy();
  },
);

test.each(["feishu", "lark"] as const)(
  "%s confines shared-bot file reads and uploads to the connected member's source chat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (platform) => {
    const endpoint = `https://${randomUUID()}.r2.example.com`;
    mockEnv("S3_ENDPOINT", endpoint);
    mockEnv("S3_FORCE_PATH_STYLE", "true");
    const orgId = `org_external_files_${randomUUID()}`;
    const actor = { ...createBddApi(context).user({ orgId }), orgId };
    const external = await publicChatActor(context, {
      actor,
      skipPersonalModel: true,
    });
    external.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.FeishuIntegration]: true,
      [FeatureSwitchKey.LarkIntegration]: true,
    });
    const openId = `ou_external_${randomUUID()}`;
    const inbox = await createFeishuPublicInbox(context, platform, {
      skipPersonalModel: true,
      extraMembers: [{ user: actor, openId }],
    });
    const bytes = "%PDF-1.7 private workspace report";
    let available = false;
    const uploaded: string[] = [];
    server.use(
      http.get(`${inbox.url}/messages/:id/resources/:key`, () => {
        return available
          ? HttpResponse.text(bytes, {
              headers: { "content-type": "application/pdf" },
            })
          : new HttpResponse(null, { status: 503 });
      }),
      http.get(`${inbox.url}/messages/om_other_chat`, () => {
        return HttpResponse.json({
          code: 0,
          data: {
            items: [{ message_id: "om_other_chat", chat_id: "oc_other" }],
          },
        });
      }),
      http.post(`${inbox.url}/files`, async ({ request }) => {
        const file = (await request.formData()).get("file");
        if (!(file instanceof File)) {
          throw new Error("Expected provider upload bytes");
        }
        uploaded.push(await file.text());
        return HttpResponse.json({
          code: 0,
          data: { file_key: "file_shared" },
        });
      }),
    );
    const incoming = inbox.message("", {
      type: "file",
      body: { file_key: "file_source", file_name: "report.pdf" },
      group: true,
      mention: true,
      author: openId,
    });
    const execution = await inbox.owner.run(async () => {
      await incoming.deliver();
      const dispatched = await createRunsApi(context).nextReceivedExecution(
        inbox.owner.runnerGroup,
      );
      external.rememberExecution(dispatched.runId, dispatched.sandboxToken);
      return dispatched;
    });
    available = true;
    const downloaded = await accept(
      inbox.download(
        execution,
        feishuFileKey(execution.prompt),
        incoming.messageId,
        "file",
      ),
      [200],
    );
    await expectFeishuFile(downloaded.body, bytes);
    await accept(
      inbox.download(execution, "file_other", "om_other_chat", "file"),
      [403],
    );
    inbox.history.permitted = false;
    await accept(
      inbox.download(execution, "file_source", incoming.messageId, "file"),
      [403],
    );
    inbox.history.permitted = true;
    installArtifactStorageHttp(context, endpoint);
    const files = setupApp({ context, routes: integrationsFeishuFileRoutes });
    const init =
      platform === "feishu"
        ? files(integrationsFeishuUploadInitContract)
        : files(integrationsLarkUploadInitContract);
    const complete =
      platform === "feishu"
        ? files(integrationsFeishuUploadCompleteContract)
        : files(integrationsLarkUploadCompleteContract);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const prepared = await accept(
      init.init({
        headers,
        body: {
          filename: "report.pdf",
          length: bytes.length,
          contentType: "application/pdf",
        },
      }),
      [200],
    );
    const body = {
      uploadId: prepared.body.uploadId,
      installationId: inbox.installation.installationId,
      chat: inbox.chatId,
    };
    await accept(complete.complete({ headers, body }), [404]);
    expect(uploaded).toStrictEqual([]);
    expect(
      (
        await fetch(prepared.body.uploadUrl, {
          method: "PUT",
          headers: { "content-type": "application/pdf" },
          body: bytes,
        })
      ).status,
    ).toBe(200);
    await accept(
      complete.complete({ headers, body: { ...body, chat: "oc_other" } }),
      [404],
    );
    expect(uploaded).toStrictEqual([]);
    await accept(complete.complete({ headers, body }), [200]);
    expect(uploaded).toStrictEqual([bytes]);
    await inbox.finish(execution);
  },
);
