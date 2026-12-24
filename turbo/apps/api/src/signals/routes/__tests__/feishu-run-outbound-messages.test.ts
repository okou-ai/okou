import { randomUUID } from "node:crypto";
import {
  integrationsFeishuDownloadFileContract,
  integrationsFeishuMessageContract,
  integrationsLarkMessageContract,
  integrationsFeishuUploadCompleteContract,
  integrationsFeishuUploadInitContract,
  integrationsLarkUploadInitContract,
  type SendFeishuMessageBody,
} from "@okouai/api-contracts/contracts/integrations";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { object, string } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { settleIncludingAbort } from "../../utils";
import { integrationsFeishuFileRoutes } from "../integrations-feishu-files";
import { integrationsFeishuMessageRoutes } from "../integrations-feishu-message";
import { createBddApi } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { installHostedUploadTransport } from "./helpers/api-bdd-host-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { createFeishuPublicInbox } from "./helpers/public-feishu-inbox";
import { createArtifactFeishuInstaller } from "./helpers/feishu-artifact-install";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const bdd = createBddApi(context);
const installer = createArtifactFeishuInstaller(context);
const recipient = "ou_release_recipient";
const group = "oc_release_group";
const parent = "om_original_report";
const reportBytes = "%PDF-1.4\nRelease status\n%%EOF";

interface WorkspaceOptions {
  readonly platform?: "feishu" | "lark";
  readonly connected?: boolean;
  readonly callerMember?: boolean;
  readonly botMember?: boolean;
  readonly direct?: boolean;
  readonly paginate?: boolean;
  readonly moderation?: "only_owner" | "moderator_list";
  readonly providerErrors?: boolean;
  readonly upload?: boolean;
  readonly revokeWhenFileUploads?: boolean;
}

async function feishuSender(options: WorkspaceOptions = {}) {
  const platform = options.platform ?? "feishu";
  const orgId = `org_${platform}_outbound_${randomUUID()}`;
  const actor = { ...bdd.user({ orgId }), orgId };
  type Installation = Awaited<ReturnType<typeof installer.install>>;
  const lifecycle: { installation?: Installation } = {};
  const owner = await publicChatActor(context, {
    actor,
    optionalEnvironmentNames: ["FEISHU_CALLBACK_BASE_URL"],
    beforeWorkspaceCleanup: async () => {
      const removed = await settleIncludingAbort(() => {
        return lifecycle.installation?.remove() ?? Promise.resolve();
      });
      await deleteFeatureSwitchesForUser(context, actor);
      if (!removed.ok) {
        throw removed.error;
      }
    },
  });
  const installation = await owner.run(() => {
    return installer.install(actor, platform, {
      botName: "Release notifier",
      bindOwner: options.connected !== false,
    });
  });
  lifecycle.installation = installation;
  const api = `${installation.apiOrigin}/open-apis/im/v1`;
  const posted: {
    destination: string | null;
    type: string | null;
    body: unknown;
  }[] = [];
  const replies: { parent: string; body: unknown }[] = [];
  const memberPages: (string | null)[] = [];
  const resources: { kind: string | null; authorization: string | null }[] = [];
  const uploads: { filename: string; bytes: string }[] = [];
  let callerMember = options.callerMember !== false;
  let sendReady = false;
  function messageReceipt(index: number) {
    return HttpResponse.json({
      code: 0,
      data: { message_id: `om_${index}`, chat_id: group },
    });
  }
  server.use(
    http.get(`${api}/chats/:id`, () => {
      return HttpResponse.json({
        code: 0,
        data: {
          chat_mode: options.direct ? "p2p" : "group",
          moderation_permission: options.moderation ?? "all_members",
          owner_id: "ou_group_owner",
        },
      });
    }),
    http.get(`${api}/chats/:id/members/is_in_chat`, () => {
      return HttpResponse.json({
        code: 0,
        data: { is_in_chat: options.botMember !== false },
      });
    }),
    http.get(`${api}/chats/:id/members`, ({ request }) => {
      const page = new URL(request.url).searchParams.get("page_token");
      memberPages.push(page);
      const more = options.paginate === true && page === null;
      return HttpResponse.json({
        code: 0,
        data: {
          items: more
            ? []
            : [
                {
                  member_id: callerMember
                    ? installation.ownerOpenId
                    : recipient,
                  member_id_type: "open_id",
                },
              ],
          has_more: more,
          ...(more ? { page_token: "second-page" } : {}),
        },
      });
    }),
    http.get(`${api}/chats/:id/moderation`, () => {
      return HttpResponse.json({
        code: 0,
        data: {
          moderation_setting: "moderator_list",
          items: [
            { user_id: installation.ownerOpenId, user_id_type: "open_id" },
          ],
          has_more: false,
        },
      });
    }),
    http.get(`${api}/messages/:message`, ({ params }) => {
      return HttpResponse.json({
        code: 0,
        data: {
          items: [{ message_id: String(params.message), chat_id: group }],
        },
      });
    }),
    http.get(`${api}/messages/:message/resources/:resource`, ({ request }) => {
      resources.push({
        kind: new URL(request.url).searchParams.get("type"),
        authorization: request.headers.get("authorization"),
      });
      return new HttpResponse(reportBytes, {
        headers: {
          "content-type": "application/pdf",
          "content-disposition": 'attachment; filename="report.pdf"',
        },
      });
    }),
    http.post(`${api}/messages`, async ({ request }) => {
      const body: unknown = await request.json();
      if (!sendReady) {
        return messageReceipt(1);
      }
      const id = object({ receive_id: string() }).parse(body).receive_id;
      posted.push({
        destination: id,
        type: new URL(request.url).searchParams.get("receive_id_type"),
        body,
      });
      if (options.providerErrors) {
        return posted.length === 1
          ? HttpResponse.json({ code: 230_001, msg: "chat not found" })
          : HttpResponse.json({ code: 0 });
      }
      return messageReceipt(posted.length);
    }),
    http.post(`${api}/messages/:message/reply`, async ({ params, request }) => {
      if (!sendReady) {
        return messageReceipt(1);
      }
      replies.push({
        parent: String(params.message),
        body: await request.json(),
      });
      return messageReceipt(posted.length + replies.length);
    }),
    http.post(`${api}/files`, async ({ request }) => {
      const file = (await request.formData()).get("file");
      if (!(file instanceof File)) {
        throw new Error("Expected provider file upload bytes");
      }
      uploads.push({ filename: file.name, bytes: await file.text() });
      if (options.revokeWhenFileUploads) {
        callerMember = false;
      }
      return HttpResponse.json({
        code: 0,
        data: { file_key: "file_uploaded" },
      });
    }),
  );
  if (options.upload) {
    installHostedUploadTransport(
      context,
      createChatCallbacksApi(context).acceptChatObjectStorage(),
    );
  }
  const started = await owner.sendChatRun(actor, {
    prompt: "Send the release report",
  });
  const execution = await owner.executionInput(started.runId);
  sendReady = true;
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  const installationId = installation.installationId;
  const message = setupApp({
    context,
    routes: integrationsFeishuMessageRoutes,
  })(
    platform === "lark"
      ? integrationsLarkMessageContract
      : integrationsFeishuMessageContract,
  );
  const files = setupApp({ context, routes: integrationsFeishuFileRoutes });
  return {
    actor,
    headers,
    installation,
    posted,
    replies,
    memberPages,
    resources,
    uploads,
    files,
    async finish() {
      await createWebhookCallbackApi(context).requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
    },
    send(body: SendFeishuMessageBody, status: 200 | 400 | 403 | 502 = 200) {
      return accept(
        message.sendMessage({ headers, body: { ...body, installationId } }),
        [status],
      );
    },
    download(status: 200 | 403) {
      return accept(
        files(integrationsFeishuDownloadFileContract).download({
          headers,
          query: {
            installation_id: installationId,
            message_id: parent,
            file_key: "file_resource",
            type: "file",
          },
        }),
        [status],
      );
    },
    async upload(
      destination: { readonly chat: string } | { readonly user: string },
      status: 200 | 403,
    ) {
      const initialized = await accept(
        files(integrationsFeishuUploadInitContract).init({
          headers,
          body: {
            filename: "report.pdf",
            length: reportBytes.length,
            contentType: "application/pdf",
          },
        }),
        [200],
      );
      const written = await fetch(initialized.body.uploadUrl, {
        method: "PUT",
        body: reportBytes,
        headers: { "content-type": "application/pdf" },
      });
      expect(written.status).toBe(200);
      const receipt = await accept(
        files(integrationsFeishuUploadCompleteContract).complete({
          headers,
          body: {
            ...destination,
            uploadId: initialized.body.uploadId,
            installationId,
          },
        }),
        [status],
      );
      return { initialized, receipt };
    },
  };
}

async function sendCards(platform: "feishu" | "lark") {
  const sender = await feishuSender({ platform });
  const current = sender.installation.ownerOpenId;
  const first = await sender.send({ chat: group, text: "Release is approved" });
  expect(first.body).toStrictEqual({
    ok: true,
    messageId: "om_1",
    chatId: group,
  });
  const template = {
    type: "template",
    data: {
      template_id: "AA-release",
      template_variable: { topic: "Release" },
    },
  };
  const card = {
    schema: "2.0",
    body: { elements: [{ tag: "markdown", content: "Release" }] },
  };
  const legacyCard = {
    elements: [{ tag: "div", text: { tag: "plain_text", content: "Release" } }],
  };
  await sender.send({ user: "me", card });
  await sender.send({ user: current, card: legacyCard });
  await sender.send({ user: recipient, card });
  await sender.send({ user: recipient, card: legacyCard });
  await sender.send({ user: "me", card: template });
  await sender.send({
    replyToMessageId: parent,
    replyInThread: true,
    text: "Reviewed",
  });
  expect(
    sender.posted.map((delivery) => {
      return [delivery.type, delivery.destination];
    }),
  ).toStrictEqual([
    ["chat_id", group],
    ["open_id", current],
    ["open_id", current],
    ["open_id", recipient],
    ["open_id", recipient],
    ["open_id", current],
  ]);
  const content = object({ content: string() });
  const formats = sender.posted.map((delivery) => {
    return content.parse(delivery.body).content;
  });
  const groupText = object({ text: string() }).parse(
    JSON.parse(formats[0] ?? ""),
  ).text;
  expect(groupText).toContain("Release is approved");
  expect(groupText).toContain(`Triggered by <at user_id="${current}"`);
  expect(JSON.parse(formats[1] ?? "")).toStrictEqual(card);
  expect(JSON.parse(formats[2] ?? "")).toStrictEqual(legacyCard);
  expect(JSON.parse(formats[3] ?? "")).toMatchObject({
    body: {
      elements: [
        { tag: "markdown", content: "Release" },
        { tag: "hr" },
        expect.objectContaining({ tag: "markdown", text_size: "notation" }),
      ],
    },
  });
  expect(JSON.parse(formats[4] ?? "")).toMatchObject({
    elements: [
      expect.objectContaining({ tag: "div" }),
      { tag: "hr" },
      expect.objectContaining({
        tag: "note",
        elements: [expect.objectContaining({ tag: "lark_md" })],
      }),
    ],
  });
  expect(formats[3]).toContain("Triggered by");
  expect(formats[4]).toContain("Triggered by");
  expect(JSON.parse(formats[5] ?? "")).toStrictEqual(template);
  expect(sender.replies).toStrictEqual([
    {
      parent,
      body: expect.objectContaining({
        reply_in_thread: true,
        content: expect.stringContaining("Reviewed"),
      }),
    },
  ]);
  expect(content.parse(sender.replies[0]?.body).content).toContain(
    "Triggered by",
  );
  await sender.finish();
}

test(
  "integrations-feishu-message-002 sends attributed Feishu group text, private cards and a thread reply",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(sendCards("feishu")).resolves.toBeUndefined();
  },
);

test(
  "integrations-feishu-message-003 delivers attributed Lark group text, private cards and a thread reply",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(sendCards("lark")).resolves.toBeUndefined();
  },
);

test(
  "integrations-feishu-message-004 returns provider rejection and incomplete receipt as distinct failures",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ providerErrors: true });
    const requested = { chat: group, text: "Daily update" };
    const refused = await sender.send(requested, 400);
    expect(refused.body).toMatchObject({
      error: {
        code: "FEISHU_ERROR",
        message: "Feishu API error: chat not found",
      },
    });
    const incomplete = await sender.send(requested, 502);
    expect(incomplete.body).toMatchObject({
      error: {
        code: "FEISHU_ERROR",
        message: "Feishu API error: Feishu message response is incomplete",
      },
    });
  },
);

test(
  "integrations-feishu-message-005 refuses group writes, replies and downloads once the member leaves",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ callerMember: false });
    await sender.send({ chat: group, text: "Do not send" }, 403);
    await sender.send({ replyToMessageId: parent, text: "Do not reply" }, 403);
    await sender.download(403);
    expect(sender.posted).toStrictEqual([]);
    expect(sender.replies).toStrictEqual([]);
    expect(sender.resources).toStrictEqual([]);
  },
);

test("sends an unchanged reply to the member's verified Feishu DM", async () => {
  const inbox = await createFeishuPublicInbox(context);
  const incoming = inbox.message("Send me my notes");
  const execution = await inbox.receive(incoming);
  const text = "Your notes are ready";
  await accept(
    setupApp({ context, routes: integrationsFeishuMessageRoutes })(
      integrationsFeishuMessageContract,
    ).sendMessage({
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
      body: { replyToMessageId: incoming.messageId, text },
    }),
    [200],
  );
  expect(inbox.installation.replies(incoming.messageId)).toContainEqual(
    expect.objectContaining({ content: JSON.stringify({ text }) }),
  );
  await inbox.finish(execution);
});

test(
  "integrations-feishu-message-007 allows permitted outbound DMs and keeps the recipient's files private",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ direct: true, callerMember: false });
    await sender.send({ user: recipient, text: "Direct note" });
    await sender.send({ chat: group, text: "Note to the same DM" });
    await sender.send({ replyToMessageId: parent, text: "Reply in the DM" });
    await sender.download(403);
    expect(sender.posted).toHaveLength(2);
    expect(sender.posted[0]).toMatchObject({
      type: "open_id",
      destination: recipient,
      body: expect.objectContaining({
        content: expect.stringContaining("Triggered by"),
      }),
    });
    expect(sender.replies).toMatchObject([
      { body: { content: expect.stringContaining("Triggered by") } },
    ]);
    expect(sender.resources).toStrictEqual([]);
  },
);

test(
  "integrations-feishu-message-009 checks the next membership page before permitting delivery",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ paginate: true });
    await sender.send({ chat: group, text: "The release is ready" });
    expect(sender.memberPages).toStrictEqual([null, "second-page"]);
    expect(sender.posted).toHaveLength(1);
  },
);

test(
  "integrations-feishu-message-010 denies a group delivery if the installed bot is absent",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ botMember: false });
    await sender.send({ chat: group, text: "Do not deliver" }, 403);
    expect(sender.posted).toStrictEqual([]);
  },
);

test(
  "integrations-feishu-message-013 requires the caller to verify a Feishu identity before sending by raw ID",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ connected: false });
    for (const destination of [
      { chat: group },
      { user: sender.installation.ownerOpenId },
    ]) {
      const denied = await sender.send(
        { ...destination, text: "Not authorized" },
        403,
      );
      expect(denied.body).toMatchObject({ error: { code: "FEISHU_ERROR" } });
    }
    expect(sender.posted).toStrictEqual([]);
  },
);

test(
  "integrations-feishu-message-014 preserves a Feishu group's owner-only write restriction",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ moderation: "only_owner" });
    const denied = await sender.send(
      { chat: group, text: "No borrowed permission" },
      403,
    );
    expect(denied.body).toMatchObject({ error: { code: "FEISHU_ERROR" } });
    expect(sender.posted).toStrictEqual([]);
  },
);

test(
  "integrations-feishu-message-017 allows a moderator to post in their restricted Feishu group",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ moderation: "moderator_list" });
    await sender.send({ chat: group, text: "Moderator announcement" });
    expect(sender.posted).toHaveLength(1);
  },
);

test(
  "integrations-feishu-message-019 returns the PDF bytes and filename to an authorized Feishu member",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender();
    const result = await sender.download(200);
    expect(result.headers.get("content-type")).toContain("application/pdf");
    expect(result.headers.get("x-file-name")).toBe("report.pdf");
    expect(result.headers.get("x-file-mimetype")).toBe("application/pdf");
    if (!(result.body instanceof Blob)) {
      throw new Error("Expected the authorized PDF body");
    }
    await expect(result.body.text()).resolves.toBe(reportBytes);
    expect(sender.resources).toStrictEqual([
      { kind: "file", authorization: "Bearer annotation-tenant-token" },
    ]);
  },
);

async function assertFileReceipt() {
  const sender = await feishuSender({ upload: true });
  const { initialized, receipt } = await sender.upload({ chat: group }, 200);
  expect(receipt.body).toStrictEqual({
    messageId: "om_1",
    chatId: group,
    fileKey: "file_uploaded",
    filename: "report.pdf",
    mimetype: "application/pdf",
    size: reportBytes.length,
    url: initialized.body.fileUrl,
  });
  expect(sender.uploads).toStrictEqual([
    { filename: "report.pdf", bytes: reportBytes },
  ]);
  expect(sender.posted).toStrictEqual([
    expect.objectContaining({
      type: "chat_id",
      destination: group,
      body: expect.objectContaining({
        msg_type: "file",
        content: JSON.stringify({ file_key: "file_uploaded" }),
      }),
    }),
  ]);
}

test(
  "integrations-feishu-message-021 delivers the exact private file bytes to an authorized Feishu group",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(assertFileReceipt()).resolves.toBeUndefined();
  },
);

test(
  "integrations-feishu-message-023 refuses a file send when group membership changes during upload",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({
      upload: true,
      revokeWhenFileUploads: true,
    });
    await sender.upload({ chat: group }, 403);
    expect(sender.uploads).toStrictEqual([
      { filename: "report.pdf", bytes: reportBytes },
    ]);
    expect(sender.posted).toStrictEqual([]);
  },
);

test(
  "lark-integration-006 sends through Lark only and blocks sends when the switch is disabled",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ platform: "lark" });
    const installationId = sender.installation.installationId;
    const body: SendFeishuMessageBody = {
      chat: group,
      text: "Lark rollout update",
    };
    const larkSent = await sender.send(body, 200);
    expect(larkSent.body).toMatchObject({ ok: true, messageId: "om_1" });
    expect(sender.posted).toHaveLength(1);

    const feishuRoute = setupApp({
      context,
      routes: integrationsFeishuMessageRoutes,
    })(integrationsFeishuMessageContract);
    await accept(
      feishuRoute.sendMessage({
        headers: sender.headers,
        body: { ...body, installationId },
      }),
      [404],
    );

    await updateFeatureSwitchesForUser(context, sender.actor, {
      [FeatureSwitchKey.LarkIntegration]: false,
    });

    await sender.send(body, 403);
    const blockedUpload = await accept(
      sender.files(integrationsLarkUploadInitContract).init({
        headers: sender.headers,
        body: {
          filename: "report.pdf",
          length: reportBytes.length,
          contentType: "application/pdf",
        },
      }),
      [403],
    );
    expect(blockedUpload.body.error.code).toBe("FORBIDDEN");
    expect(sender.posted).toHaveLength(1);
    await updateFeatureSwitchesForUser(context, sender.actor, {
      [FeatureSwitchKey.LarkIntegration]: true,
    });
  },
);

test(
  "integrations-feishu-message-025 uploads a private file and delivers it by DM to the named recipient",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await feishuSender({ upload: true });
    const { initialized, receipt } = await sender.upload(
      { user: recipient },
      200,
    );
    expect(receipt.body).toStrictEqual({
      messageId: "om_1",
      chatId: group,
      fileKey: "file_uploaded",
      filename: "report.pdf",
      mimetype: "application/pdf",
      size: reportBytes.length,
      url: initialized.body.fileUrl,
    });
    expect(sender.uploads).toStrictEqual([
      { filename: "report.pdf", bytes: reportBytes },
    ]);
    expect(sender.posted).toStrictEqual([
      expect.objectContaining({
        type: "open_id",
        destination: recipient,
        body: expect.objectContaining({
          msg_type: "file",
          content: JSON.stringify({ file_key: "file_uploaded" }),
        }),
      }),
    ]);
    await sender.finish();
  },
);
