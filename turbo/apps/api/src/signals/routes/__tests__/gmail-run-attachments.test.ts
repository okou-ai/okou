import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { randomUUID } from "node:crypto";
import { cronCleanupBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { runnersSteerContract } from "@okouai/api-contracts/contracts/runners";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import {
  GMAIL_RUN_FILE_PREFIX,
  gmailAttachmentInputId,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { createBddApi } from "./helpers/api-bdd";
import { cronCleanupBackgroundJobsRoutes } from "../cron-cleanup-background-jobs";
import { gmailRunAttachmentRoutes } from "../gmail-run-attachments";
import { runnersRoutes } from "../runners";
import { webFileUrlRoutes } from "../web-file-url";
import {
  createChatEventsFixture,
  eventBackedContents,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);
const app = setupApp({
  context,
  routes: [
    ...gmailRunAttachmentRoutes,
    ...webFileUrlRoutes,
    ...runnersRoutes,
    ...cronCleanupBackgroundJobsRoutes,
  ],
});
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
const files = app(webFilesContract);
const steer = app(runnersSteerContract);
const cron = app(cronCleanupBackgroundJobsContract);

const { connectGmail } = createGmailDraftFixture(context);
const access = createChatConnectorAccessApi(context);
const messageId = "19a0b123abcde456";
const messageUrl =
  "https://gmail.googleapis.com/gmail/v1/users/me/messages/" + messageId;

async function requestFiles(
  options: {
    enabled?: boolean;
    external?: boolean;
    duplicate?: boolean;
    wrongSender?: boolean;
    oversized?: boolean;
    missing?: boolean;
    regular?: boolean;
    historical?: boolean;
    expired?: boolean;
  } = {},
) {
  const { actor } = await fixture.entitledNativeChatActor();
  await fixture.connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const connectorSlug = options.regular ? "gmail" : "google-gmail-mcp";
  const account = await connectGmail(actor, { connectorSlug });
  const { threadId, runId } = await fixture.sendChatRun(actor, {
    prompt: "Read my invoice",
    model: "claude-fable-5-1",
  });
  const original = await fixture.runExecution(runId);
  if (options.enabled === false) {
    await fixture.connectors.updateFeatureSwitches(actor, {
      _googleOAuthRemediation: false,
    });
  }
  const issued =
    !options.external && !options.historical
      ? await accept(
          actions.create({
            headers: original.sandboxHeaders,
            body: {
              schemaVersion: 1,
              request: {
                actionType: "gmail.attachment",
                arguments: {
                  connectionId: account.connectionId,
                  messageId,
                  sender: "billing@example.com",
                  filenames: ["invoice.pdf", "items.csv"],
                },
              },
            },
          }),
          [201],
        )
      : undefined;
  const sourceUrl =
    issued?.body.url ??
    `${options.external ? "https://example.org" : ""}/chats/${threadId}#gmail-attachment?connectionId=${account.connectionId}&messageId=${messageId}&from=billing%40example.com&file=invoice.pdf&file=items.csv`;
  const body = { decision: "allow_once", sourceUrl } as const;
  const calls: string[] = [];
  let restToken = options.regular ? account.token : null;
  async function authorizeGmail(grantedScope?: string) {
    const oauth = await connectGmail(actor, { grantedScope });
    restToken = oauth.token;
    return oauth;
  }
  server.use(
    http.get(messageUrl, ({ request }) => {
      calls.push("message");
      if (
        !restToken ||
        request.headers.get("authorization") !== "Bearer " + restToken
      ) {
        return new HttpResponse(null, { status: 401 });
      }
      if (options.expired) {
        return HttpResponse.json(
          {
            error: {
              details: [
                {
                  domain: "googleapis.com",
                  reason: "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
                },
              ],
            },
          },
          { status: 403 },
        );
      }
      return HttpResponse.json({
        id: messageId,
        threadId: "thread",
        payload: {
          partId: "",
          mimeType: "multipart/mixed",
          body: { size: 0 },
          headers: [
            {
              name: "From",
              value: options.wrongSender
                ? "other@example.com"
                : "Supplier <billing@example.com>",
            },
          ],
          parts: [
            {
              partId: "1",
              filename: "invoice.pdf",
              mimeType: "application/pdf",
              body: {
                attachmentId: "invoice",
                size: options.oversized ? 26 * 1024 * 1024 : 7,
              },
            },
            {
              partId: "2",
              filename: "items.csv",
              mimeType: "text/csv",
              body: { attachmentId: "items", size: 5 },
            },
            {
              partId: "3",
              filename: options.duplicate ? "invoice.pdf" : "private.pdf",
              mimeType: "application/pdf",
              body: { attachmentId: "private", size: 7 },
            },
          ],
        },
      });
    }),
    http.get(messageUrl + "/attachments/:id", ({ request, params }) => {
      const value = String(params.id);
      calls.push(value);
      if (
        !restToken ||
        request.headers.get("authorization") !== "Bearer " + restToken ||
        (options.missing && value === "items")
      ) {
        return new HttpResponse(null, { status: 404 });
      }
      return HttpResponse.json({
        size: value.length,
        data: Buffer.from(value).toString("base64url"),
      });
    }),
  );
  await fixture.webhooks.requestAgentEvents(
    {
      runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: {
            content: [
              {
                type: "text",
                text: `Please review the invoice.\n\n[Review attachments](${sourceUrl})`,
              },
            ],
          },
        },
      ],
    },
    original.sandboxHeaders,
    [200],
  );
  const page = await fixture.chat.listThreadEvents(actor, threadId);
  const reply = eventBackedContents(page.events, runId)[0]!;
  const params = { threadId, sourceEventId: issued?.body.actionId ?? reply.id };
  const headers = fixture.sessionHeaders(actor);
  const storage = fixture.mockPiObjectStore();
  return {
    actor,
    account,
    authorizeGmail,
    body,
    calls,
    storage,
    params,
    headers,
    threadId,
    runId,
    original,
  };
}

async function cleanup() {
  await accept(
    cron.cleanup({
      headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
    }),
    [200],
  );
}

test("an inactive handoff or a different user cannot stage a file", async () => {
  const { actor, body, calls, storage, params, headers, runId, original } =
    await requestFiles({ enabled: false });
  await accept(files.gmailAttachmentAccess({ headers, params }), [404]);
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params,
      body,
    }),
    [404],
  );
  await fixture.connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const other = createBddApi(context).user();
  await fixture.connectors.updateFeatureSwitches(other, {
    _googleOAuthRemediation: true,
  });
  await accept(
    files.continueWithGmailAttachments({
      headers: fixture.sessionHeaders(other),
      params,
      body,
    }),
    [404],
  );
  expect(calls).toStrictEqual([]);
  expect(storage.size).toBe(0);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test.each([{ external: true }, { historical: true }])(
  "a historical fragment cannot trigger a Gmail download (%j)",
  async (options) => {
    const { body, calls, storage, params, headers, runId, original } =
      await requestFiles(options);
    await accept(
      files.continueWithGmailAttachments({
        headers,
        params,
        body,
      }),
      [404],
    );
    expect(calls).toStrictEqual([]);
    expect(storage.size).toBe(0);
    await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
      lastEventSequence: 0,
    });
  },
);

test("a denied Chat account cannot resolve attachments", async () => {
  const { actor, account, body, calls, params, headers, runId, original } =
    await requestFiles();
  await access.setPolicy(
    actor,
    {
      target: { kind: "builtin", connectorSlug: "google-gmail-mcp" },
      connectionId: account.connectionId,
    },
    false,
  );
  await accept(
    files.continueWithGmailAttachments({ headers, params, body }),
    [409],
  );
  expect(calls).toStrictEqual([]);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test.each(["missing scope", "provider rejection"])(
  "requests the exact Gmail OAuth reconnect after %s",
  async (reason) => {
    const expired = reason === "provider rejection";
    const { authorizeGmail, params, headers, calls, storage, runId, original } =
      await requestFiles({ expired });
    const oauth = await authorizeGmail(expired ? undefined : "openid email");
    const connect = {
      kind: "connect",
      email: "sender@example.com",
      account: { intent: "reconnect", connectionId: oauth.connectionId },
    };
    const check = () => {
      return accept(files.gmailAttachmentAccess({ headers, params }), [200]);
    };
    expect((await check()).body).toStrictEqual(
      expired ? { kind: "ready" } : connect,
    );
    expect(calls).toStrictEqual([]);
    expect(
      (
        await accept(
          actions.decide({
            params: { actionId: params.sourceEventId },
            headers,
            body: { choice: "continue" },
          }),
          [409],
        )
      ).body.error.code,
    ).toBe("GMAIL_CONNECTION_REQUIRED");
    expect((await check()).body).toStrictEqual(connect);
    expect(calls).toStrictEqual(expired ? ["message"] : []);
    expect(storage.size).toBe(0);
    await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
      lastEventSequence: 0,
    });
  },
);

test("a temporary Gmail token refresh outage does not ask the user to authorize again", async () => {
  const { actor, params, headers, body, calls, storage, runId, original } =
    await requestFiles();
  await connectGmail(actor, { expiringRefreshTo: "unused-token" });
  server.use(
    http.post("https://oauth2.googleapis.com/token", () => {
      return HttpResponse.json(
        { error: "temporarily_unavailable" },
        { status: 503 },
      );
    }),
  );
  await accept(
    files.continueWithGmailAttachments({ params, headers, body }),
    [503],
  );
  const outage = await accept(
    actions.decide({
      params: { actionId: params.sourceEventId },
      headers,
      body: { choice: "continue" },
    }),
    [409],
  );
  expect(outage.body.error.code).toBe("PROVIDER_UNAVAILABLE");
  expect(calls).toStrictEqual([]);
  expect(storage.size).toBe(0);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test("an explicitly disabled Gmail OAuth account cannot be reactivated by the card", async () => {
  const {
    actor,
    authorizeGmail,
    params,
    headers,
    body,
    calls,
    runId,
    original,
  } = await requestFiles();
  const oauth = await authorizeGmail();
  await access.setPolicy(
    actor,
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      connectionId: oauth.connectionId,
    },
    false,
  );
  await accept(files.gmailAttachmentAccess({ params, headers }), [409]);
  await accept(
    files.continueWithGmailAttachments({ params, headers, body }),
    [409],
  );
  expect(calls).toStrictEqual([]);
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
});

test.each(["duplicate", "wrongSender", "oversized", "missing"])(
  "a %s attachment request cannot queue a partial input",
  async (reason) => {
    const {
      actor,
      body,
      calls,
      storage,
      params,
      headers,
      threadId,
      runId,
      original,
    } = await requestFiles({ [reason]: true, regular: true });
    await accept(
      files.continueWithGmailAttachments({ headers, params, body }),
      [409],
    );
    expect(calls).toStrictEqual(
      reason === "missing" ? ["message", "invoice", "items"] : ["message"],
    );
    expect(storage.size).toBe(0);
    const events = await fixture.chat.listThreadEvents(actor, threadId);
    expect(
      events.events.map((event) => {
        return event.id;
      }),
    ).not.toContain(gmailAttachmentInputId(threadId, params.sourceEventId));
    await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
      lastEventSequence: 0,
    });
  },
);

test("approval after completion resumes the same chat once with the requested Gmail files", async () => {
  const { actor, calls, params, headers, threadId, runId, original } =
    await requestFiles({ regular: true });
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
  expect(calls).toStrictEqual([]);
  const action = { params: { actionId: params.sourceEventId }, headers };
  const preview = await accept(actions.get(action), [200]);
  expect(preview.body.dialog.actions).toStrictEqual([{ id: "continue" }]);
  const submit = () => {
    return accept(
      actions.decide({ ...action, body: { choice: "continue" } }),
      [200],
    );
  };
  expect((await submit()).body).toMatchObject({
    status: "approved",
    continued: true,
  });

  const inputId = gmailAttachmentInputId(threadId, params.sourceEventId);
  const resumed = await fixture.waitForThreadMessages(
    actor,
    threadId,
    (events) => {
      return events.some((event) => {
        return event.revokesEventId === inputId;
      });
    },
  );
  const claim = resumed.events.find((event) => {
    return event.revokesEventId === inputId;
  });
  if (!claim?.runId) {
    throw new Error("Expected a fresh run to claim the Gmail input");
  }
  expect(claim.runId).not.toBe(runId);
  const next = await fixture.runExecution(claim.runId);
  expect(next.execution.prompt).toContain("[Web file] invoice.pdf");
  expect(next.execution.prompt).toContain("[Web file] items.csv");
  expect(next.execution.prompt).not.toContain("private.pdf");
  await fixture.completeChatRunOk(claim.runId, next.sandboxHeaders);
  expect((await submit()).body.status).toBe("approved");
  expect(calls).toStrictEqual(["message", "invoice", "items"]);
});

test("one approved card queues an isolated file input, even when the original run is live", async () => {
  const {
    actor,
    authorizeGmail,
    body,
    calls,
    storage,
    params,
    headers,
    threadId,
    runId,
    original,
  } = await requestFiles();
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params: { ...params, sourceEventId: randomUUID() },
      body,
    }),
    [404],
  );
  await accept(
    files.continueWithGmailAttachments({
      headers,
      params,
      body: {
        ...body,
        sourceUrl: body.sourceUrl + "x",
      },
    }),
    [404],
  );
  const agentToken = okouTokenFromExecution(original.execution);
  await accept(
    files.continueWithGmailAttachments({
      headers: { authorization: `Bearer ${agentToken}` },
      params,
      body,
    }),
    [401, 403],
  );
  expect(calls).toStrictEqual([]);
  expect(storage.size).toBe(0);
  await accept(
    files.gmailAttachmentAccess({
      headers: { authorization: "Bearer " + agentToken },
      params,
    }),
    [401, 403],
  );
  // A different Google subject, even one with the same email, cannot grant
  // access. Adding the correct non-default account must be sufficient.
  const other = await connectGmail(actor, { subject: "other-" + actor.userId });
  const connect = {
    kind: "connect",
    email: "sender@example.com",
    account: { intent: "add" },
  };
  expect(
    (await accept(files.gmailAttachmentAccess({ headers, params }), [200]))
      .body,
  ).toStrictEqual(connect);
  expect(
    (
      await accept(
        files.continueWithGmailAttachments({ headers, params, body }),
        [200],
      )
    ).body,
  ).toStrictEqual(connect);
  const oauth = await authorizeGmail();
  await accept(
    actions.decide({
      headers,
      params: { actionId: params.sourceEventId },
      body: { choice: "continue", authorizedConnectionId: other.connectionId },
    }),
    [409],
  );
  expect(
    (await accept(files.gmailAttachmentAccess({ headers, params }), [200]))
      .body,
  ).toStrictEqual({ kind: "ready" });
  expect(calls).toStrictEqual([]);
  expect(storage.size).toBe(0);
  const approved = () => {
    return actions.decide({
      headers,
      params: { actionId: params.sourceEventId },
      body: { choice: "continue", authorizedConnectionId: oauth.connectionId },
    });
  };
  context.mocks.runnerControl.mockClear();
  expect((await accept(approved(), [200])).body.status).toBe("approved");
  expect((await accept(approved(), [200])).body.status).toBe("approved");
  expect(context.mocks.runnerControl).toHaveBeenCalledWith("active-input", {
    runIds: [runId],
  });
  expect(calls).toStrictEqual(["message", "invoice", "items"]);
  const inputId = gmailAttachmentInputId(threadId, params.sourceEventId);
  const queued = await fixture.chat.listThreadEvents(actor, threadId);
  const pending = queued.events.find((event) => {
    return event.id === inputId;
  });
  if (pending?.eventType !== "input.prompt") {
    throw new Error("Expected the approved input to be queued");
  }
  const parts = pending.userMessage.parts.filter((part) => {
    return part.type === "file";
  });
  expect(
    parts.map((part) => {
      return part.filenameSnapshot;
    }),
  ).toStrictEqual(["invoice.pdf", "items.csv"]);
  const fileId = parts[0]!.fileId;
  const key = `${env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")}/private-artifacts/gmail-inputs/${fileId.slice(GMAIL_RUN_FILE_PREFIX.length)}`;
  expect(storage.get(key)?.toString()).toBe("invoice");
  expect(
    [...storage.keys()].filter((path) => {
      return path.includes("/gmail-inputs/");
    }),
  ).toHaveLength(2);
  const query = { file_id: fileId };
  await accept(files.fileUrl({ headers, query }), [404]);
  const firstToken = okouTokenFromExecution(original.execution);
  await accept(
    files.fileUrl({
      headers: { authorization: `Bearer ${firstToken}` },
      query,
    }),
    [404],
  );
  const poll = await accept(
    steer.next({ headers: original.sandboxHeaders, params: { runId } }),
    [200],
  );
  expect(poll.body.input).toBeNull();
  await accept(
    steer.steered({
      headers: original.sandboxHeaders,
      params: { runId, eventId: inputId },
      body: {},
    }),
    [404],
  );
  await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
    lastEventSequence: 0,
  });
  const resumed = await fixture.waitForThreadMessages(
    actor,
    threadId,
    (events) => {
      return events.some((event) => {
        return event.revokesEventId === inputId;
      });
    },
  );
  const followups = resumed.events.filter((event) => {
    return event.revokesEventId === inputId;
  });
  expect(followups).toHaveLength(1);
  const nextId = followups[0]!.runId!;
  expect(nextId).not.toBe(runId);
  const next = await fixture.runExecution(nextId);
  expect(next.execution.prompt).toContain(
    `[Web file] invoice.pdf (application/pdf)\n   [ID] ${fileId}`,
  );
  expect(next.execution.prompt).toContain(
    "Continue with these Gmail attachments for this run only.",
  );
  const token = okouTokenFromExecution(next.execution);
  const read = () => {
    return files.fileUrl({
      headers: { authorization: `Bearer ${token}` },
      query,
    });
  };
  const download = await accept(read(), [200]);
  expect(download.body.publicUrl).toBeNull();
  expect(Date.parse(download.body.expiresAt) - now()).toBeLessThanOrEqual(
    60_000,
  );
  mockNow(now() + 10 * 60 * 1000);
  await cleanup();
  expect(storage.has(key)).toBeTruthy();
  await fixture.completeChatRunOk(nextId, next.sandboxHeaders);
  await accept(read(), [401, 403, 404]);
  await cleanup();
  expect(storage.has(key)).toBeFalsy();
});
