import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { mailRoutes } from "../mail";
import {
  createGmailDraftFixture,
  gmailConnectTimeout,
  gmailSendApproval,
} from "./helpers/gmail-draft-fixture";

const context = testContext();
const raw = setupRawAppRequest({ context, routes: mailRoutes });
const { as, connectors, mail, linked, gmailMember, listThread } =
  createGmailDraftFixture(context);
const draftId = "draft-id";
const messageId = "draft-revision";
const threadId = "thread-id";
const draft = {
  id: draftId,
  messageId,
  threadId,
  subject: "Review",
  toRecipients: ["person@example.com"],
  ccRecipients: ["cc@example.com"],
  bccRecipients: ["bcc@example.com"],
  plaintextBody: "Message body",
  htmlBody: "<p>Message body</p>",
} as const;
const complete = (structuredContent: object) => {
  return {
    resultType: "complete",
    structuredContent,
  };
};
interface Tool {
  name: string;
  arguments: { messageId?: string; draftId?: string; messageFormat?: string };
  requestState?: string;
  inputResponses?: {
    approval_choice: { content: { approval_choice: string } };
  };
}
async function reviewMailbox(
  respond: (tool: Tool) => object | Promise<object>,
) {
  const { actor, gmail, thread } = await gmailMember();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const calls: Tool[] = [];
  const rest: string[] = [];
  server.use(
    http.all("https://gmail.googleapis.com/*", ({ request }) => {
      rest.push(request.url);
      return HttpResponse.error();
    }),
    http.post("https://gmailmcp.googleapis.com/mcp/v1", async ({ request }) => {
      const { id, params } = (await request.json()) as {
        id: string;
        params: Tool;
      };
      expect(request.headers.get("authorization")).toBe(
        "Bearer " + gmail.token,
      );
      expect(request.headers.get("mcp-method")).toBe("tools/call");
      expect(request.headers.get("mcp-name")).toBe(params.name);
      calls.push(params);
      const result =
        calls.length === 1 ? complete(draft) : await respond(params);
      return result instanceof Response
        ? result
        : HttpResponse.json({ id, jsonrpc: "2.0", result });
    }),
  );
  const { mailDraftId } = await linked(actor, thread.id, draftId);
  const headers = as(actor);
  const params = { mailDraftId };
  const input = (
    requestId?: string,
    choice = "ALLOW_ONCE",
    revision = messageId,
  ) => {
    return {
      headers: as(actor),
      params,
      body: {
        messageId: revision,
        ...(requestId ? { answer: { requestId, choice } } : {}),
      },
    };
  };
  return {
    actor,
    thread,
    calls,
    rest,
    headers,
    params,
    input,
    get: () => {
      return mail.getDraft({ headers: as(actor), params });
    },
    read: (requestId?: string, choice?: string) => {
      return mail.readReviewedDraft(input(requestId, choice));
    },
    trash: (requestId?: string, choice?: string) => {
      return mail.trashReviewedDraft(input(requestId, choice));
    },
  };
}

test("keeps Gmail attachments out of batch headers and scoped to each full message", async () => {
  const box = await reviewMailbox(({ name }) => {
    if (name === "send_message") {
      return complete({ id: "sent-id", threadId });
    }
    if (name === "get_message") {
      return complete({
        id: "sent-id",
        threadId,
        plaintextBody: "This is the email",
        attachments: [
          {
            id: "a",
            partId: "1",
            filename: "bill.pdf",
            mimeType: "application/pdf",
          },
        ],
        attachmentIds: ["a", "b"],
      });
    }
    return complete({ ...draft, attachments: [{ filename: "estimate.pdf" }] });
  });
  const { headers, params, thread } = box;
  const batch = await accept(
    mail.createBatch({
      headers,
      body: {
        threadId: thread.id,
        mailDraftIds: [params.mailDraftId],
        title: "Review",
      },
    }),
    [200],
  );
  const response = await raw(
    "/api/mail/batches/" + batch.body.batchId + "/review",
    {
      method: "GET",
      headers: { ...headers, accept: "application/x-ndjson" },
    },
  );
  if (!(response.body instanceof ReadableStream)) {
    throw new Error("Missing batch stream");
  }
  const line = await new Response(response.body).text();
  expect(JSON.parse(line)).toMatchObject({
    draft: {
      gmailMessageId: messageId,
      gmailReview: "ready",
      to: draft.toRecipients,
      cc: draft.ccRecipients,
      bcc: draft.bccRecipients,
    },
  });
  expect(line).not.toContain(draft.plaintextBody);
  expect(line).not.toContain("estimate.pdf");
  const preview = await accept(box.get(), [200]);
  expect(preview.body.mailDraft).toMatchObject({
    attachments: [],
    gmailReview: "ready",
    body: draft.plaintextBody,
    bodyHtml: draft.htmlBody,
    gmailAttachmentMetadata: [{ filename: "estimate.pdf" }],
  });
  const receipt = await accept(mail.sendReviewedDraft(box.input()), [200]);
  expect(receipt.body.mailDraft).not.toHaveProperty("gmailAttachmentMetadata");
  const sent = await accept(box.get(), [200]);
  expect(sent.body.mailDraft).toMatchObject({
    status: "sent",
    body: "This is the email",
    attachments: [],
    gmailAttachmentMetadata: [
      { filename: "bill.pdf", partId: "1" },
      { id: "b" },
    ],
  });
  expect(
    box.calls.map(({ name, arguments: args }) => {
      return [name, args];
    }),
  ).toStrictEqual([
    ["get_draft", { draftId, messageFormat: "MINIMAL" }],
    ["get_draft", { draftId, messageFormat: "MINIMAL" }],
    ["get_draft", { draftId, messageFormat: "FULL_CONTENT" }],
    ["get_draft", { draftId, messageFormat: "METADATA_ONLY" }],
    ["send_message", { draftId }],
    ["get_message", { messageId: "sent-id", messageFormat: "FULL_CONTENT" }],
  ]);
  expect(box.rest).toStrictEqual([]);
});

test("recognizes a body-only Gmail draft when the full preview omits attachment fields", async () => {
  const bodyOnly = {
    id: draftId,
    threadId,
    messageId,
    raw: "U3ViamVjdDogUmV2aWV3DQoNCk1lc3NhZ2UgYm9keQ",
  };
  const box = await reviewMailbox((tool) => {
    return complete(tool.arguments.messageFormat === "RAW" ? bodyOnly : draft);
  });
  const preview = await accept(box.get(), [200]);
  expect(preview.body.mailDraft).toMatchObject({
    status: "draft",
    gmailMessageId: messageId,
    gmailAttachmentMetadata: [],
    body: draft.plaintextBody,
    bodyHtml: draft.htmlBody,
  });
  expect(JSON.stringify(preview.body)).not.toContain(bodyOnly.raw);
  expect(
    box.calls.map((tool) => {
      return tool.arguments;
    }),
  ).toStrictEqual([
    { draftId, messageFormat: "MINIMAL" },
    { draftId, messageFormat: "FULL_CONTENT" },
    { draftId, messageFormat: "RAW" },
  ]);
  expect(box.rest).toStrictEqual([]);
});

test.each([
  ["an unsupported MIME structure", { isError: true }],
  [
    "a different revision",
    complete({ ...draft, messageId: "edited", raw: "body" }),
  ],
  ["an incomplete response", complete(draft)],
  [
    "conflicting file IDs",
    complete({ ...draft, raw: "body", attachmentIds: ["file"] }),
  ],
  ["a new approval", gmailSendApproval()],
] as const)(
  "keeps Gmail attachment lookup available for %s",
  async (_, response) => {
    const box = await reviewMailbox((tool) => {
      return tool.arguments.messageFormat === "RAW"
        ? response
        : complete(draft);
    });
    const preview = await accept(box.get(), [200]);
    expect(preview.body.mailDraft).toMatchObject({
      gmailReview: "ready",
      gmailMessageId: messageId,
      body: draft.plaintextBody,
    });
    expect(preview.body.mailDraft).not.toHaveProperty(
      "gmailAttachmentMetadata",
    );
    expect(box.rest).toStrictEqual([]);
  },
);

test("preserves explicit empty Gmail lists for a draft, send and reopen", async () => {
  const box = await reviewMailbox(({ name }) => {
    return complete(
      name === "get_draft"
        ? { ...draft, attachments: [] }
        : { id: "sent-id", threadId, attachments: [], attachmentIds: [] },
    );
  });
  const preview = await accept(box.get(), [200]);
  expect(preview.body.mailDraft).toMatchObject({
    status: "draft",
    gmailAttachmentMetadata: [],
  });
  const receipt = await accept(mail.sendReviewedDraft(box.input()), [200]);
  const reopened = await accept(box.get(), [200]);
  for (const response of [receipt, reopened]) {
    expect(response.body.mailDraft).toMatchObject({
      status: "sent",
      sentGmailMessageId: "sent-id",
      gmailAttachmentMetadata: [],
    });
  }
  expect(box.rest).toStrictEqual([]);
});

test("retains IDs even when Gmail omits attachment names or reports an empty list", async () => {
  const box = await reviewMailbox(({ name }) => {
    if (name === "get_draft") {
      return complete({ ...draft, attachments: [], attachmentIds: ["file"] });
    }
    return complete({ id: "sent-id", threadId });
  });
  const preview = await accept(box.get(), [200]);
  expect(preview.body.mailDraft).toMatchObject({
    gmailAttachmentMetadata: [{ id: "file" }],
  });
  await accept(mail.sendReviewedDraft(box.input()), [200]);
  const reopened = await accept(box.get(), [200]);
  expect(reopened.body.mailDraft).not.toHaveProperty("gmailAttachmentMetadata");
});

test.each(["draft", "sent"])(
  "resumes a %s read only for that operation and consumes denial once",
  async (status) => {
    const sent = status === "sent";
    const box = await reviewMailbox((tool) => {
      if (tool.name === "send_message") {
        return complete({ id: "sent-id", threadId });
      }
      if (tool.arguments.messageFormat === "METADATA_ONLY") {
        return complete(draft);
      }
      return tool.requestState
        ? complete(
            sent
              ? { id: "sent-id", threadId, plaintextBody: "Granted" }
              : { ...draft, plaintextBody: "Granted" },
          )
        : gmailSendApproval();
    });
    if (sent) {
      await accept(mail.sendReviewedDraft(box.input()), [200]);
    }
    const preview = await accept(box.get(), [200]);
    expect(preview.body.mailDraft).toMatchObject({
      gmailReview: "approval",
      detailAvailable: false,
      body: "",
    });
    const challenge = await accept(box.read(), [202]);
    expect(JSON.stringify(challenge.body)).not.toContain(
      "google-private-state",
    );
    if (!sent) {
      await accept(box.trash(challenge.body.requestId), [400]);
      await accept(
        mail.sendReviewedDraft(box.input(challenge.body.requestId)),
        [400],
      );
    }
    await accept(box.read(challenge.body.requestId, "DENY_ONCE"), [204]);
    await accept(box.read(challenge.body.requestId), [400]);
    const again = await accept(box.read(), [202]);
    const result = await accept(box.read(again.body.requestId), [200]);
    expect(result.body.mailDraft.body).toBe("Granted");
    expect(box.calls.at(-1)).toMatchObject({
      name: sent ? "get_message" : "get_draft",
      requestState: "google-private-state",
      arguments: sent
        ? { messageId: "sent-id", messageFormat: "FULL_CONTENT" }
        : { draftId, messageFormat: "FULL_CONTENT" },
    });
    expect(box.rest).toStrictEqual([]);
  },
);

const missingDraft = {
  isError: true,
  content: [{ type: "text", text: "The requested draft could not be found." }],
} as const;

test("an externally removed Gmail draft keeps a disabled card and leaves the active mail list", async () => {
  const box = await reviewMailbox(() => {
    return missingDraft;
  });
  const preview = await accept(box.get(), [200]);
  expect(preview.body.mailDraft).toMatchObject({
    status: "deleted",
    subject: draft.subject,
    detailAvailable: false,
    body: "",
  });
  const reloaded = await accept(box.get(), [200]);
  expect(reloaded.body.mailDraft).toStrictEqual(preview.body.mailDraft);
  const list = await listThread(box.actor, box.thread.id);
  expect(list.body).toStrictEqual({ mails: [] });
  expect(
    box.calls.map((call) => {
      return call.arguments.messageFormat;
    }),
  ).toStrictEqual(["MINIMAL", "FULL_CONTENT"]);
  expect(box.rest).toStrictEqual([]);
});

test.each(["before", "during"])(
  "a preview started %s a send returns the receipt when the draft is gone",
  async (order) => {
    const sending = createDeferredPromise<void>(context.signal);
    const previewStarted = createDeferredPromise<void>(context.signal);
    const releasePreview = createDeferredPromise<void>(context.signal);
    const box = await reviewMailbox(async (tool) => {
      if (tool.name === "send_message") {
        sending.resolve();
        await previewStarted.promise;
        return complete({
          id: "sent-id",
          threadId: "sent-thread",
          subject: "Sent subject",
        });
      }
      if (tool.arguments.messageFormat === "METADATA_ONLY") {
        return complete(draft);
      }
      previewStarted.resolve();
      await releasePreview.promise;
      return missingDraft;
    });
    const inFlight =
      order === "during" ? mail.sendReviewedDraft(box.input()) : undefined;
    if (inFlight) {
      await sending.promise;
    }
    const pending = box.get();
    await previewStarted.promise;
    const sent = await accept(
      inFlight ?? mail.sendReviewedDraft(box.input()),
      [200],
    );
    releasePreview.resolve();
    const preview = await accept(pending, [200]);
    expect(preview.body.mailDraft).toMatchObject({
      status: "sent",
      sentGmailMessageId: "sent-id",
      gmailThreadId: "sent-thread",
      subject: "Sent subject",
      updatedAt: sent.body.mailDraft.updatedAt,
      detailAvailable: false,
    });
  },
);

test.each(["missing", "timeout", 429, 503])(
  "retains the confirmed sent card when the sent preview fails (%s)",
  async (failure) => {
    const message = { id: "sent-id", threadId, subject: "Sent subject" };
    let available = false;
    const box = await reviewMailbox(({ name }) => {
      if (name === "send_message") {
        return complete(message);
      }
      if (name !== "get_message") {
        return complete(draft);
      }
      if (available) {
        return complete({ ...message, plaintextBody: "Sent body" });
      }
      if (typeof failure === "number") {
        return new HttpResponse(null, { status: failure });
      }
      return failure === "timeout"
        ? gmailConnectTimeout()
        : {
            isError: true,
            content: [
              { type: "text", text: "Requested entity was not found." },
            ],
          };
    });
    const sent = await accept(mail.sendReviewedDraft(box.input()), [200]);
    const receipt = {
      status: "sent",
      sentGmailMessageId: message.id,
      sentAt: sent.body.mailDraft.sentAt,
      subject: message.subject,
    };
    const preview = await accept(box.get(), [200]);
    expect(preview.body.mailDraft).toMatchObject({
      ...receipt,
      detailAvailable: false,
      body: "",
    });
    available = true;
    const recovered = await accept(box.get(), [200]);
    expect(recovered.body.mailDraft).toMatchObject({
      ...receipt,
      detailAvailable: true,
      body: "Sent body",
    });
  },
);

test.each([401, 403])(
  "shows the reconnect card on confirmed Gmail MCP authorization loss (%i)",
  async (status) => {
    const box = await reviewMailbox(() => {
      return status === 401
        ? new HttpResponse(null, { status })
        : HttpResponse.json(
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
            { status },
          );
    });
    const preview = await accept(box.get(), [200]);
    expect(preview.body.mailDraft).toMatchObject({
      status: "draft",
      accessStatus: "reconnect",
      reconnectConnectionId: expect.any(String),
      detailAvailable: false,
    });
  },
);

test("a Gmail MCP preview timeout allows an explicit retry of the same draft", async () => {
  const replies = [gmailConnectTimeout()];
  const box = await reviewMailbox(() => {
    return replies.shift() ?? complete(draft);
  });
  const timeout = await accept(box.get(), [409]);
  expect(timeout.body.error.code).toBe("GMAIL_DRAFT_READ_TIMEOUT");
  const retried = await accept(box.get(), [200]);
  expect(retried.body.mailDraft).toMatchObject({
    status: "draft",
    gmailReview: "ready",
    detailAvailable: true,
  });
});

test("reads fail closed for revoked grants, tool errors and mismatched resources", async () => {
  const replies = [
    new HttpResponse(null, { status: 429 }),
    new HttpResponse(null, { status: 503 }),
    new HttpResponse(null, { status: 403 }),
    new HttpResponse(
      new ReadableStream({
        start(controller) {
          controller.error(new TypeError("Interrupted response"));
        },
      }),
      { status: 403 },
    ),
    new HttpResponse(null, { status: 404 }),
    { ...missingDraft, resultType: "input_required" },
    { ...missingDraft, structuredContent: draft },
    { isError: true, content: [{ type: "text", text: "Access denied." }] },
    { isError: true },
    complete({ ...draft, id: "other" }),
    complete({ ...draft, messageId: "" }),
    complete({ ...draft, threadId: "other" }),
    complete({ ...draft, sender: "invalid" }),
    complete({ ...draft, toRecipients: ["invalid"] }),
  ];
  const box = await reviewMailbox(() => {
    return replies.shift() ?? complete(draft);
  });
  const count = replies.length;
  for (let i = 0; i < count; i++) {
    await accept(box.get(), [409]);
  }
  await accept(box.get(), [200]);
  expect(box.rest).toStrictEqual([]);
});

test("trashes only the bound draft message after restoring and consuming a one-time decision", async () => {
  const box = await reviewMailbox((tool) => {
    if (tool.name === "get_draft") {
      return complete(draft);
    }
    if (!tool.requestState) {
      return gmailSendApproval();
    }
    return tool.inputResponses?.approval_choice.content.approval_choice ===
      "DENY_ONCE"
      ? { isError: true }
      : complete({});
  });
  const { headers, params } = box;
  await accept(mail.deleteDraft({ headers, params }), [409]);
  const first = await accept(box.trash(), [202]);
  expect((await accept(box.trash(), [202])).body).toStrictEqual(first.body);
  await accept(box.trash(first.body.requestId, "ALLOW_TOOL_ALWAYS"), [400]);
  await accept(box.read(first.body.requestId), [400]);
  await accept(box.trash(first.body.requestId, "DENY_ONCE"), [204]);
  await accept(box.trash(first.body.requestId), [400]);
  const expired = await accept(box.trash(), [202]);
  mockNow(now() + 601_000);
  await accept(box.trash(expired.body.requestId), [400]);
  const next = await accept(box.trash(), [202]);
  const result = await accept(box.trash(next.body.requestId), [200]);
  expect(result.body.mailDraft).toMatchObject({
    status: "deleted",
    gmailReview: "trashed",
  });
  expect((await accept(box.get(), [200])).body.mailDraft.gmailReview).toBe(
    "trashed",
  );
  await accept(box.trash(next.body.requestId), [409]);
  const writes = box.calls.filter((call) => {
    return call.name !== "get_draft";
  });
  expect(writes).toHaveLength(5);
  for (const write of writes) {
    expect(write.name).toBe("trash_message");
    expect(write.arguments).toStrictEqual({ messageId });
  }
  expect(writes.at(-1)).toMatchObject({ requestState: "google-private-state" });
  expect(box.rest).toStrictEqual([]);
});

test.each(["transport", "tool", "incomplete", "invalid read challenge"])(
  "an unverifiable Gmail draft blocks Trash before dispatch (%s)",
  async (failure) => {
    const box = await reviewMailbox(() => {
      if (failure === "transport") {
        return new HttpResponse(null, { status: 503 });
      }
      if (failure === "invalid read challenge") {
        return { ...gmailSendApproval(), requestState: "" };
      }
      return failure === "tool"
        ? {
            isError: true,
            content: [{ type: "text", text: "Private details" }],
          }
        : complete({ id: draftId });
    });
    const blocked = await accept(box.trash(), [400]);
    expect(blocked.body.error).toStrictEqual({
      code: "GMAIL_DRAFT_UNVERIFIED",
      message: "Gmail could not verify the draft. Review it in Gmail.",
    });
    expect(
      box.calls.map((tool) => {
        return tool.name;
      }),
    ).toStrictEqual(["get_draft", "get_draft"]);
    expect(box.rest).toStrictEqual([]);
  },
);

test("rejects an edited draft during a paused trash operation and refreshes to the new revision", async () => {
  let revision = messageId;
  const box = await reviewMailbox((tool) => {
    return tool.name === "get_draft"
      ? complete({ ...draft, messageId: revision })
      : gmailSendApproval();
  });
  const prompt = await accept(box.trash(), [202]);
  revision = "new-revision";
  const changed = await accept(box.trash(prompt.body.requestId), [400]);
  expect(changed.body.error.code).toBe("GMAIL_REVIEW_STALE");
  expect((await accept(box.get(), [200])).body.mailDraft.gmailMessageId).toBe(
    revision,
  );
  const outdated = await accept(box.trash(), [400]);
  expect(outdated.body.error.code).toBe("GMAIL_REVIEW_STALE");
  expect(
    box.calls.filter((t) => {
      return t.name === "trash_message";
    }),
  ).toHaveLength(1);
  expect(box.rest).toStrictEqual([]);
});

test.each(["lost", "unrecognized"])(
  "keeps %s trash results uncertain and never replays them",
  async (outcome) => {
    const box = await reviewMailbox((tool) => {
      if (tool.name === "get_draft") {
        return complete(draft);
      }
      if (!tool.requestState) {
        return gmailSendApproval();
      }
      return outcome === "lost"
        ? new HttpResponse(null, { status: 503 })
        : complete({ unexpected: true });
    });
    const prompt = await accept(box.trash(), [202]);
    await accept(box.trash(prompt.body.requestId), [409]);
    await accept(box.trash(), [409]);
    await accept(mail.sendReviewedDraft(box.input()), [409]);
    const current = await accept(box.get(), [200]);
    expect(current.body.mailDraft).toMatchObject({
      gmailReview: "trashing",
      detailAvailable: false,
    });
    const list = await accept(
      mail.listThreadMail({
        headers: box.headers,
        params: { threadId: box.thread.id },
      }),
      [200],
    );
    expect(list.body.mails).toMatchObject([
      {
        mailDraftId: box.params.mailDraftId,
        provider: "gmail",
        gmailMessageId: messageId,
        gmailReview: "trashing",
      },
    ]);
    expect(
      box.calls.filter((t) => {
        return t.name === "trash_message";
      }),
    ).toHaveLength(2);
    expect(box.rest).toStrictEqual([]);
  },
);

test("keeps Google's trash decision bound to the message while resuming a separate preflight grant", async () => {
  let preflight = 0;
  const box = await reviewMailbox((tool) => {
    if (tool.name === "get_draft") {
      preflight++;
      return preflight === 2
        ? { ...gmailSendApproval(), requestState: "preflight-only" }
        : complete(draft);
    }
    return tool.requestState
      ? { resultType: "complete", content: [] }
      : { ...gmailSendApproval(), requestState: "trash-only" };
  });
  const initial = await accept(box.trash(), [202]);
  const challenge = await accept(box.trash(initial.body.requestId), [202]);
  expect(JSON.stringify(challenge.body)).not.toContain("trash-only");
  expect((await accept(box.trash(), [202])).body).toStrictEqual(challenge.body);
  const { actor: other } = await gmailMember();
  await accept(
    mail.trashReviewedDraft({
      ...box.input(challenge.body.requestId),
      headers: as(other),
    }),
    [404],
  );
  const result = await accept(box.trash(challenge.body.requestId), [200]);
  expect(result.body.mailDraft.gmailReview).toBe("trashed");
  expect(box.calls.slice(-2)).toMatchObject([
    {
      name: "get_draft",
      requestState: "preflight-only",
      arguments: { draftId, messageFormat: "METADATA_ONLY" },
    },
    {
      name: "trash_message",
      requestState: "trash-only",
      arguments: { messageId },
    },
  ]);
  expect(box.rest).toStrictEqual([]);
});

test("never accepts a persistent trash grant, a revoked permission or a different thread", async () => {
  const unsafe = gmailSendApproval();
  const field =
    unsafe.inputRequests.approval_choice.params.requestedSchema.properties
      .approval_choice;
  field.enum.push("ALLOW_TOOL_ALWAYS");
  field.enumNames.push("Always");
  const replies = [
    complete({ ...draft, threadId: "different" }),
    complete({ ...draft, labelIds: ["SENT"] }),
    complete(draft),
    unsafe,
    complete(draft),
    new HttpResponse(null, { status: 403 }),
  ];
  const box = await reviewMailbox(() => {
    return replies.shift() ?? complete(draft);
  });
  for (let attempt = 0; attempt < 4; attempt++) {
    await accept(box.trash(), [400]);
  }
  expect((await accept(box.get(), [200])).body.mailDraft.status).toBe("draft");
  expect(
    box.calls.filter((tool) => {
      return tool.name === "trash_message";
    }),
  ).toHaveLength(2);
  expect(box.rest).toStrictEqual([]);
});

test("opens a challenged batch member with an independent full preview grant", async () => {
  const box = await reviewMailbox((tool) => {
    if (tool.arguments.messageFormat === "MINIMAL") {
      return { ...gmailSendApproval(), requestState: "headers-only" };
    }
    return tool.requestState ? complete(draft) : gmailSendApproval();
  });
  const batch = await accept(
    mail.createBatch({
      headers: box.headers,
      body: {
        threadId: box.thread.id,
        mailDraftIds: [box.params.mailDraftId],
        title: "Review",
      },
    }),
    [200],
  );
  const response = await raw(
    "/api/mail/batches/" + batch.body.batchId + "/review",
    {
      method: "GET",
      headers: { ...box.headers, accept: "application/x-ndjson" },
    },
  );
  if (!(response.body instanceof ReadableStream)) {
    throw new Error("Missing batch stream");
  }
  const line = await new Response(response.body).text();
  expect(JSON.parse(line)).toMatchObject({
    draft: { gmailReview: "approval", detailAvailable: false },
  });
  expect(line).not.toContain("headers-only");
  await accept(box.get(), [200]);
  const challenge = await accept(box.read(), [202]);
  await accept(box.read(challenge.body.requestId), [200]);
  expect(box.calls.at(-1)).toMatchObject({
    arguments: { messageFormat: "FULL_CONTENT" },
    requestState: "google-private-state",
  });
  expect(box.rest).toStrictEqual([]);
});

test("an intervening read challenge cannot extend the trash decision lifetime", async () => {
  let challenged = false;
  const box = await reviewMailbox((tool) => {
    if (tool.name === "trash_message") {
      challenged = true;
      return gmailSendApproval();
    }
    return challenged ? gmailSendApproval() : complete(draft);
  });
  const prompt = await accept(box.trash(), [202]);
  mockNow(now() + 590_000);
  const preflight = await accept(box.trash(prompt.body.requestId), [202]);
  mockNow(now() + 11_000);
  const expired = await accept(box.trash(preflight.body.requestId), [400]);
  expect(expired.body.error.code).toBe("GMAIL_REVIEW_STALE");
  expect(box.calls).toHaveLength(4);
  expect(box.rest).toStrictEqual([]);
});
