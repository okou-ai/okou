import { captureSessionStorageMocks } from "./prepared-session-history";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../../chat-actions";
import { randomUUID } from "node:crypto";
import {
  mcpConnectorsContract,
  type ToolRequest,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { http, HttpResponse } from "msw";
import { expect } from "vitest";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { clearMockNow, mockNow, now } from "../../../../lib/time";
import { server } from "../../../../mocks/server";
import { mcpConnectorsRoutes } from "../../mcp-connectors";
import { createChatConnectorAccessApi } from "./chat-connector-access";
import {
  createGmailDraftFixture,
  gmailSendApproval,
} from "./gmail-draft-fixture";
import { createRunConnectorSelectionHelper } from "./run-connector-selection";
import type { workspaceCatalog } from "./workspace-catalog";

const slug = "google-gmail-mcp";
const target = { kind: "builtin", connectorSlug: slug } as const;
const endpoint = "https://gmailmcp.googleapis.com/mcp/v1";
async function setup(context: TestContext) {
  const { bdd, connectors, chats, connectGmail, as, mail, linked } =
    createGmailDraftFixture(context);
  const runs = createRunConnectorSelectionHelper(context);
  const access = createChatConnectorAccessApi(context);
  const api = setupApp({ context, routes: mcpConnectorsRoutes })(
    mcpConnectorsContract,
  );

  const input = {
    messageId: "source-id",
    to: ["to@example.com"],
    cc: ["cc@example.com"],
    bcc: ["bcc@example.com"],
    forwardText: "Please review the original files.",
    htmlBody: "<p>Please review the original files.</p>",
    includeSignature: true,
    attachments: [
      { filename: "extra.txt", mimeType: "text/plain", content: "aGk=" },
    ],
  };
  const message = {
    id: "sent-id",
    threadId: "sent-thread",
    originalMessageId: input.messageId,
  };
  const sent = { resultType: "complete", structuredContent: message };
  const challenge = gmailSendApproval();
  const choice =
    challenge.inputRequests.approval_choice.params.requestedSchema.properties
      .approval_choice;
  choice.enum.splice(1, 0, "ALLOW_AUDIENCE_ALWAYS");
  choice.enumNames.splice(1, 0, "Always allow for these recipients");
  const actor = bdd.user();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const { connectionId, token } = await connectGmail(actor, {
    connectorSlug: slug,
  });
  const { id: threadId } = await chats.createThread(actor, { model: null });
  const account = { slug, connectionId, toolName: "forward" as const };
  const body = {
    ...account,
    action: "forward" as const,
    server: "primary",
    arguments: input,
  };
  const calls: unknown[] = [];
  const responses: unknown[] = [];
  server.use(
    http.post(endpoint, async ({ request }) => {
      const { id, method, params } = (await request.json()) as {
        id: string;
        method: string;
        params: { name: string };
      };
      expect(method).toBe("tools/call");
      expect(request.headers.get("Mcp-Method")).toBe(method);
      expect(request.headers.get("Mcp-Name")).toBe(params.name);
      // Workers reject "error" before dispatch. "follow" can replay the POST.
      expect(request.redirect).toBe("manual");
      calls.push({ token: request.headers.get("Authorization"), params });
      const result = responses.shift();
      if (result instanceof Response) {
        return result;
      }
      if (!result) {
        return HttpResponse.error();
      }
      return new HttpResponse(
        "data: " + JSON.stringify({ jsonrpc: "2.0", id, result }) + "\n\n",
        { headers: { "Content-Type": "text/event-stream" } },
      );
    }),
  );
  const member = as(actor);
  const actions = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  async function answer(
    { requestId, actionUrl }: { requestId: string; actionUrl: string },
    selected: string,
  ) {
    const query = { threadId, requestId };
    const form = await accept(api.toolForm({ headers: member, query }), [200]);
    if (!("token" in form.body)) {
      throw new Error("Expected a pending confirmation");
    }
    expect(form.body).toMatchObject({
      source: "provider",
      payload: {
        source: "gmail",
        toolContext: expect.stringContaining("google-gmail-mcp · forward"),
        message: challenge.inputRequests.approval_choice.params.message,
        requestedSchema:
          challenge.inputRequests.approval_choice.params.requestedSchema,
      },
    });
    expect(JSON.stringify(form.body)).not.toContain(challenge.requestState);
    const url = new URL(actionUrl);
    expect(url.pathname).toMatch(/^\/actions\/[0-9a-f-]+$/);
    return actions.decide({
      headers: member,
      params: { actionId: url.pathname.slice("/actions/".length) },
      body: {
        choice: "respond",
        token: form.body.token,
        answer: { action: "accept", content: { approval_choice: selected } },
      },
    });
  }
  const resume = (requestId: string): ToolRequest => {
    return { ...account, action: "resume", requestId };
  };
  return {
    bdd,
    linked,
    mail,
    as,
    api,
    runs,
    connectors,
    access,
    input,
    message,
    sent,
    challenge,
    actor,
    threadId,
    token: "Bearer " + token,
    body,
    calls,
    responses,
    answer,
    resume,
  };
}

async function checkImmediateForward(context: TestContext) {
  const {
    api,
    runs,
    input,
    message,
    sent,
    actor,
    threadId,
    token,
    body,
    calls,
    responses,
  } = await setup(context);
  responses.push(sent);
  await runs.withThreadRun(actor, threadId, async ({ headers, execution }) => {
    expect(execution.appendSystemPrompt).toContain("original messageId");
    expect(
      execution.networkPolicies?.[slug]?.mcpTools?.[endpoint],
    ).toStrictEqual(["get_draft"]);
    const list = await accept(api.list({ headers }), [200]);
    expect(list.body.connectors).toContainEqual(
      expect.objectContaining({
        slug,
        toolPermissions: {
          presets: ["create_draft", "forward", "get_draft"],
          allowed: ["forward", "get_draft"],
        },
      }),
    );
    const outcomes = await Promise.all(
      [1, 2].map(() => {
        return accept(api.tools({ headers, body }), [200, 409]);
      }),
    );
    expect(
      outcomes
        .map((response) => {
          return response.status;
        })
        .sort(),
    ).toStrictEqual([200, 409]);
    expect(outcomes).toContainEqual(
      expect.objectContaining({ body: { kind: "forwarded", message } }),
    );
    expect(calls).toStrictEqual([
      {
        token,
        params: expect.objectContaining({ name: "forward", arguments: input }),
      },
    ]);
  });
}

async function checkForwardConfirmation(
  context: TestContext,
  catalog: ReturnType<typeof workspaceCatalog>,
) {
  const {
    api,
    runs,
    input,
    message,
    sent,
    challenge,
    actor,
    threadId,
    token,
    body,
    calls,
    responses,
    answer,
    resume,
  } = await setup(context);
  responses.push(challenge, sent);
  const approval = await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      const result = await accept(api.tools({ headers, body }), [200]);
      if (result.body.kind !== "approval") {
        throw new Error("Expected a Google approval");
      }
      expect(result.body.source).toBe("provider");
      expect(JSON.stringify(result.body)).not.toContain(challenge.requestState);
      await accept(
        api.tools({ headers, body: resume(result.body.requestId) }),
        [409],
      );
      return result.body;
    },
  );
  await accept(answer(approval, "ALLOW_TOOL_ALWAYS"), [409]);
  const choice = "ALLOW_AUDIENCE_ALWAYS";
  const restoreCatalog = captureSessionStorageMocks(context);
  await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      const outcomes = await Promise.all(
        [1, 2].map(() => {
          return accept(
            api.tools({ headers, body: resume(approval.requestId) }),
            [200, 409],
          );
        }),
      );
      expect(
        outcomes
          .map((response) => {
            return response.status;
          })
          .sort(),
      ).toStrictEqual([200, 409]);
      expect(outcomes).toContainEqual(
        expect.objectContaining({ body: { kind: "forwarded", message } }),
      );
      await accept(api.tools({ headers, body }), [409]);
    },
    {
      trigger: async () => {
        await accept(answer(approval, choice), [200]);
        restoreCatalog();
        catalog.publishWithout("notion");
        expect((await catalog.sync()).body.outcome).toBe("accepted");
      },
    },
  );
  expect(calls).toHaveLength(2);
  expect(calls[1]).toStrictEqual({
    token,
    params: expect.objectContaining({
      name: "forward",
      arguments: input,
      requestState: challenge.requestState,
      inputResponses: {
        approval_choice: {
          action: "accept",
          content: { approval_choice: choice },
        },
      },
    }),
  });
}

async function checkTerminalDecisions(context: TestContext) {
  const {
    api,
    runs,
    bdd,
    input,
    challenge,
    actor,
    threadId,
    body,
    calls,
    responses,
    answer,
    resume,
  } = await setup(context);
  responses.push(
    challenge,
    challenge,
    {
      resultType: "complete",
      isError: true,
      content: [
        {
          type: "text",
          text: "Action could not be completed. Your administrator has blocked third-party agents from performing this action.",
        },
      ],
    },
    {
      resultType: "complete",
      isError: true,
      _meta: {
        "google.com/error": { details: [{ reason: "UserDeniedAction" }] },
      },
    },
    HttpResponse.redirect(endpoint, 307),
  );
  await runs.withThreadRun(actor, threadId, async ({ headers }) => {
    const start = (messageId: string) => {
      return api.tools({
        headers,
        body: { ...body, arguments: { ...input, messageId } },
      });
    };
    const denied = await accept(start("denied"), [200]);
    const expired = await accept(start("expired"), [200]);
    if (denied.body.kind !== "approval" || expired.body.kind !== "approval") {
      throw new Error("Expected approval");
    }
    const decision = await accept(answer(denied.body, "DENY_ONCE"), [200]);
    expect(decision.body.status).toBe("denied");
    expect(
      (
        await accept(
          api.tools({ headers, body: resume(denied.body.requestId) }),
          [200],
        )
      ).body,
    ).toStrictEqual({ kind: "refused" });
    expect(
      (await accept(start("blocked"), [403])).body.error.message,
    ).toContain("administrator");
    expect((await accept(start("user-denied"), [200])).body).toStrictEqual({
      kind: "refused",
    });
    await accept(start("redirected"), [409]);
    await accept(start("redirected"), [409]);
    await accept(start("lost"), [409]);
    await accept(start("lost"), [409]);
    await accept(answer(expired.body, "ALLOW_ONCE"), [200]);
    mockNow(now() + 3_600_001);
    await bdd.requestReadOrg(actor, [200]);
    await accept(
      api.tools({ headers, body: resume(expired.body.requestId) }),
      [409],
    );
    clearMockNow();
    expect(calls).toHaveLength(6);
  });
}

async function checkRequestBoundary(context: TestContext) {
  const {
    api,
    runs,
    access,
    input,
    challenge,
    actor,
    threadId,
    body,
    calls,
    responses,
    answer,
    resume,
  } = await setup(context);
  responses.push(challenge);
  const approval = await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      for (const name of [
        "send_message",
        "reply",
        "forward",
        "forward_message",
      ]) {
        await accept(
          api.tools({
            headers,
            body: { ...body, action: "call", toolName: name },
          }),
          [404],
        );
      }
      await accept(
        api.tools({
          headers,
          body: {
            ...body,
            action: "confirm",
            prompt: {
              key: "approval_choice",
              state: "fake",
              payload: {
                v: 1,
                message: "Confirm",
                requestedSchema: {
                  type: "object",
                  properties: {
                    approval_choice: { type: "string", enum: ["ALLOW_ONCE"] },
                  },
                  required: ["approval_choice"],
                },
                source: slug,
              },
            },
          },
        }),
        [404],
      );
      await accept(
        api.tools({ headers, body: { ...body, connectionId: randomUUID() } }),
        [404],
      );
      const nested = {
        ...input,
        attachments: [
          { ...input.attachments[0], forward: "other@example.com" },
        ],
      };
      await accept(
        api.tools({ headers, body: { ...body, arguments: nested } }),
        [400],
      );
      const result = await accept(api.tools({ headers, body }), [200]);
      if (result.body.kind !== "approval") {
        throw new Error("Expected approval");
      }
      return result.body;
    },
  );
  await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      await accept(
        api.tools({ headers, body: resume(approval.requestId) }),
        [404],
      );
    },
    {
      trigger: async () => {
        await accept(answer(approval, "ALLOW_ONCE"), [200]);
        await access.setPolicy(
          actor,
          { target, connectionId: body.connectionId },
          false,
        );
      },
    },
  );
  expect(calls).toHaveLength(1);
}

async function checkDisabledForward(context: TestContext) {
  const { api, runs, actor, threadId, body, calls, connectors } =
    await setup(context);
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
  });
  await runs.withThreadRun(actor, threadId, async ({ headers, execution }) => {
    const list = await accept(api.list({ headers }), [200]);
    expect(list.body.connectors).not.toContainEqual(
      expect.objectContaining({ slug }),
    );
    expect(execution.appendSystemPrompt).toContain("Web email is draft-only");
    await accept(api.tools({ headers, body }), [404]);
    expect(calls).toHaveLength(0);
  });
}

async function checkStaleConfirmation(context: TestContext) {
  const {
    api,
    runs,
    connectors,
    actor,
    threadId,
    body,
    calls,
    responses,
    answer,
    resume,
    challenge,
  } = await setup(context);
  responses.push(challenge, challenge, challenge);
  const initial = await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      const result = await accept(api.tools({ headers, body }), [200]);
      if (result.body.kind !== "approval") {
        throw new Error("Expected approval");
      }
      return result.body;
    },
  );
  const pending = await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      await accept(
        api.tools({ headers, body: resume(initial.requestId) }),
        [409],
      );
      await accept(
        api.tools({ headers, body: resume(initial.requestId) }),
        [409],
      );
      const other = await accept(
        api.tools({
          headers,
          body: {
            ...body,
            arguments: { ...body.arguments, messageId: "other" },
          },
        }),
        [200],
      );
      if (other.body.kind !== "approval") {
        throw new Error("Expected approval");
      }
      return other.body;
    },
    {
      trigger: async () => {
        await accept(answer(initial, "ALLOW_ONCE"), [200]);
      },
    },
  );
  await runs.withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      await accept(
        api.tools({ headers, body: resume(pending.requestId) }),
        [404],
      );
    },
    {
      trigger: async () => {
        await accept(answer(pending, "ALLOW_ONCE"), [200]);
        await connectors.updateFeatureSwitches(actor, {
          _googleOAuthRemediation: false,
        });
      },
    },
  );
  expect(calls).toHaveLength(3);
}

async function checkPendingDraftReview(context: TestContext) {
  const {
    api,
    runs,
    actor,
    threadId,
    responses,
    body,
    challenge,
    calls,
    mail,
    as,
    linked,
  } = await setup(context);
  const draftId = "pending-draft";
  const messageId = "pending-revision";
  const draft = {
    structuredContent: { id: draftId, messageId, threadId: "draft-thread" },
  };
  responses.push(draft, draft, gmailSendApproval());
  const { mailDraftId } = await linked(actor, threadId, draftId);
  const review = () => {
    return accept(
      mail.sendReviewedDraft({
        headers: as(actor),
        params: { mailDraftId },
        body: { messageId },
      }),
      [202],
    );
  };
  const first = await review();
  await runs.withThreadRun(actor, threadId, async ({ headers }) => {
    for (let index = 0; index < 20; index++) {
      responses.push(challenge);
      const result = await accept(
        api.tools({
          headers,
          body: {
            ...body,
            arguments: {
              messageId: "forward-" + index,
              to: ["reader@example.com"],
            },
          },
        }),
        [200],
      );
      expect(result.body.kind).toBe("approval");
    }
  });
  const beforeRestore = calls.length;
  expect((await review()).body.requestId).toBe(first.body.requestId);
  expect(calls).toHaveLength(beforeRestore);
}

// All cases share the same catalog promotion. Each creates an independent
// member, Gmail credential and Chat through the normal public endpoints.
export async function checkGmailForwarding(
  context: TestContext,
  catalog: ReturnType<typeof workspaceCatalog>,
) {
  await checkDisabledForward(context);
  await checkImmediateForward(context);
  await checkForwardConfirmation(context, catalog);
  await checkRequestBoundary(context);
  await checkStaleConfirmation(context);
  await checkTerminalDecisions(context);
  await checkPendingDraftReview(context);
}
