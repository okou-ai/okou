import { cronCheckMailBouncesContract } from "@okouai/api-contracts/contracts/cron";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { cronCheckMailBouncesRoutes } from "../cron-check-mail-bounces";
import {
  CRON_HEADERS,
  REPORT_TYPE,
  bounceCheck,
  checked,
  deliveryStatus,
  gmailBounceThread,
} from "./helpers/mail-bounce";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import {
  createGmailDraftFixture,
  gmailSendApproval,
} from "./helpers/gmail-draft-fixture";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const {
  bdd,
  connectors,
  chats,
  accounts,
  GMAIL,
  base64Url,
  gmailDraftResource,
  mail,
  as,
  connectGmail,
  link,
  linked,
  draftOf,
  mockGmail,
  gmailJson,

  send,
} = createGmailDraftFixture(context);
const selections = createRunConnectorSelectionHelper(context);
const access = createChatConnectorAccessApi(context);
const target = { kind: "builtin", connectorSlug: "google-gmail-mcp" } as const;
const draftId = "r-shared";
const messageId = draftId + "-message";

async function mcpMember(
  options: { expiringRefreshTo?: string; grantedScope?: string } = {},
) {
  const actor = bdd.user();
  await connectors.updateFeatureSwitches(actor, {
    _gmailMcpConnector: true,
    _googleOAuthRemediation: true,
  });
  const mcp = await connectGmail(actor, {
    connectorSlug: target.connectorSlug,
    ...options,
  });
  const { id: threadId } = await chats.createThread(actor, { model: null });
  const linkFrom = (connectionId: string) => {
    return mail.linkDraft({
      headers: as(actor),
      body: { threadId, provider: "gmail", draftId, connectionId },
    });
  };
  return { actor, threadId, mcp, linkFrom };
}

function mockGmailMcp(
  requireApproval = false,
  toRecipients = ["recipient@example.com"],
) {
  const calls: { token: string | null; tool: string; args: unknown }[] = [];
  server.use(
    http.post("https://gmailmcp.googleapis.com/mcp/v1", async ({ request }) => {
      const { id, params } = (await request.json()) as {
        id: string;
        params: {
          name: string;
          arguments: { draftId?: string; messageId?: string };
          requestState?: string;
        };
      };
      calls.push({
        token: request.headers.get("authorization"),
        tool: params.name,
        args: params.arguments,
      });
      if (
        requireApproval &&
        (params.name === "send_message" || params.name === "trash_message") &&
        !params.requestState
      ) {
        return HttpResponse.json({
          id,
          jsonrpc: "2.0",
          result: gmailSendApproval(),
        });
      }
      if (params.name === "trash_message") {
        return HttpResponse.json({
          id,
          jsonrpc: "2.0",
          result:
            params.arguments.messageId === messageId &&
            params.requestState === "google-private-state"
              ? { resultType: "complete", structuredContent: {} }
              : { isError: true },
        });
      }
      const draft = {
        id: draftId,
        messageId,
        threadId: draftId + "-thread",
        subject: "Attachment review",
        toRecipients,
        plaintextBody: "Please review the attachment.",
      };
      return HttpResponse.json({
        id,
        jsonrpc: "2.0",
        result:
          params.arguments.draftId !== draftId
            ? { isError: true, content: [] }
            : {
                structuredContent:
                  params.name === "get_draft"
                    ? draft
                    : { id: "sent", threadId: draft.threadId },
              },
      });
    }),
  );
  return calls;
}

test("links from a Run with only Gmail MCP, then reads and sends the same reviewed revision after the Chat account changes", async () => {
  const { actor, threadId, mcp, linkFrom } = await mcpMember();
  const calls = mockGmailMcp();
  const { mailDraftId, mailDraftUrl } = await selections.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      const response = await accept(
        mail.linkDraft({ headers, body: { threadId, gmailDraftId: draftId } }),
        [200],
      );
      await accept(
        mail.getDraft({
          headers,
          params: { mailDraftId: response.body.mailDraftId },
        }),
        [401, 403],
      );
      await accept(
        mail.listReviewedGmailAttachments({
          headers,
          params: { mailDraftId: response.body.mailDraftId },
          body: { messageId },
        }),
        [401, 403],
      );
      await accept(
        mail.getReviewedGmailAttachment({
          headers,
          params: { mailDraftId: response.body.mailDraftId },
          body: { messageId, file: { filename: "sample.txt" } },
        }),
        [401, 403],
      );
      await accept(
        mail.sendReviewedDraft({
          headers,
          params: { mailDraftId: response.body.mailDraftId },
          body: { messageId },
        }),
        [401, 403],
      );
      return response.body;
    },
  );
  expect(mailDraftUrl).toContain("/mail/drafts/" + mailDraftId);
  expect(
    (await accept(linkFrom(mcp.connectionId), [200])).body.mailDraftId,
  ).toBe(mailDraftId);
  const replacement = await connectGmail(actor, {
    connectorSlug: target.connectorSlug,
    subject: "replacement-" + actor.userId,
    email: "other@example.com",
  });
  await selections.select(actor, threadId, {
    target,
    connectionId: replacement.connectionId,
  });
  await accept(linkFrom(mcp.connectionId), [409]);
  expect((await link(actor, threadId, draftId)).status).toBe(409);

  await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
    provider: "gmail",
    connectorSlug: target.connectorSlug,
    from: "sender@example.com",
    subject: "Attachment review",
    gmailMessageId: messageId,
    detailAvailable: true,
    body: "Please review the attachment.",
    gmailReview: "ready",
    attachments: [],
  });
  expect((await send(actor, mailDraftId)).status).toBe(409);
  const sent = await accept(
    mail.sendReviewedDraft({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId },
    }),
    [200],
  );
  expect(sent.body.mailDraft.status).toBe("sent");
  const token = "Bearer " + mcp.token;
  expect(calls).toStrictEqual([
    { token, tool: "get_draft", args: { draftId, messageFormat: "MINIMAL" } },
    {
      token,
      tool: "get_draft",
      args: { draftId, messageFormat: "FULL_CONTENT" },
    },
    {
      token,
      tool: "get_draft",
      args: { draftId, messageFormat: "METADATA_ONLY" },
    },
    { token, tool: "send_message", args: { draftId } },
  ]);
});

async function linkedMcpAttachment(body?: {
  size: number;
  attachmentId: string;
}) {
  const { actor, mcp, linkFrom } = await mcpMember();
  mockGmailMcp();
  const { mailDraftId } = (await accept(linkFrom(mcp.connectionId), [200]))
    .body;
  const tokens: (string | null)[] = [];
  const draft = gmailDraftResource(draftId);
  server.use(
    http.get(GMAIL + "/drafts/" + draftId, ({ request }) => {
      tokens.push(request.headers.get("authorization"));
      return HttpResponse.json({
        ...draft,
        message: {
          ...draft.message,
          payload: {
            ...draft.message.payload,
            partId: "1",
            filename: "sample.txt",
            body: body ?? draft.message.payload.body,
          },
        },
      });
    }),
  );
  const download = () => {
    return mail.getAttachment({
      headers: as(actor),
      params: { mailDraftId, partId: "1" },
    });
  };
  return { actor, mcp, tokens, download, mailDraftId };
}

test("a clicked Gmail attachment can resume only with the displayed mailbox and message revision", async () => {
  const { actor, tokens, mailDraftId } = await linkedMcpAttachment();
  const params = { mailDraftId };
  const headers = as(actor);
  const list = () => {
    return mail.listReviewedGmailAttachments({
      headers,
      params,
      body: { messageId },
    });
  };
  const file = { filename: "sample.txt", partId: "1" };
  const read = (authorizedConnectionId?: string) => {
    return mail.getReviewedGmailAttachment({
      headers,
      params,
      body: { messageId, file, authorizedConnectionId },
    });
  };
  expect((await accept(list(), [409])).body.connection).toMatchObject({
    account: { intent: "add" },
  });
  expect((await accept(read(), [409])).body.connection).toMatchObject({
    account: { intent: "add" },
  });
  const other = await connectGmail(actor, { subject: "other-" + actor.userId });
  const oauth = await connectGmail(actor);
  await accept(read(other.connectionId), [404]);
  await accept(
    mail.listReviewedGmailAttachments({
      headers,
      params,
      body: { messageId: "old" },
    }),
    [404],
  );
  expect(tokens).toStrictEqual([]);
  const listed = await accept(list(), [200]);
  expect(listed.body.attachments).toMatchObject([file]);
  const loaded = await accept(read(oauth.connectionId), [200]);
  await expect(loaded.body.text()).resolves.toBe(
    "Please review the attachment.",
  );
  expect(loaded.headers.get("Cache-Control")).toContain("no-store");
  expect(tokens).toStrictEqual([
    "Bearer " + oauth.token,
    "Bearer " + oauth.token,
  ]);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
    _gmailMcpConnector: true,
  });
  await accept(read(), [404]);
  await accept(list(), [404]);
  expect(tokens).toHaveLength(2);
});

test("a missing Gmail scope can be reauthorized but an explicit denial cannot", async () => {
  const { actor, mailDraftId, tokens } = await linkedMcpAttachment();
  const { connectionId } = await connectGmail(actor, {
    grantedScope: "openid email",
  });
  const list = () => {
    return mail.listReviewedGmailAttachments({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId },
    });
  };
  const prompt = await accept(list(), [409]);
  expect(prompt.body.connection?.account).toStrictEqual({
    intent: "reconnect",
    connectionId,
  });
  await access.setPolicy(
    actor,
    { target: { kind: "builtin", connectorSlug: "gmail" }, connectionId },
    false,
  );
  await accept(list(), [404]);
  expect(tokens).toStrictEqual([]);
});

test("an external draft edit cannot substitute a file with the same name and part ID", async () => {
  const { actor, mailDraftId } = await linkedMcpAttachment();
  await connectGmail(actor);
  const draft = gmailDraftResource(draftId);
  server.use(
    http.get(GMAIL + "/drafts/" + draftId, () => {
      return HttpResponse.json({
        ...draft,
        message: {
          ...draft.message,
          id: "new-revision",
          payload: {
            ...draft.message.payload,
            filename: "sample.txt",
            partId: "1",
          },
        },
      });
    }),
  );
  const result = await accept(
    mail.getReviewedGmailAttachment({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId, file: { filename: "sample.txt", partId: "1" } },
    }),
    [404],
  );
  expect(result.status).toBe(404);
});

test("only Gmail authorization failure asks to reconnect the same OAuth account", async () => {
  const { actor, mailDraftId } = await linkedMcpAttachment({
    size: 4,
    attachmentId: "abc",
  });
  const oauth = await connectGmail(actor);
  const read = () => {
    return mail.getReviewedGmailAttachment({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId, file: { filename: "sample.txt" } },
    });
  };
  const url = GMAIL + "/messages/" + messageId + "/attachments/abc";
  server.use(
    http.get(url, () => {
      return new HttpResponse(null, { status: 503 });
    }),
  );
  await accept(read(), [503]);
  server.use(
    http.get(url, () => {
      return new HttpResponse(null, { status: 401 });
    }),
  );
  expect((await accept(read(), [409])).body.connection?.account).toStrictEqual({
    intent: "reconnect",
    connectionId: oauth.connectionId,
  });
});

test("sent previews resolve the selected file against the sent message, including duplicate names", async () => {
  const { actor, mailDraftId } = await linkedMcpAttachment();
  const headers = as(actor);
  const params = { mailDraftId };
  await accept(
    mail.sendReviewedDraft({ headers, params, body: { messageId } }),
    [200],
  );
  const oauth = await connectGmail(actor);
  const calls: string[] = [];
  server.use(
    http.get(GMAIL + "/messages/sent", () => {
      return HttpResponse.json({
        id: "sent",
        threadId: draftId + "-thread",
        payload: {
          partId: "",
          mimeType: "multipart/mixed",
          body: {},
          parts: ["1", "2"].map((partId) => {
            return {
              filename: "scan.pdf",
              mimeType: "application/pdf",
              partId,
              body: { size: 3, attachmentId: "scan-" + partId },
            };
          }),
        },
      });
    }),
    http.get(
      GMAIL + "/messages/sent/attachments/:id",
      ({ params: path, request }) => {
        calls.push(String(path.id));
        expect(request.headers.get("authorization")).toBe(
          "Bearer " + oauth.token,
        );
        return HttpResponse.json({ size: 3, data: "UERG" });
      },
    ),
  );
  const read = (partId?: string) => {
    return mail.getReviewedGmailAttachment({
      headers,
      params,
      body: { messageId: "sent", file: { filename: "scan.pdf", partId } },
    });
  };
  await accept(read(), [404]);
  const loaded = await accept(read("2"), [200]);
  await expect(loaded.body.text()).resolves.toBe("PDF");
  expect(calls).toStrictEqual(["scan-2"]);
});

test("under remediation the attachment reader uses only the OAuth grant for the MCP draft owner", async () => {
  const { actor, tokens, download } = await linkedMcpAttachment();
  await accept(download(), [409]);
  const other = await connectGmail(actor, { subject: "other-" + actor.userId });
  await accept(download(), [409]);
  const oauth = await connectGmail(actor);
  const result = await accept(download(), [200]);
  await expect(result.body.text()).resolves.toBe(
    "Please review the attachment.",
  );
  expect(tokens).toStrictEqual(["Bearer " + oauth.token]);
  expect(other.connectionId).not.toBe(oauth.connectionId);
});

test("a previously linked draft uses its bound grant for attachment reads only while remediation is off", async () => {
  const { actor, mcp, tokens, download } = await linkedMcpAttachment({
    size: 4,
    attachmentId: "sample",
  });
  const oauth = await connectGmail(actor);
  server.use(
    http.get(
      GMAIL + "/messages/" + messageId + "/attachments/sample",
      ({ request }) => {
        tokens.push(request.headers.get("authorization"));
        return HttpResponse.json({
          size: 4,
          data: Buffer.from("file").toString("base64url"),
        });
      },
    ),
  );
  for (const enabled of [false, true]) {
    await connectors.updateFeatureSwitches(actor, {
      _googleOAuthRemediation: enabled,
      _gmailMcpConnector: true,
    });
    const result = await accept(download(), [200]);
    await expect(result.body.text()).resolves.toBe("file");
    const token = "Bearer " + (enabled ? oauth.token : mcp.token);
    expect(tokens.splice(0)).toStrictEqual([token, token]);
  }
});

const cron = setupApp({ context, routes: cronCheckMailBouncesRoutes })(
  cronCheckMailBouncesContract,
);

test("bounce checks follow the mailbox owner's remediation setting at each scheduled check", async () => {
  const start = Date.parse("2026-11-04T08:00:00Z");
  mockNow(start);
  const { actor, mcp, linkFrom } = await mcpMember();
  const calls = mockGmailMcp();
  const { mailDraftId } = (await accept(linkFrom(mcp.connectionId), [200]))
    .body;
  const grant = (authorizedConnectionId?: string) => {
    return mail.gmailBounceAccess({
      headers: as(actor),
      params: { mailDraftId },
      body: { sentMessageId: "sent", authorizedConnectionId },
    });
  };
  await accept(grant(), [404]);
  await accept(
    mail.sendReviewedDraft({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId },
    }),
    [200],
  );
  expect(calls.at(-1)).toMatchObject({
    tool: "send_message",
    token: "Bearer " + mcp.token,
  });
  const callsBeforeGrant = calls.length;
  expect((await accept(grant(), [200])).body).toStrictEqual({
    kind: "connect",
    email: "sender@example.com",
    account: { intent: "add" },
  });
  await accept(
    mail.gmailBounceAccess({
      headers: as(bdd.user()),
      params: { mailDraftId },
      body: { sentMessageId: "sent" },
    }),
    [404],
  );
  await accept(
    mail.gmailBounceAccess({
      headers: as(actor),
      params: { mailDraftId },
      body: { sentMessageId: "different" },
    }),
    [404],
  );
  const different = await connectGmail(actor, {
    subject: "other",
    email: "other@example.com",
  });
  await accept(grant(different.connectionId), [404]);
  expect((await accept(grant(), [200])).body.kind).toBe("connect");
  expect(calls).toHaveLength(callsBeforeGrant);
  const tokens: (string | null)[] = [];
  const threadId = draftId + "-thread";
  const { threadMessage } = gmailBounceThread(threadId);
  server.use(
    http.get(GMAIL + "/threads/" + threadId, ({ request }) => {
      tokens.push(request.headers.get("authorization"));
      return HttpResponse.json({
        id: threadId,
        messages: [
          threadMessage("sent", ["SENT"], start, {
            "Message-ID": "<sent@example.com>",
            To: "recipient@example.com",
          }),
        ],
      });
    }),
  );
  const check = () => {
    return bounceCheck(cron.check({ headers: CRON_HEADERS }));
  };
  mockNow(start + 60_000);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, skipped: 1 }));
  expect(tokens).toStrictEqual([]);
  mockNow(start + 10 * 60_000);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
    _gmailMcpConnector: true,
  });
  await accept(grant(), [404]);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, checked: 1 }));
  expect(tokens.splice(0)).toStrictEqual(["Bearer " + mcp.token]);
  mockNow(start + 60 * 60_000);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
    _gmailMcpConnector: false,
  });
  const refreshed = "gmail-oauth-refresh-" + randomUUID();
  const oauth = await connectGmail(actor, { expiringRefreshTo: refreshed });
  expect((await accept(grant(oauth.connectionId), [200])).body).toStrictEqual({
    kind: "ready",
  });
  await accept(grant(different.connectionId), [404]);
  expect((await accept(grant(), [200])).body.kind).toBe("ready");
  expect(tokens).toStrictEqual([]);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, checked: 1 }));
  expect(tokens).toStrictEqual(["Bearer " + refreshed]);
  mockNow(start + 24 * 60 * 60_000);
  await accept(grant(), [404]);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, checked: 1 }));
  expect(tokens).toStrictEqual(["Bearer " + refreshed, "Bearer " + refreshed]);
  expect(
    calls.filter((call) => {
      return call.tool === "send_message";
    }),
  ).toHaveLength(1);
});

async function sendForBounceCheck(recipients?: string[]) {
  const { actor, mcp, linkFrom } = await mcpMember();
  const calls = mockGmailMcp(false, recipients);
  const { mailDraftId } = (await accept(linkFrom(mcp.connectionId), [200]))
    .body;
  await accept(
    mail.sendReviewedDraft({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId },
    }),
    [200],
  );
  const grant = (authorizedConnectionId?: string) => {
    return mail.gmailBounceAccess({
      headers: as(actor),
      params: { mailDraftId },
      body: { sentMessageId: "sent", authorizedConnectionId },
    });
  };
  return { actor, calls, grant };
}

test("after a partial bounce, restoring access only affects the remaining scheduled checks", async () => {
  const start = Date.parse("2026-11-04T08:00:00Z");
  mockNow(start);
  const first = "first@example.com";
  const second = "second@example.com";
  const { actor, calls, grant } = await sendForBounceCheck([first, second]);
  const oauth = await connectGmail(actor);
  const threadId = draftId + "-thread";
  const { threadMessage, bounceReport } = gmailBounceThread(threadId);
  const reports = ["dsn-first"];
  const tokens: (string | null)[] = [];
  server.use(
    http.get(GMAIL + "/threads/" + threadId, ({ request }) => {
      tokens.push(request.headers.get("authorization"));
      return HttpResponse.json({
        id: threadId,
        messages: [
          threadMessage("sent", ["SENT"], start, {
            "Message-ID": "<sent@example.com>",
            To: first + ", " + second,
          }),
          ...reports.map((id) => {
            return threadMessage(id, ["INBOX"], start + 5000, {
              "Content-Type": REPORT_TYPE,
              "In-Reply-To": "<sent@example.com>",
            });
          }),
        ],
      });
    }),
    http.get(GMAIL + "/messages/:id", ({ params }) => {
      const recipient = params.id === "dsn-first" ? first : second;
      return HttpResponse.json(
        bounceReport(String(params.id), {
          data: base64Url(
            deliveryStatus([
              "Final-Recipient: rfc822; " + recipient,
              "Action: failed",
              "Status: 5.1.1",
            ]),
          ),
        }),
      );
    }),
  );
  const check = () => {
    return bounceCheck(cron.check({ headers: CRON_HEADERS }));
  };
  mockNow(start + 60_000);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, bounced: 1 }));
  const gmail = { kind: "builtin", connectorSlug: "gmail" } as const;
  expect((await accept(grant(), [200])).body.kind).toBe("ready");
  await access.applyPermissions(actor, {
    target: gmail,
    mode: "patch",
    grants: [{ permission: "threads.read", action: "deny" }],
  });
  await accept(grant(), [404]);
  mockNow(start + 10 * 60_000);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, skipped: 1 }));
  await access.applyPermissions(actor, {
    target: gmail,
    mode: "replace",
    grants: [],
  });

  // The OAuth fixture returns invalid_grant when the first token expires.
  mockNow(start + 60 * 60_000);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, failed: 1 }));
  expect((await accept(grant(), [200])).body).toStrictEqual({
    kind: "connect",
    email: "sender@example.com",
    account: { intent: "reconnect", connectionId: oauth.connectionId },
  });
  await accept(
    accounts.delete({
      headers: as(actor),
      params: { connectionId: oauth.connectionId },
      body: { target: gmail },
    }),
    [200],
  );
  expect((await accept(grant(), [200])).body).toStrictEqual({
    kind: "connect",
    email: "sender@example.com",
    account: { intent: "add" },
  });
  // Restore access just before the six-hour check. Neither missed check is replayed.
  mockNow(start + (6 * 60 - 1) * 60_000);
  const restored = await connectGmail(actor);
  expect((await accept(grant(restored.connectionId), [200])).body.kind).toBe(
    "ready",
  );
  await expect(check()).resolves.toStrictEqual(checked({}));
  expect(tokens).toStrictEqual(["Bearer " + oauth.token]);

  reports.push("dsn-second");
  mockNow(start + 6 * 60 * 60_000);
  await expect(check()).resolves.toStrictEqual(checked({ due: 1, bounced: 1 }));
  await accept(grant(), [404]);
  mockNow(start + 24 * 60 * 60_000);
  await expect(check()).resolves.toStrictEqual(checked({}));
  expect(tokens).toStrictEqual([
    "Bearer " + oauth.token,
    "Bearer " + restored.token,
  ]);
  expect(
    calls.filter((call) => {
      return call.tool === "send_message";
    }),
  ).toHaveLength(1);
});

test("bounce setup asks to reconnect an insufficient Gmail grant and never bypasses denied mailbox access", async () => {
  const { actor, calls, grant } = await sendForBounceCheck();
  const oauth = await connectGmail(actor, { grantedScope: "" });
  expect((await accept(grant(), [200])).body).toStrictEqual({
    kind: "connect",
    email: "sender@example.com",
    account: { intent: "reconnect", connectionId: oauth.connectionId },
  });
  await access.setPolicy(
    actor,
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      connectionId: oauth.connectionId,
    },
    false,
  );
  await accept(grant(), [404]);
  expect(
    calls.filter((call) => {
      return call.tool === "send_message";
    }),
  ).toHaveLength(1);
});

test("requires the exact Chat connection when Gmail IDs collide across accounts and never probes another grant", async () => {
  const { actor, threadId, mcp, linkFrom } = await mcpMember();
  const legacy = await connectGmail(actor, {
    subject: "legacy-" + actor.userId,
    email: "legacy@example.com",
  });
  const calls = mockGmailMcp();
  const ambiguous = await link(actor, threadId, draftId);
  expect(ambiguous).toMatchObject({
    status: 409,
    body: { error: { message: expect.stringContaining("--connection-id") } },
  });
  await accept(linkFrom(randomUUID()), [409]);
  expect(calls).toStrictEqual([]);
  await accept(
    mail.linkDraft({
      headers: as(actor),
      body: {
        threadId,
        provider: "gmail",
        connectionId: mcp.connectionId,
        draftId: "r-denied",
      },
    }),
    [409],
  );
  expect(calls).toStrictEqual([
    {
      token: "Bearer " + mcp.token,
      tool: "get_draft",
      args: { draftId: "r-denied", messageFormat: "MINIMAL" },
    },
  ]);
  const first = await accept(linkFrom(mcp.connectionId), [200]);
  const second = await accept(linkFrom(legacy.connectionId), [200]);
  expect(first.body.mailDraftId).not.toBe(second.body.mailDraftId);
  await access.setPolicy(
    actor,
    { target, connectionId: mcp.connectionId },
    false,
  );
  await accept(linkFrom(mcp.connectionId), [409]);
  expect(
    calls.map((call) => {
      return call.token;
    }),
  ).toStrictEqual([
    "Bearer " + mcp.token,
    "Bearer " + mcp.token,
    "Bearer " + legacy.token,
  ]);
});

test.each(["send_message", "trash_message"] as const)(
  "never transfers a %s approval to a legacy account with identical draft and message IDs",
  async (toolName) => {
    const submit =
      toolName === "send_message"
        ? mail.sendReviewedDraft
        : mail.trashReviewedDraft;
    const { actor, mcp, linkFrom } = await mcpMember();
    const legacy = await connectGmail(actor, {
      subject: "legacy-" + actor.userId,
      email: "legacy@example.com",
    });
    const calls = mockGmailMcp(true);
    const first = await accept(linkFrom(mcp.connectionId), [200]);
    const other = await accept(linkFrom(legacy.connectionId), [200]);
    const headers = as(actor);
    const prompt = await accept(
      submit({
        headers,
        params: { mailDraftId: first.body.mailDraftId },
        body: { messageId },
      }),
      [202],
    );
    const resume = (mailDraftId: string) => {
      return submit({
        headers,
        params: { mailDraftId },
        body: {
          messageId,
          answer: { requestId: prompt.body.requestId, choice: "ALLOW_ONCE" },
        },
      });
    };
    await accept(resume(other.body.mailDraftId), [400]);
    await accept(resume(first.body.mailDraftId), [200]);
    await accept(resume(first.body.mailDraftId), [409]);
    expect(
      calls.slice(2).map(({ token, tool }) => {
        return [token, tool];
      }),
    ).toStrictEqual([
      ["Bearer " + mcp.token, "get_draft"],
      ["Bearer " + mcp.token, toolName],
      ["Bearer " + mcp.token, "get_draft"],
      ["Bearer " + mcp.token, toolName],
    ]);
  },
);

test("refreshes the standalone Gmail MCP credential for both linking and review", async () => {
  const refreshed = "refreshed-" + randomUUID();
  const { actor, threadId } = await mcpMember({ expiringRefreshTo: refreshed });
  const calls = mockGmailMcp();
  const { mailDraftId } = await linked(actor, threadId, draftId);

  await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
    connectorSlug: target.connectorSlug,
    accessStatus: "ready",
    detailAvailable: true,
  });
  expect(
    calls.map(({ token }) => {
      return token;
    }),
  ).toStrictEqual(["Bearer " + refreshed, "Bearer " + refreshed]);
});

test("rejects an insufficient MCP grant before reading a draft even when legacy Gmail is available", async () => {
  const { actor, mcp, linkFrom } = await mcpMember({ grantedScope: "" });
  await connectGmail(actor);
  const calls = mockGmailMcp();
  await accept(linkFrom(mcp.connectionId), [409]);
  expect(calls).toStrictEqual([]);
});

test("keeps a linked review on its original account when new Gmail MCP connections are disabled", async () => {
  const { actor, threadId, mcp, linkFrom } = await mcpMember();
  const calls = mockGmailMcp();
  const { mailDraftId } = await linked(actor, threadId, draftId);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
    _gmailMcpConnector: false,
  });
  await accept(linkFrom(mcp.connectionId), [409]);
  const legacy = await connectGmail(actor);
  expect((await link(actor, threadId, draftId)).status).toBe(409);

  await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
    connectorSlug: target.connectorSlug,
    detailAvailable: true,
  });
  const second = await accept(linkFrom(legacy.connectionId), [200]);
  expect(second.body.mailDraftId).not.toBe(mailDraftId);
  expect(
    calls.map((call) => {
      return call.token;
    }),
  ).toStrictEqual([
    "Bearer " + mcp.token,
    "Bearer " + mcp.token,
    "Bearer " + legacy.token,
  ]);
});

test("does not substitute legacy credentials after the Gmail MCP grant for the same address is disconnected", async () => {
  const { actor, threadId, mcp, linkFrom } = await mcpMember();
  const legacy = await connectGmail(actor);
  const calls = mockGmailMcp();
  expect((await link(actor, threadId, draftId)).status).toBe(409);
  const { mailDraftId } = (await accept(linkFrom(mcp.connectionId), [200]))
    .body;
  await accept(
    accounts.delete({
      headers: as(actor),
      params: { connectionId: mcp.connectionId },
      body: { target },
    }),
    [200],
  );
  mockGmail(legacy.token, { [draftId]: gmailJson(draftId) });
  await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
    status: "draft",
    accessStatus: "reconnect",
    detailAvailable: false,
  });
  await accept(
    mail.sendReviewedDraft({
      headers: as(actor),
      params: { mailDraftId },
      body: { messageId },
    }),
    [409],
  );
  expect(calls).toHaveLength(1);
});

test.each(["new link", "relink"])(
  "keeps an explicit legacy Gmail %s off a replacement principal at the same address",
  async (mode) => {
    const actor = bdd.user();
    await connectors.updateFeatureSwitches(actor, {
      _gmailMcpConnector: true,
      _googleOAuthRemediation: true,
    });
    const legacy = await connectGmail(actor);
    const { id: threadId } = await chats.createThread(actor, { model: null });
    const calls = mockGmailMcp();
    const original =
      mode === "relink" ? await linked(actor, threadId, draftId) : null;
    await connectGmail(actor, { connectorSlug: target.connectorSlug });
    const { mailDraftId } = (
      await accept(
        mail.linkDraft({
          headers: as(actor),
          body: {
            threadId,
            provider: "gmail",
            draftId,
            connectionId: legacy.connectionId,
          },
        }),
        [200],
      )
    ).body;
    if (original) {
      expect(mailDraftId).toBe(original.mailDraftId);
    }
    await accept(
      accounts.delete({
        headers: as(actor),
        params: { connectionId: legacy.connectionId },
        body: { target: { kind: "builtin", connectorSlug: "gmail" } },
      }),
      [200],
    );
    const replacement = await connectGmail(actor, {
      subject: "replacement-" + actor.userId,
    });
    mockGmail(replacement.token, { [draftId]: gmailJson(draftId) });
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      status: "draft",
      accessStatus: "reconnect",
      detailAvailable: false,
    });
    await accept(
      mail.sendReviewedDraft({
        headers: as(actor),
        params: { mailDraftId },
        body: { messageId },
      }),
      [409],
    );
    expect(calls).toHaveLength(1);
  },
);

test("keeps the legacy flow when remediation is off without sending a previously linked MCP draft through it", async () => {
  const { actor, threadId, mcp, linkFrom } = await mcpMember();
  const calls = mockGmailMcp();
  const { mailDraftId } = await linked(actor, threadId, draftId);
  const legacy = await connectGmail(actor);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
    _gmailMcpConnector: true,
  });
  mockGmail(legacy.token, { [draftId]: gmailJson(draftId) });
  await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
    gmailReview: "ready",
  });
  await accept(
    mail.deleteDraft({ headers: as(actor), params: { mailDraftId } }),
    [409],
  );
  await accept(linkFrom(mcp.connectionId), [409]);
  expect((await link(actor, threadId, draftId)).status).toBe(409);
  const second = await accept(linkFrom(legacy.connectionId), [200]);
  expect(second.body.mailDraftId).not.toBe(mailDraftId);
  expect((await send(actor, mailDraftId)).status).toBe(409);
  const batch = await accept(
    mail.sendDrafts({
      headers: as(actor),
      body: { mailDraftIds: [mailDraftId] },
    }),
    [200],
  );
  expect(batch.body.results[0]?.outcome).toBe("not_started");
  expect(calls).toHaveLength(2);
  await expect(draftOf(actor, second.body.mailDraftId)).resolves.toMatchObject({
    detailAvailable: true,
  });
  await accept(
    mail.deleteDraft({
      headers: as(actor),
      params: { mailDraftId: second.body.mailDraftId },
    }),
    [204],
  );
});
