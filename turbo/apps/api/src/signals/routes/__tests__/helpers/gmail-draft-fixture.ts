import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { HttpResponse, http } from "msw";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { server } from "../../../../mocks/server";
import { connectorAccountRoutes } from "../../connector-accounts";
import { mailRoutes } from "../../mail";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGmailConnectorOAuth,
} from "./api-bdd-connectors";
import { createRouteMocks } from "./route-test";

export function createGmailDraftFixture(context: TestContext) {
  const bdd = createBddApi(context);
  const connectors = createConnectorBddApi(context);
  const chats = createChatFilesBddApi(context);
  const mail = setupApp({ context, routes: mailRoutes })(mailContract);
  const accounts = setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );

  const GMAIL = "https://gmail.googleapis.com/gmail/v1/users/me";

  function as(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }

  function base64Url(value: string | Uint8Array): string {
    return Buffer.from(value).toString("base64url");
  }

  function gmailDraftResource(
    draftId: string,
    options: { readonly subject?: string; readonly body?: string } = {},
  ) {
    const body = options.body ?? "Please review the attachment.";
    return {
      id: draftId,
      message: {
        id: `${draftId}-message`,
        threadId: `${draftId}-thread`,
        payload: {
          partId: "",
          mimeType: "text/plain",
          filename: "",
          headers: [
            { name: "From", value: "sender@example.com" },
            { name: "To", value: "recipient@example.com" },
            { name: "Subject", value: options.subject ?? "Attachment review" },
          ],
          body: { size: body.length, data: base64Url(body) },
        },
      },
    };
  }

  interface GmailRecorder {
    readonly sends: unknown[];
    readonly deletes: string[];
  }

  function mockGmail(
    token: string,
    drafts: Record<string, () => Response>,
    send: () => Response = () => {
      return HttpResponse.json({ id: "sent-message", threadId: "sent-thread" });
    },
  ): GmailRecorder {
    const recorder: GmailRecorder = { sends: [], deletes: [] };
    function owned(request: Request): boolean {
      return request.headers.get("authorization") === `Bearer ${token}`;
    }
    server.use(
      http.post(`${GMAIL}/drafts/send`, async ({ request }) => {
        if (!owned(request)) {
          return undefined;
        }
        recorder.sends.push(await request.json());
        return send();
      }),
      http.get(`${GMAIL}/drafts/:draftId`, ({ request, params }) => {
        if (!owned(request)) {
          return undefined;
        }
        const respond = drafts[String(params.draftId)];
        return respond
          ? respond()
          : HttpResponse.json({ error: { code: 404 } }, { status: 404 });
      }),
      http.get(`${GMAIL}/messages/:messageId`, ({ request, params }) => {
        if (!owned(request)) {
          return undefined;
        }
        const draft = gmailDraftResource(String(params.messageId));
        return HttpResponse.json(draft.message);
      }),
      http.delete(`${GMAIL}/drafts/:draftId`, ({ request, params }) => {
        if (!owned(request)) {
          return undefined;
        }
        recorder.deletes.push(String(params.draftId));
        return new HttpResponse(null, { status: 204 });
      }),
    );
    return recorder;
  }

  function gmailJson(draftId: string): () => Response {
    return () => {
      return HttpResponse.json(gmailDraftResource(draftId));
    };
  }

  function oauthState(authorizationUrl: string): string {
    const value = new URL(authorizationUrl).searchParams.get("state");
    if (!value) {
      throw new Error("Missing provider state");
    }
    return value;
  }

  async function connectGmail(
    actor: ApiTestUser,
    options: {
      readonly connectorSlug?: "gmail" | "google-gmail-mcp";
      readonly reconnectId?: string;
      readonly subject?: string;
      readonly email?: string;
      readonly grantedScope?: string;
      readonly expiringRefreshTo?: string;
    } = {},
  ): Promise<{ readonly connectionId: string; readonly token: string }> {
    const token = `gmail-token-${randomUUID()}`;
    mockGmailConnectorOAuth({
      subject: options.subject ?? `gmail-${actor.userId}`,
      email: options.email ?? "sender@example.com",
      accessToken: token,
    });
    const grantedScope = options.grantedScope;
    if (grantedScope !== undefined) {
      server.use(
        http.post("https://oauth2.googleapis.com/token", () => {
          return HttpResponse.json({
            access_token: token,
            refresh_token: "gmail-refresh-token",
            expires_in: 3600,
            token_type: "Bearer",
            scope: grantedScope,
          });
        }),
      );
    }
    const refreshTo = options.expiringRefreshTo;
    if (refreshTo !== undefined) {
      const refreshToken = `refresh-${token}`;
      server.use(
        http.post(
          "https://oauth2.googleapis.com/token",
          async ({ request }) => {
            const body = new URLSearchParams(await request.clone().text());
            const grant = body.get("grant_type");
            if (
              grant === "refresh_token" &&
              body.get("refresh_token") !== refreshToken
            ) {
              return undefined;
            }
            return HttpResponse.json({
              access_token: grant === "refresh_token" ? refreshTo : token,
              refresh_token: refreshToken,
              expires_in: 30,
              token_type: "Bearer",
              scope: "https://www.googleapis.com/auth/gmail.modify",
            });
          },
        ),
      );
    }
    const connectorSlug = options.connectorSlug ?? "gmail";
    const started = await connectors.startOauth(
      actor,
      connectorSlug,
      "oauth",
      options.reconnectId
        ? { intent: "reconnect", connectionId: options.reconnectId }
        : undefined,
    );
    const callback = await connectors.completeOauthCallbackResult(
      connectorSlug,
      {
        code: "authorized",
        state: oauthState(started.authorizationUrl),
      },
    );
    expect(callback.body.status).toBe("success");
    const completed = await accept(
      accounts.oauthCompletion({
        headers: as(actor),
        params: { attemptId: started.oauthAttemptId },
        query: { kind: "builtin", connectorSlug },
      }),
      [200],
    );
    return { connectionId: completed.body.connectionId, token };
  }

  async function gmailMember() {
    const actor = bdd.user();
    const gmail = await connectGmail(actor);
    const thread = await chats.createThread(actor, { model: null });
    return { actor, gmail, thread };
  }

  async function link(
    actor: ApiTestUser,
    threadId: string,
    gmailDraftId: string,
  ) {
    return await accept(
      mail.linkDraft({ headers: as(actor), body: { threadId, gmailDraftId } }),
      [200, 400, 404, 409],
    );
  }

  async function linked(actor: ApiTestUser, threadId: string, draftId: string) {
    const response = await link(actor, threadId, draftId);
    if (response.status !== 200) {
      throw new Error(`Expected a linked draft, got ${response.status}`);
    }
    return response.body;
  }

  async function readDraft(actor: ApiTestUser, mailDraftId: string) {
    return await accept(
      mail.getDraft({ headers: as(actor), params: { mailDraftId } }),
      [200, 404],
    );
  }

  async function draftOf(actor: ApiTestUser, mailDraftId: string) {
    const response = await readDraft(actor, mailDraftId);
    if (response.status !== 200) {
      throw new Error(`Expected a mail draft, got ${response.status}`);
    }
    return response.body.mailDraft;
  }

  async function listThread(actor: ApiTestUser, threadId: string) {
    return await accept(
      mail.listThreadMail({ headers: as(actor), params: { threadId } }),
      [200, 404],
    );
  }

  async function send(actor: ApiTestUser, mailDraftId: string) {
    return await accept(
      mail.sendDraft({ headers: as(actor), params: { mailDraftId } }),
      [200, 400, 409],
    );
  }

  return {
    bdd,
    connectors,
    chats,
    mail,
    accounts,
    GMAIL,
    as,
    base64Url,
    gmailDraftResource,
    mockGmail,
    gmailJson,
    oauthState,
    connectGmail,
    gmailMember,
    link,
    linked,
    readDraft,
    draftOf,
    listThread,
    send,
  };
}

export function gmailConnectTimeout() {
  // MSW clones a network error before using it as the fetch rejection's cause.
  return Object.assign(HttpResponse.error(), {
    clone: () => {
      return Object.assign(HttpResponse.error(), {
        code: "UND_ERR_CONNECT_TIMEOUT",
      });
    },
  });
}

export function gmailSendApproval() {
  return {
    resultType: "input_required",
    requestState: "google-private-state",
    inputRequests: {
      approval_choice: {
        method: "elicitation/create",
        params: {
          mode: "form",
          message: "Review this email",
          requestedSchema: {
            type: "object",
            required: ["approval_choice"],
            properties: {
              approval_choice: {
                type: "string",
                enum: ["ALLOW_ONCE", "DENY_ONCE"],
                enumNames: ["Allow once", "Deny"],
              },
            },
          },
        },
      },
    },
  };
}
