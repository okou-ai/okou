import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const slug = "google-workspace-drive-mcp";
const slides = "google-workspace-slides-mcp";
const connectors = createConnectorBddApi(context);
const mcp = setupApp({ context, routes: mcpConnectorsRoutes })(
  mcpConnectorsContract,
);

async function driveAccount() {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: true,
    _googleOAuthRemediation: false,
  });
  const connectionId = await connectFiles(actor, slug);
  const { id: threadId } = await createChatFilesBddApi(context).createThread(
    actor,
    { model: null },
  );
  return { actor, connectionId, threadId };
}

async function connectFiles(
  actor: ApiTestUser,
  connector: typeof slug | typeof slides,
) {
  const presentation = connector === slides;
  mockGoogleDriveConnectorOAuth({
    grantedScope: presentation
      ? "https://www.googleapis.com/auth/presentations https://www.googleapis.com/auth/userinfo.email"
      : undefined,
  });
  const started = await connectors.startOauth(actor, connector, "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google OAuth state");
  }
  const callback = await connectors.completeOauthCallbackResult(connector, {
    code: presentation ? "slides" : "drive",
    state,
  });
  expect(callback.body.status).toBe("success");
  const [account] = await connectors.listBuiltinConnectorAccounts(
    actor,
    connector,
  );
  if (!account) {
    throw new Error("Missing connected account");
  }
  return account.id;
}

test("drive and Slides isolate same-user credentials, permissions and endpoints and stop an active Run on rollback", async () => {
  const { actor, connectionId, threadId } = await driveAccount();
  await connectors.updateFeatureSwitches(actor, {
    _googleSlidesOAuthRemediation: true,
  });
  const slidesId = await connectFiles(actor, slides);
  expect(slidesId).not.toBe(connectionId);
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      const routes = async () => {
        const list = await accept(mcp.list({ headers }), [200]);
        return list.body.connectors.filter((entry) => {
          return entry.slug === slug || entry.slug === slides;
        });
      };
      const endpoints = await routes();
      expect(endpoints).toHaveLength(2);
      const firewall = createFirewallApi(context);
      const host = { authorization: "Bearer " + execution.firewallToken };
      const access = (server: "drive" | "slides", endpoint: string) => {
        const name = server === "drive" ? slug : slides;
        const token =
          server === "drive"
            ? "GOOGLE_DRIVE_MCP_TOKEN"
            : "GOOGLE_SLIDES_MCP_TOKEN";
        return {
          authHeaders: { Authorization: "Bearer " + secretTemplate(token) },
          matchedFirewall: {
            name,
            connectorSlug: name,
            sourceId: server === "drive" ? connectionId : slidesId,
            apiId: name + ":0",
            base: endpoint,
            routingVariables: {},
          },
          mcpRequest: { endpoint },
        };
      };
      for (const [server, name, id, toolName] of [
        ["drive", slug, connectionId, "search_files"],
        ["slides", slides, slidesId, "read_presentation"],
      ] as const) {
        const endpoint = "https://" + server + "mcp.googleapis.com/mcp/v1";
        expect(endpoints).toContainEqual(
          expect.objectContaining({
            slug: name,
            connectionId: id,
            server,
            endpoint,
            toolPermissions: expect.objectContaining({ allowed: [toolName] }),
          }),
        );
        expect(execution.networkPolicies?.[name]?.mcpTools).toStrictEqual({
          [endpoint]: [toolName],
        });
        const grant = await firewall.requestFirewallAuth(
          host,
          access(server, endpoint),
          [200],
        );
        expect(grant.body).toMatchObject({
          headers: { Authorization: "Bearer drive-access-" + server },
        });
        const other = server === "drive" ? "slides" : "drive";
        await firewall.requestFirewallAuth(
          host,
          access(other, endpoint),
          [424],
        );
      }
      const write = {
        headers,
        body: {
          action: "call" as const,
          slug,
          connectionId,
          server: "drive",
          toolName: "share_file",
          arguments: {
            fileId: "preview",
            emailAddress: "reader@example.com",
            role: "reader",
          },
        },
      };
      const pending = await accept(mcp.tools(write), [200]);
      expect(pending.body).toMatchObject({ kind: "approval", source: "okou" });
      if (pending.body.kind !== "approval") {
        throw new Error("Missing share approval");
      }
      const member = { authorization: "Bearer clerk-session" };
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const query = { requestId: pending.body.requestId, threadId };
      const form = await accept(
        mcp.toolForm({ headers: member, query }),
        [200],
      );
      if (!("token" in form.body)) {
        throw new Error("Expected pending share grant");
      }
      expect(form.body.payload.message).toContain(
        "Allow Google Drive to use share_file",
      );
      await connectors.updateFeatureSwitches(actor, {
        _googleOAuthRemediation: true,
        _googleDriveOAuthRemediation: false,
      });
      await accept(mcp.toolForm({ headers: member, query }), [404]);
      await accept(
        mcp.answerToolForm({
          headers: member,
          body: {
            ...query,
            token: form.body.token,
            grant: { slug, toolName: "share_file" },
            answer: { action: "accept", content: { duration: "1h" } },
          },
        }),
        [404],
      );
      await expect(routes()).resolves.toMatchObject([
        { slug: slides, connectionId: slidesId },
      ]);
      await firewall.requestFirewallAuth(
        host,
        access("slides", "https://slidesmcp.googleapis.com/mcp/v1"),
        [200],
      );
      await accept(mcp.tools(write), [404]);
      await firewall.requestFirewallAuth(
        host,
        access("drive", "https://drivemcp.googleapis.com/mcp/v1"),
        [424],
      );
      await connectors.updateFeatureSwitches(actor, {
        _googleSlidesOAuthRemediation: false,
      });
      await expect(routes()).resolves.toStrictEqual([]);
      await firewall.requestFirewallAuth(
        host,
        access("slides", "https://slidesmcp.googleapis.com/mcp/v1"),
        [424],
      );
    },
  );
});

test("a Drive upload keeps both approvals bound to the same bytes and consumes the Google answer once", async () => {
  const { actor, connectionId, threadId } = await driveAccount();
  const member = { authorization: "Bearer clerk-session" };
  const grant = { slug, toolName: "create_file" };
  const tool = { ...grant, connectionId };
  const upload = { byteLength: 300_000, sha256: "a".repeat(64) };
  const other = { ...upload, sha256: "b".repeat(64) };
  const args = {
    title: "report.bin",
    contentMimeType: "application/octet-stream",
    base64Content: upload,
  };
  const input = { ...tool, server: "drive", arguments: args };
  const answer = {
    action: "accept" as const,
    content: { approval_choice: "ALLOW_ONCE" },
  };
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const authorize = async (requestId: string, provider: boolean) => {
        const query = { requestId, threadId };
        const form = await accept(
          mcp.toolForm({ headers: member, query }),
          [200],
        );
        if (!("token" in form.body)) {
          throw new Error("Missing pending Drive approval");
        }
        const verified = provider
          ? { answer }
          : {
              grant,
              answer: {
                action: "accept" as const,
                content: { duration: "1h" },
              },
            };
        await accept(
          mcp.answerToolForm({
            headers: member,
            body: { ...query, token: form.body.token, ...verified },
          }),
          [200],
        );
        const resume = (reference?: typeof upload) => {
          return mcp.tools({
            headers,
            body: { ...tool, action: "resume", requestId, upload: reference },
          });
        };
        await accept(resume(), [409]);
        await accept(resume(other), [409]);
        const ready = await accept(resume(upload), [200]);
        expect(ready.body).toMatchObject({ kind: "ready", arguments: args });
      };
      const permission = await accept(
        mcp.tools({ headers, body: { ...input, action: "call" } }),
        [200],
      );
      if (
        permission.body.kind !== "approval" ||
        permission.body.source !== "okou"
      ) {
        throw new Error("Missing Okou grant");
      }
      await authorize(permission.body.requestId, false);
      const provider = await accept(
        mcp.tools({
          headers,
          body: {
            ...input,
            action: "confirm",
            prompt: {
              key: "decision",
              state: "drive-state",
              payload: {
                v: 1,
                message: "Create report.bin?",
                requestedSchema: {
                  type: "object",
                  required: ["approval_choice"],
                  properties: {
                    approval_choice: {
                      type: "string",
                      enum: ["ALLOW_ONCE", "DENY_ONCE"],
                    },
                  },
                },
              },
            },
          },
        }),
        [200],
      );
      if (
        provider.body.kind !== "approval" ||
        provider.body.source !== "provider"
      ) {
        throw new Error("Missing Drive confirmation");
      }
      const confirmationId = provider.body.requestId;
      await authorize(confirmationId, true);
      const endpoint = "https://drivemcp.googleapis.com/mcp/v1";
      const firewall = createFirewallApi(context);
      const check = (ref: typeof upload, status: 200 | 403) => {
        return firewall.requestFirewallAuth(
          { authorization: "Bearer " + execution.firewallToken },
          {
            authHeaders: {
              Authorization:
                "Bearer " + secretTemplate("GOOGLE_DRIVE_MCP_TOKEN"),
            },
            matchedFirewall: {
              name: slug,
              connectorSlug: slug,
              sourceId: connectionId,
              apiId: slug + ":0",
              base: endpoint,
              routingVariables: {},
            },
            mcpRequest: {
              endpoint,
              confirmation: {
                name: grant.toolName,
                arguments: { ...args, base64Content: ref },
                confirmationId,
                requestState: "drive-state",
                inputResponses: { decision: answer },
              },
            },
          },
          [status],
        );
      };
      await check(other, 403);
      await check(upload, 200);
      await check(upload, 403);
    },
  );
});

test("a Slides edit needs no Drive connection and resumes the approved deck, revision and page edits", async () => {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleSlidesOAuthRemediation: true,
    _googleDriveOAuthRemediation: false,
  });
  const connectionId = await connectFiles(actor, slides);
  const { id: threadId } = await createChatFilesBddApi(context).createThread(
    actor,
    { model: null },
  );
  const grant = { slug: slides, toolName: "update_presentation" };
  const target = { ...grant, connectionId };
  const args = {
    presentationId: "existing-deck",
    writeControl: { requiredRevisionId: "revision-1" },
    requests: [{ createSlide: { objectId: "summary", insertionIndex: 1 } }],
  };
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers }) => {
      const pending = await accept(
        mcp.tools({
          headers,
          body: {
            ...target,
            server: "slides",
            action: "call",
            arguments: args,
          },
        }),
        [200],
      );
      if (pending.body.kind !== "approval" || pending.body.source !== "okou") {
        throw new Error("Missing Slides tool grant");
      }
      const member = { authorization: "Bearer clerk-session" };
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const query = { requestId: pending.body.requestId, threadId };
      const form = await accept(
        mcp.toolForm({ headers: member, query }),
        [200],
      );
      if (!("token" in form.body)) {
        throw new Error("Missing Slides form");
      }
      expect(form.body.payload.message).toContain(
        "Allow Google Slides to use update_presentation",
      );
      await accept(
        mcp.answerToolForm({
          headers: member,
          body: {
            ...query,
            token: form.body.token,
            grant,
            answer: { action: "accept", content: { duration: "1h" } },
          },
        }),
        [200],
      );
      const ready = await accept(
        mcp.tools({
          headers,
          body: { ...target, action: "resume", requestId: query.requestId },
        }),
        [200],
      );
      expect(ready.body).toMatchObject({ kind: "ready", arguments: args });
    },
  );
});
