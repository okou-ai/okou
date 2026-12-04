import { chatThreadConnectorSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { chatThreadConnectorSelectionRoutes } from "../chat-threads-connector-selections";
import { connectorAccountRoutes } from "../connector-accounts";
import { customConnectorsRoutes } from "../custom-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import {
  captureIntegrationInputUploads,
  expectIntegrationInputPreview,
} from "./helpers/integration-input-assets";
import {
  createFeishuPublicInbox,
  expectFeishuFile,
  feishuFileKey,
  feishuSession,
  feishuThread,
  providerHistoryMessage,
} from "./helpers/public-feishu-inbox";

const context = testContext();
const runs = createRunsApi(context);
const pngBase64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aIGsAAAAASUVORK5CYII=";
const pdfFixture = "%PDF-1.7 quarterly planning fixture";

async function downloadDmFile(platform: FeishuPlatform) {
  const inbox = await createFeishuPublicInbox(context, platform);
  const rawKey = `file_${"segment".repeat(210)}`;
  const filename = "quarterly-report.pdf";
  const incoming = inbox.message("", {
    type: "file",
    body: { file_key: rawKey, file_name: filename },
  });
  let nativeAvailable = false;
  const upstream: { message: string; key: string; type: string | null }[] = [];
  server.use(
    http.get(
      `${inbox.url}/messages/:id/resources/:key`,
      ({ params, request }) => {
        if (!nativeAvailable) {
          return HttpResponse.json(
            { code: 900, msg: "File available on retry" },
            { status: 503 },
          );
        }
        upstream.push({
          message: String(params.id),
          key: String(params.key),
          type: new URL(request.url).searchParams.get("type"),
        });
        return HttpResponse.text(pdfFixture, {
          headers: {
            "content-type": "application/pdf",
            "content-disposition": `attachment; filename="${filename}"`,
          },
        });
      },
    ),
  );
  const execution = await inbox.receive(incoming);
  const platformLabel = platform === "feishu" ? "Feishu" : "Lark";
  expect(execution.prompt).toContain(`[${platformLabel} file] ${filename}`);
  expect(execution.prompt).toContain(`[MESSAGE_ID] ${incoming.messageId}`);
  expect(execution.prompt).toContain("[TYPE] file");
  expect(execution.prompt).not.toContain(rawKey);
  const fileId = feishuFileKey(execution.prompt);
  nativeAvailable = true;
  const download = await accept(
    inbox.download(execution, fileId, "om_misquoted_by_model", "image"),
    [200],
  );
  expect(download.headers.get("x-file-name")).toBe(filename);
  await expectFeishuFile(download.body, pdfFixture);
  expect(upstream).toContainEqual({
    message: incoming.messageId,
    key: rawKey,
    type: "file",
  });
  const events = await inbox.projected(execution);
  expect(JSON.stringify(events)).toContain(`"kind":"${platform}"`);
  expect(JSON.stringify(events)).toContain(filename);
  inbox.history.permitted = false;
  await accept(
    inbox.download(execution, fileId, incoming.messageId, "file"),
    [403],
  );
}

test(
  "feishu-files-history-001 resolves a long Feishu attachment key and protects the attached PDF",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(downloadDmFile("feishu")).resolves.toBeUndefined();
  },
);

async function richPost(options: { readonly group?: boolean } = {}) {
  const isGroup = options.group === true;
  const inbox = await createFeishuPublicInbox(context, "feishu", {
    skipPersonalModel: isGroup,
  });
  const png = Buffer.from(pngBase64, "base64");
  const uploads = captureIntegrationInputUploads(context);
  let nativeAvailable = false;
  const resourceRequests: {
    readonly key: string;
    readonly type: string | null;
  }[] = [];
  server.use(
    http.get(
      `${inbox.url}/messages/:id/resources/:key`,
      ({ params, request }) => {
        const key = String(params.key);
        if (key !== "img_post_first" && !nativeAvailable) {
          return HttpResponse.json(
            { code: 900, msg: "Image provider unavailable" },
            { status: 503 },
          );
        }
        resourceRequests.push({
          key,
          type: new URL(request.url).searchParams.get("type"),
        });
        return new HttpResponse(new Uint8Array(png), {
          headers: { "content-type": "image/png" },
        });
      },
    ),
  );
  const incoming = inbox.message("", {
    type: "post",
    ...(isGroup ? { group: true, mention: true } : {}),
    body: {
      title: "Image comparison",
      content: [
        [
          ...(isGroup
            ? [{ tag: "at", user_id: "@_user_1", user_name: "Nova" }]
            : []),
          {
            tag: "text",
            text: "Compare these images with ",
          },
          { tag: "a", text: "the brief", href: "https://example.com/brief" },
          {
            tag: "img",
            image_key: "img_post_first",
            width: 720,
            height: 1080,
          },
          { tag: "img", image_key: "img_post_second" },
          { tag: "img", image_key: "img_post_first" },
        ],
      ],
    },
  });
  const execution = await inbox.receive(incoming);
  if (!isGroup) {
    await incoming.deliver();
    expect(runs.unobservedDispatches(inbox.owner.runnerGroup)).toStrictEqual(
      [],
    );
  }
  expect(execution.prompt).toContain("Image comparison");
  expect(execution.prompt).toContain(
    "Compare these images with [the brief](https://example.com/brief)",
  );
  if (isGroup) {
    expect(execution.prompt).toContain("@Nova");
  }
  expect(execution.prompt).not.toContain("img_post_second");
  const fileId = /\[ID\]\s+([\da-f-]{36})/u.exec(execution.prompt)?.[1];
  if (!fileId) {
    throw new Error("Expected the imported Feishu image's canonical file ID");
  }
  expect(uploads).toHaveLength(1);
  nativeAvailable = true;
  const [, fallback] = await Promise.all([
    expectIntegrationInputPreview(context, {
      actor: inbox.admin,
      fileId,
      contentType: "image/png",
      bytes: png,
      uploads,
      okouToken: okouTokenFromExecution(execution),
    }),
    accept(
      inbox.download(
        execution,
        feishuFileKey(execution.prompt),
        incoming.messageId,
        "image",
      ),
      [200],
    ),
  ]);
  if (!(fallback.body instanceof Blob)) {
    throw new Error("Expected bytes for the native Feishu image");
  }
  expect(Buffer.from(await fallback.body.arrayBuffer())).toStrictEqual(png);
  expect(resourceRequests).toContainEqual({
    key: "img_post_second",
    type: "image",
  });
  const answer = "Here is the requested image comparison.";
  await inbox.finish(execution, answer);
  expect(inbox.installation.replies(incoming.messageId)).toContainEqual(
    expect.objectContaining({
      content: expect.stringContaining(answer),
      reply_in_thread: true,
    }),
  );
}

test(
  "feishu-files-history-002 imports one Feishu DM post image and keeps the other downloadable",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(richPost()).resolves.toBeUndefined();
  },
);

test(
  "feishu-files-history-003 imports one Feishu group post image, falls back the 503 image to a downloadable key, and replies in thread",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(richPost({ group: true })).resolves.toBeUndefined();
  },
);

test(
  "feishu-files-history-004 preserves a previous card, deck link and chart from Feishu history",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context);
    const resource = "om_release_chart";
    inbox.history.chat.push(
      providerHistoryMessage("om_agent_card", "", {
        type: "interactive",
        name: "Okou",
        body: {
          title: "The earlier report is ready.",
          body: {
            elements: [
              {
                tag: "markdown",
                content: "[Release deck](https://example.com/deck)",
              },
            ],
          },
        },
      }),
      providerHistoryMessage(resource, "", {
        type: "post",
        name: "Linghan",
        order: 1_710_000_000_123,
        body: {
          title: "Chart preview",
          content: [[{ tag: "img", image_key: "img_history_chart" }]],
        },
      }),
    );
    server.use(
      http.get(
        `${inbox.url}/messages/${resource}/resources/img_history_chart`,
        () => {
          return HttpResponse.text("Exact previous chart bytes", {
            headers: { "content-type": "application/octet-stream" },
          });
        },
      ),
    );
    const execution = await inbox.receive(
      inbox.message("Revise the release deck using the previous chart"),
    );
    const history = execution.appendSystemPrompt ?? "";
    for (const visible of [
      "The earlier report is ready.",
      "[Release deck](https://example.com/deck)",
      "Chart preview",
      "name: Okou",
      "name: Linghan",
    ]) {
      expect(history).toContain(visible);
    }
    const chart = await accept(
      inbox.download(execution, feishuFileKey(history), resource, "image"),
      [200],
    );
    await expectFeishuFile(chart.body, "Exact previous chart bytes");
  },
);

test(
  "feishu-files-history-005 renders understandable Feishu system history and preserves an unreadable placeholder",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context);
    inbox.history.chat.push(
      providerHistoryMessage("om_changed_members", "", {
        type: "system",
        body: {
          template: "{from} invited {to} to this chat.",
          from: ["Ada"],
          to: ["Sam", "John", "Mary"],
        },
      }),
      providerHistoryMessage("om_updated_access", "", {
        type: "system",
        body: { template: "Ada updated {missing_field}." },
      }),
      providerHistoryMessage("om_chinese_members", "", {
        type: "system",
        body: {
          template: "{from}邀请{to}加入了群聊。",
          from: ["小明"],
          to: ["小红", "小李"],
        },
      }),
      providerHistoryMessage("om_unreadable", "", { type: "system", body: {} }),
    );
    const execution = await inbox.receive(
      inbox.message("Explain the changes to our chat membership"),
    );
    const history = execution.appendSystemPrompt ?? "";
    expect(history).toContain("Ada invited Sam, John, Mary to this chat.");
    expect(history).toContain("Ada updated {missing_field}.");
    expect(history).toContain("小明邀请小红, 小李加入了群聊。");
    expect(history.match(/\[system message\]/gu)).toHaveLength(1);
    await runs.requestCancelRun(inbox.admin, execution.runId, [200]);
  },
);

test(
  "feishu-files-history-007 starts with the exact managed Feishu source and no saved thread override",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context);
    const headers = feishuSession(context, inbox.admin);
    const { body } = await accept(
      setupApp({ context, routes: customConnectorsRoutes })(
        customConnectorsContract,
      ).list({ headers }),
      [200],
    );
    const execution = await inbox.receive(
      inbox.message("Use the connected Feishu account for this task"),
    );
    const target = execution.connectorRuntimeTargets.find((item) => {
      return item.kind === "custom" && item.sourceId;
    });
    if (target?.kind !== "custom" || !target.sourceId) {
      throw new Error("Expected an exact managed Feishu source");
    }
    expect(body.connectors).toContainEqual(
      expect.objectContaining({ id: target.customConnectorId }),
    );
    expect(target.baseUrlVars).toStrictEqual({});
    const generic = setupApp({ context, routes: connectorAccountRoutes })(
      connectorAccountsContract,
    );
    const selected = {
      kind: "custom",
      customConnectorId: target.customConnectorId,
    } as const;
    const params = { connectionId: target.sourceId };
    await accept(
      generic.connections({ headers, query: { ...selected, limit: 100 } }),
      [404],
    );
    await accept(
      generic.connection({ headers, params, query: selected }),
      [404],
    );
    await accept(
      generic.rename({
        headers,
        params,
        body: { target: selected, displayName: "Alternate Feishu label" },
      }),
      [404],
    );
    const selection = setupApp({
      context,
      routes: chatThreadConnectorSelectionRoutes,
    })(chatThreadConnectorSelectionContract);
    const thread = { id: feishuThread(execution) };
    const initial = await accept(
      selection.get({ params: thread, headers }),
      [200],
    );
    expect(initial.body).toStrictEqual({
      selections: [],
      selectedConnections: [],
    });
    const change = { target: selected, connectionId: target.sourceId };
    const updated = await accept(
      selection.update({ params: thread, headers, body: change }),
      [200],
    );
    expect(updated.body).toStrictEqual(change);
  },
);

test(
  "feishu-files-history-008 resolves a long Lark attachment key and protects the attached PDF",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(downloadDmFile("lark")).resolves.toBeUndefined();
  },
);

test(
  "chat-event-annotations-002 links the member's message to its Feishu chat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context);
    const execution = await inbox.receive(
      inbox.message("Review the team agenda"),
    );
    const events = await inbox.projected(execution);
    const source = events.flatMap((event) => {
      return event.eventType === "input.prompt" &&
        event.runId === execution.runId
        ? event.userMessage.parts.filter((part) => {
            return part.type === "source" && part.kind === "feishu";
          })
        : [];
    });
    expect(source).toHaveLength(1);
    for (const part of source) {
      if (part.type !== "source" || part.kind !== "feishu" || !part.href) {
        throw new Error("Expected the public Feishu source annotation");
      }
      const href = new URL(part.href);
      expect(href.origin).toBe("https://applink.feishu.cn");
      expect(href.searchParams.get("openChatId")).toBe(inbox.chatId);
    }
    await inbox.finish(execution);
  },
);

async function importPrivateInput(
  platform: FeishuPlatform,
  kind: "image" | "file",
) {
  const inbox = await createFeishuPublicInbox(context, platform, {
    skipPersonalModel: true,
  });
  const bytes =
    kind === "image"
      ? Buffer.from(pngBase64, "base64")
      : Buffer.from(pdfFixture, "utf8");
  const contentType = kind === "image" ? "image/png" : "application/pdf";
  const rawKey =
    kind === "image" ? `img_private_${platform}` : `file_private_${platform}`;
  const uploads = captureIntegrationInputUploads(context);
  const downloads: {
    readonly key: string;
    readonly type: string | null;
    readonly authorization: string | null;
  }[] = [];
  server.use(
    http.get(
      `${inbox.url}/messages/:id/resources/:key`,
      ({ params, request }) => {
        downloads.push({
          key: String(params.key),
          type: new URL(request.url).searchParams.get("type"),
          authorization: request.headers.get("authorization"),
        });
        return new HttpResponse(new Uint8Array(bytes), {
          headers: {
            "content-type": contentType,
            ...(kind === "file"
              ? {
                  "content-disposition":
                    'attachment; filename="quarterly-report.pdf"',
                }
              : {}),
          },
        });
      },
    ),
  );
  const incoming = inbox.message("", {
    type: kind,
    body:
      kind === "image"
        ? { image_key: rawKey }
        : { file_key: rawKey, file_name: "quarterly-report.pdf" },
  });
  const execution = await inbox.receive(incoming);
  expect(downloads).toStrictEqual([
    {
      key: rawKey,
      type: kind,
      authorization: "Bearer annotation-tenant-token",
    },
  ]);
  expect(uploads).toHaveLength(1);
  expect(execution.prompt).toContain("[Web file]");
  expect(execution.prompt).not.toContain(rawKey);
  const fileId = /\[ID\]\s+([\da-f-]{36})/u.exec(execution.prompt)?.[1];
  if (!fileId) {
    throw new Error("Expected the imported canonical Web file ID");
  }
  await expectIntegrationInputPreview(context, {
    actor: inbox.admin,
    fileId,
    contentType,
    bytes,
    uploads,
    okouToken: okouTokenFromExecution(execution),
  });
  await inbox.finish(execution);
}

test(
  "feishu-message-delivery-004 imports a private Feishu image before dispatch and exposes its preview",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      importPrivateInput("feishu", "image"),
    ).resolves.toBeUndefined();
  },
);

test(
  "feishu-message-delivery-005 imports a private Feishu PDF before dispatch and exposes its preview",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(importPrivateInput("feishu", "file")).resolves.toBeUndefined();
  },
);

test(
  "feishu-message-delivery-012 imports a private Lark image before dispatch and exposes its preview",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(importPrivateInput("lark", "image")).resolves.toBeUndefined();
  },
);
