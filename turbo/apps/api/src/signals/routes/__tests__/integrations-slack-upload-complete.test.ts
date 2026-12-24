import { createHash, randomUUID } from "node:crypto";
import {
  integrationsSlackUploadCompleteContract,
  integrationsSlackUploadInitContract,
  integrationsSlackUploadMaterializeContract,
} from "@okouai/api-contracts/contracts/integrations";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { integrationsSlackUploadInitRoutes } from "../integrations-slack-upload-init";
import { integrationsSlackUploadMaterializeRoutes } from "../integrations-slack-upload-materialize";
import { integrationsSlackUploadCompleteRoutes } from "../integrations-slack-upload-complete";
import { createBddApi } from "./helpers/api-bdd";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { mockSharedSlackConversations } from "./helpers/slack-conversation-access";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

const context = testContext();
const runs = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});

function completeClient() {
  return setupApp({ context, routes: integrationsSlackUploadCompleteRoutes })(
    integrationsSlackUploadCompleteContract,
  );
}

async function installedUpload() {
  const slack = createPublicSlackOrgApi(context);
  context.mocks.slack.chat.postMessage.mockResolvedValue({
    ok: true,
    channel: "D-CONNECTED",
    ts: "1.0",
  });
  const { actor, slackUserId, slackWorkspaceId } = await slack.installOrg({
    withConnection: true,
  });
  context.mocks.slack.conversations.open.mockClear();
  const run = await runs.forActor(actor);
  mockSharedSlackConversations();
  context.mocks.slack.files.completeUploadExternal.mockResolvedValue({
    ok: true,
  });
  return {
    headers: { authorization: `Bearer ${run.token}` },
    slackUserId,
    slackWorkspaceId,
  };
}

function successfulFile(
  fileId: string,
  fields: {
    name?: string;
    mimetype?: string;
    filetype?: string;
    size?: number;
    channels?: string[];
  } = {},
) {
  const permalink = `https://slack.example/files/${fileId}`;
  context.mocks.slack.files.info.mockResolvedValue({
    ok: true,
    file: {
      id: fileId,
      name: "report.csv",
      mimetype: "text/csv",
      filetype: "csv",
      size: 42,
      permalink,
      ...fields,
    },
  });
  return { fileId, permalink };
}

describe("POST /api/integrations/slack/upload-file/complete", () => {
  it("integrations-slack-upload-complete-029 returns 401 when no auth token is provided", async () => {
    const client = setupApp({
      context,
      routes: integrationsSlackUploadCompleteRoutes,
    })(integrationsSlackUploadCompleteContract);

    const response = await accept(
      client.complete({
        headers: { authorization: "" },
        body: {
          fileId: "F123",
          channel: "C123",
        },
      }),
      [401],
    );

    expect(response.body.error.code).toBe("UNAUTHORIZED");
  });
  it(
    "integrations-slack-upload-complete-030 refuses a sandbox token",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user({ orgRole: "org:admin" });
      const sandboxToken = await runs.sandboxToken(actor);

      const response = await accept(
        completeClient().complete({
          headers: { authorization: `Bearer ${sandboxToken}` },
          body: { fileId: "F123", channel: "C123" },
        }),
        [403],
      );

      expect(response.body.error.message).toContain(
        "not available for sandbox tokens",
      );
    },
  );

  it(
    "integrations-slack-upload-complete-031 returns 404 when the organization has no Slack installation",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = createBddApi(context).user({ orgRole: "org:admin" });
      const token = await runs.okouToken(actor);

      const response = await accept(
        completeClient().complete({
          headers: { authorization: `Bearer ${token}` },
          body: { fileId: "F123", channel: "C123" },
        }),
        [404],
      );

      expect(response.body.error.message).toContain("No Slack installation");
    },
  );
  it(
    "integrations-slack-upload-complete-032 returns the Slack file-info failure to the caller",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await installedUpload();
      context.mocks.slack.files.info.mockRejectedValue(
        Object.assign(new Error("file_not_found"), {
          data: { ok: false, error: "file_not_found" },
        }),
      );

      const result = await accept(
        completeClient().complete({
          headers: upload.headers,
          body: { fileId: "F-MISSING", channel: "C123" },
        }),
        [400],
      );

      expect(result.body.error.code).toBe("SLACK_ERROR");
      expect(result.body.error.message).toContain("file_not_found");
    },
  );

  it(
    "integrations-slack-upload-complete-033 completes a Slack upload with its channel, thread and title",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await installedUpload();
      const { fileId, permalink } = successfulFile("F-REPORT");
      const result = await accept(
        completeClient().complete({
          headers: upload.headers,
          body: {
            fileId,
            channel: "C123",
            threadTs: "123.456",
            title: "Quarterly report",
            initialComment: "Uploaded from a run",
          },
        }),
        [200],
      );
      expect(result.body).toMatchObject({ fileId, permalink });
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).toHaveBeenLastCalledWith({
        files: [{ id: fileId, title: "Quarterly report" }],
        channel_id: "C123",
        thread_ts: "123.456",
        initial_comment: `Uploaded from a run\n\nTriggered by <@${upload.slackUserId}>`,
      });
    },
  );

  async function verifyDirectMessage(target: "me" | "U_OTHER_USER") {
    const upload = await installedUpload();
    const recipient = target === "me" ? upload.slackUserId : target;
    mockSharedSlackConversations([], recipient);
    context.mocks.slack.conversations.open.mockResolvedValue({
      ok: true,
      channel: { id: "D-SELF" },
    });
    const { fileId, permalink } = successfulFile("F-DIRECT");

    const result = await accept(
      completeClient().complete({
        headers: upload.headers,
        body: { fileId, user: target, title: "Self report" },
      }),
      [200],
    );

    expect(context.mocks.slack.conversations.open).toHaveBeenLastCalledWith({
      users: recipient,
    });
    expect(
      context.mocks.slack.files.completeUploadExternal,
    ).toHaveBeenLastCalledWith({
      files: [{ id: fileId, title: "Self report" }],
      channel_id: "D-SELF",
      thread_ts: undefined,
      initial_comment:
        target === "me" ? undefined : `Triggered by <@${upload.slackUserId}>`,
    });
    return { body: result.body, fileId, permalink };
  }

  it(
    "integrations-slack-upload-complete-034 resolves me to the caller's Slack direct message",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { body, fileId, permalink } = await verifyDirectMessage("me");
      expect(body).toStrictEqual({ fileId, permalink, channel: "D-SELF" });
    },
  );

  it(
    "integrations-slack-upload-complete-035 opens the selected Slack user's direct message",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { body, fileId, permalink } =
        await verifyDirectMessage("U_OTHER_USER");
      expect(body).toStrictEqual({ fileId, permalink, channel: "D-SELF" });
    },
  );

  async function pendingUpload(
    recipient: { channel: string } | { user: string },
    stored: "ready" | "corrupt" | "missing" = "ready",
  ) {
    const upload = await installedUpload();
    if ("user" in recipient) {
      mockSharedSlackConversations(
        [],
        recipient.user === "me" ? upload.slackUserId : recipient.user,
      );
      context.mocks.slack.conversations.open.mockResolvedValue({
        ok: true,
        channel: { id: "D-SELF" },
      });
    }
    const storage = createChatCallbacksApi(context).acceptChatObjectStorage();
    const bytes = Buffer.alloc(42, "a");
    const init = setupApp({
      context,
      routes: integrationsSlackUploadInitRoutes,
    })(integrationsSlackUploadInitContract);
    const initialized = await accept(
      init.init({
        headers: upload.headers,
        body: {
          filename: "report.csv",
          length: bytes.length,
          canonical: {
            contentType: "text/csv",
            checksumSha256: createHash("sha256").update(bytes).digest("hex"),
            ...recipient,
          },
        },
      }),
      [200],
    );
    if (!("kind" in initialized.body)) {
      throw new Error("Expected canonical Slack upload");
    }
    const { assetId, url, channel } = initialized.body;
    function storeBytes(body = bytes) {
      storage.addObject({
        bucket: "test-private-artifacts",
        key: `private-artifacts/${assetId}/report.csv`,
        size: body.length,
        body,
        metadata: { "artifact-id": assetId },
      });
    }
    if (stored !== "missing") {
      storeBytes(
        stored === "corrupt" ? Buffer.alloc(bytes.length, "b") : bytes,
      );
    }
    context.mocks.slack.files.getUploadURLExternal.mockResolvedValue({
      ok: true,
      file_id: "F-MATERIALIZED",
      upload_url: "https://files.slack.com/upload/v1/materialized",
    });
    const { fileId, permalink } = successfulFile("F-MATERIALIZED", {
      channels: [channel],
    });
    const client = setupApp({
      context,
      routes: integrationsSlackUploadMaterializeRoutes,
    })(integrationsSlackUploadMaterializeContract);
    return {
      ...upload,
      storeBytes,
      request: { headers: upload.headers, body: { assetId, channel } },
      url,
      channel,
      fileId,
      permalink,
      client,
    };
  }

  it(
    "integrations-slack-upload-complete-001 forwards the canonical bytes and returns the Slack file receipt",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" });
      const transferred: string[] = [];
      server.use(
        http.post(
          "https://files.slack.com/upload/v1/materialized",
          async ({ request }) => {
            transferred.push(await request.text());
            return new HttpResponse("OK");
          },
        ),
      );
      const completed = await accept(
        upload.client.deliver(upload.request),
        [200],
      );
      expect(completed.body).toMatchObject({
        assetId: upload.request.body.assetId,
        url: upload.url,
        delivery: {
          status: "delivered",
          fileId: upload.fileId,
          permalink: upload.permalink,
        },
      });
      expect(transferred).toStrictEqual(["a".repeat(42)]);
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).toHaveBeenCalledTimes(1);
    },
  );

  it(
    "integrations-slack-upload-complete-003 retries Slack byte rejection before finalizing",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" });
      const transferred: string[] = [];
      server.use(
        http.post(
          "https://files.slack.com/upload/v1/materialized",
          async ({ request }) => {
            transferred.push(await request.text());
            return new HttpResponse(null, {
              status: transferred.length === 1 ? 403 : 200,
            });
          },
        ),
      );
      const failed = await accept(upload.client.deliver(upload.request), [200]);
      expect(failed.body.delivery).toMatchObject({
        status: "failed",
        message: "Slack file byte upload failed (HTTP 403)",
      });
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).not.toHaveBeenCalled();

      const retried = await accept(
        upload.client.deliver(upload.request),
        [200],
      );
      expect(retried.body.delivery).toMatchObject({
        status: "delivered",
        fileId: upload.fileId,
      });
      expect(transferred).toStrictEqual(["a".repeat(42), "a".repeat(42)]);
      expect(
        context.mocks.slack.files.getUploadURLExternal,
      ).toHaveBeenCalledTimes(2);
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).toHaveBeenCalledTimes(1);
    },
  );

  it("preserves the file comment when delivering to the resolved Slack self DM", async () => {
    const upload = await pendingUpload({ user: "me" });
    server.use(
      http.post("https://files.slack.com/upload/v1/materialized", () => {
        return new HttpResponse("OK");
      }),
    );
    const initialComment = "My report";
    await accept(
      upload.client.deliver({
        headers: upload.request.headers,
        body: { ...upload.request.body, initialComment },
      }),
      [200],
    );
    expect(
      context.mocks.slack.files.completeUploadExternal,
    ).toHaveBeenCalledWith(
      expect.objectContaining({
        channel_id: upload.channel,
        initial_comment: initialComment,
      }),
    );
  });

  it(
    "integrations-slack-upload-complete-037 retains a canonical upload's selected direct-message channel",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const target = "U_OTHER_USER";
      const upload = await pendingUpload({ user: target });
      expect(upload.channel).toBe("D-SELF");
      expect(context.mocks.slack.conversations.open).toHaveBeenLastCalledWith({
        users: target,
      });
      server.use(
        http.post("https://files.slack.com/upload/v1/materialized", () => {
          return new HttpResponse("OK");
        }),
      );
      const completed = await accept(
        upload.client.deliver(upload.request),
        [200],
      );
      expect(completed.body).toMatchObject({
        assetId: upload.request.body.assetId,
        delivery: {
          status: "delivered",
          fileId: upload.fileId,
          permalink: upload.permalink,
        },
      });
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).toHaveBeenLastCalledWith({
        files: [{ id: upload.fileId, title: undefined }],
        channel_id: "D-SELF",
        thread_ts: undefined,
        initial_comment: `Triggered by <@${upload.slackUserId}>`,
      });
      expect(context.mocks.slack.conversations.open).toHaveBeenCalledTimes(1);
    },
  );
  it(
    "integrations-slack-upload-complete-008 rejects bytes that differ from the declared checksum",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" }, "corrupt");
      const result = await accept(upload.client.deliver(upload.request), [400]);

      expect(result.body.error).toMatchObject({
        code: "INVALID_FILE",
        message: "Uploaded bytes do not match the declared checksum",
      });
      expect(
        context.mocks.slack.files.getUploadURLExternal,
      ).not.toHaveBeenCalled();
    },
  );

  it(
    "integrations-slack-upload-complete-014 rechecks channel membership before sending to Slack",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" });
      mockSharedSlackConversations([]);
      const result = await accept(upload.client.deliver(upload.request), [200]);

      expect(result.body.delivery).toMatchObject({
        status: "failed",
        message: expect.stringContaining("not shared"),
      });
      expect(
        context.mocks.slack.files.getUploadURLExternal,
      ).not.toHaveBeenCalled();
    },
  );

  it(
    "integrations-slack-upload-complete-016 denies delivery after Slack uninstalls the workspace",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" });
      const storage = context.mocks.s3.send.getMockImplementation();
      if (!storage) {
        throw new Error("Expected the uploaded object to be available");
      }
      await createPublicSlackOrgApi(context).uninstallWorkspace(
        upload.slackWorkspaceId,
      );
      context.mocks.s3.send.mockImplementation(storage);
      const result = await accept(upload.client.deliver(upload.request), [200]);

      expect(result.body.delivery).toMatchObject({
        status: "failed",
        message: expect.stringContaining("No Slack installation"),
      });
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).not.toHaveBeenCalled();
    },
  );

  it(
    "integrations-slack-upload-complete-019 returns not found for an unknown canonical asset",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" });
      const result = await accept(
        upload.client.deliver({
          headers: upload.headers,
          body: { ...upload.request.body, assetId: randomUUID() },
        }),
        [404],
      );

      expect(result.body.error.code).toBe("NOT_FOUND");
      expect(
        context.mocks.slack.files.getUploadURLExternal,
      ).not.toHaveBeenCalled();
    },
  );

  it(
    "integrations-slack-upload-complete-020 rejects a foreign Run and leaves the owner's file deliverable",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const foreign = await installedUpload();
      const upload = await pendingUpload({ channel: "C123" });
      const denied = await accept(
        upload.client.deliver({
          headers: foreign.headers,
          body: upload.request.body,
        }),
        [404],
      );
      expect(denied.body.error.code).toBe("NOT_FOUND");
      expect(
        context.mocks.slack.files.completeUploadExternal,
      ).not.toHaveBeenCalled();

      acceptUploadBytes();
      const delivered = await accept(
        upload.client.deliver(upload.request),
        [200],
      );
      expect(delivered.body).toMatchObject({
        assetId: upload.request.body.assetId,
        delivery: {
          status: "delivered",
          fileId: upload.fileId,
          permalink: upload.permalink,
        },
      });
    },
  );

  it(
    "integrations-slack-upload-complete-025 lets the owner deliver after the uploaded bytes become available",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const upload = await pendingUpload({ channel: "C123" }, "missing");
      const missing = await accept(
        upload.client.deliver(upload.request),
        [400],
      );
      expect(missing.body.error).toMatchObject({
        code: "INVALID_FILE",
        message: "Uploaded file failed storage verification",
      });
      expect(
        context.mocks.slack.files.getUploadURLExternal,
      ).not.toHaveBeenCalled();

      upload.storeBytes();
      acceptUploadBytes();
      const delivered = await accept(
        upload.client.deliver(upload.request),
        [200],
      );
      expect(delivered.body).toMatchObject({
        assetId: upload.request.body.assetId,
        url: upload.url,
        delivery: {
          status: "delivered",
          fileId: upload.fileId,
          permalink: upload.permalink,
        },
      });
    },
  );

  function acceptUploadBytes() {
    server.use(
      http.post("https://files.slack.com/upload/v1/materialized", () => {
        return new HttpResponse("OK");
      }),
    );
  }
});
