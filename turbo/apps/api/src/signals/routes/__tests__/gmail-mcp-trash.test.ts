import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { runnersConnectorRuntimeSyncContract } from "@okouai/api-contracts/contracts/runners";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { connectorCatalogRoutes } from "../connector-catalog";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import { runnersRoutes } from "../runners";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const { bdd, connectors, chats, as, connectGmail } =
  createGmailDraftFixture(context);
const access = createChatConnectorAccessApi(context);
const runs = createRunConnectorSelectionHelper(context);
const mcp = setupApp({ context, routes: mcpConnectorsRoutes })(
  mcpConnectorsContract,
);
const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
  connectorCatalogContract,
);
const runner = setupApp({ context, routes: runnersRoutes })(
  runnersConnectorRuntimeSyncContract,
);
const slug = "google-gmail-mcp";
const endpoint = "https://gmailmcp.googleapis.com/mcp/v1";
const target = { kind: "builtin", connectorSlug: slug } as const;

async function mailbox(enabled: boolean) {
  const actor = bdd.user();
  await connectors.updateFeatureSwitches(actor, {
    _gmailMcpConnector: true,
    _googleOAuthRemediation: enabled,
  });
  const { connectionId } = await connectGmail(actor, { connectorSlug: slug });
  const { id: threadId } = await chats.createThread(actor, { model: null });
  return { actor, threadId, connectionId };
}

test.each([true, false])(
  "matches Gmail trash defaults in discovery and Runner with remediation %s",
  async (enabled) => {
    const { actor, threadId, connectionId } = await mailbox(enabled);
    const allowed = enabled
      ? ["get_draft", "trash_message", "trash_thread"]
      : ["get_draft"];
    const detail = await accept(
      catalog.permissions({
        headers: as(actor),
        params: { connectorSlug: slug },
      }),
      [200],
    );
    const defaults = detail.body.permissions.defaultPolicy.permissionOverrides;
    expect(new Set(defaults?.allow)).toStrictEqual(new Set(allowed));
    await runs.withThreadRun(
      actor,
      threadId,
      async ({ headers, execution, runId }) => {
        const list = await accept(mcp.list({ headers }), [200]);
        expect(
          list.body.connectors.find((entry) => {
            return entry.slug === slug;
          })?.toolPermissions?.allowed,
        ).toStrictEqual(allowed);
        expect(
          execution.networkPolicies?.[slug]?.mcpTools?.[endpoint],
        ).toStrictEqual(allowed);
        const result = await accept(
          mcp.tools({
            headers,
            body: {
              action: "call",
              slug,
              connectionId,
              toolName: "trash_thread",
              arguments: { threadId: "t1" },
            },
          }),
          [200],
        );
        expect(result.body).toMatchObject(
          enabled ? { kind: "ready" } : { kind: "approval", source: "okou" },
        );
        if (!enabled) {
          return;
        }
        await access.applyPermissions(actor, {
          target,
          mode: "patch",
          grants: [{ permission: "trash_thread", action: "deny" }],
        });
        const sync = await accept(
          runner.sync({
            headers: {
              authorization:
                "Bearer vm0_official_" + env("OFFICIAL_RUNNER_SECRET"),
            },
            params: { runId },
            body: { targets: [{ ...target, sourceId: connectionId }] },
          }),
          [200],
        );
        expect(sync.body.results).toMatchObject([
          {
            state: "available",
            networkPolicy: {
              mcpTools: { [endpoint]: ["get_draft", "trash_message"] },
            },
          },
        ]);
      },
    );
  },
);

test("switches Gmail tool accounts with the same Run token", async () => {
  const { actor, threadId, connectionId } = await mailbox(true);
  await runs.withThreadRun(actor, threadId, async ({ headers, api }) => {
    const trash = (id: string) => {
      return mcp.tools({
        headers,
        body: {
          action: "call",
          slug,
          connectionId: id,
          toolName: "trash_thread",
          arguments: { threadId: "t1" },
        },
      });
    };
    expect((await accept(trash(connectionId), [200])).body.kind).toBe("ready");
    const second = await connectGmail(actor, {
      connectorSlug: slug,
      subject: "second-gmail",
      email: "second@example.com",
    });
    await accept(
      api.select({
        headers,
        body: { target, connectionId: second.connectionId },
      }),
      [200],
    );
    await accept(trash(connectionId), [404]);
    expect((await accept(trash(second.connectionId), [200])).body.kind).toBe(
      "ready",
    );
  });
});

test.each(["ALLOW_ONCE", "DENY_ONCE"])(
  "binds a Google trash decision of %s to one call",
  async (choice) => {
    const { actor, threadId, connectionId } = await mailbox(true);
    await runs.withThreadRun(
      actor,
      threadId,
      async ({ headers, execution }) => {
        const tool = { slug, connectionId, toolName: "trash_message" };
        const input = { messageId: "m1" };
        const confirm = (choices: string[]) => {
          return mcp.tools({
            headers,
            body: {
              ...tool,
              action: "confirm",
              server: "primary",
              arguments: input,
              prompt: {
                key: "approval_choice",
                state: "google-challenge",
                payload: {
                  v: 1,
                  message: "Move this message to Trash?",
                  requestedSchema: {
                    type: "object",
                    required: ["approval_choice"],
                    properties: {
                      approval_choice: { type: "string", enum: choices },
                    },
                  },
                },
              },
            },
          });
        };
        const choices = ["ALLOW_ONCE", "DENY_ONCE"];
        await accept(confirm([...choices, "ALLOW_TOOL_ALWAYS"]), [404]);
        const pending = await accept(confirm(choices), [200]);
        if (
          pending.body.kind !== "approval" ||
          pending.body.source !== "provider"
        ) {
          throw new Error("Expected the Google approval");
        }
        const requestId = pending.body.requestId;
        const query = { threadId, requestId };
        await accept(mcp.toolForm({ headers, query }), [403]);
        const member = as(actor);
        const form = await accept(
          mcp.toolForm({ headers: member, query }),
          [200],
        );
        if (!("token" in form.body)) {
          throw new Error("Expected an unanswered confirmation");
        }
        const answer = {
          action: "accept" as const,
          content: { approval_choice: choice },
        };
        await accept(
          mcp.answerToolForm({
            headers: member,
            body: {
              ...query,
              token: form.body.token,
              answer,
            },
          }),
          [200],
        );
        const resumed = await accept(
          mcp.tools({
            headers,
            body: {
              ...tool,
              action: "resume",
              requestId,
            },
          }),
          [200],
        );
        if (choice === "DENY_ONCE") {
          expect(resumed.body).toStrictEqual({ kind: "refused" });
          return;
        }
        expect(resumed.body).toMatchObject({
          kind: "ready",
          arguments: input,
          replay: { answer },
        });
        const firewall = createFirewallApi(context);
        const host = { authorization: "Bearer " + execution.firewallToken };
        const request = {
          authHeaders: {
            Authorization: "Bearer " + secretTemplate("GOOGLE_GMAIL_MCP_TOKEN"),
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
              name: tool.toolName,
              arguments: input,
              confirmationId: requestId,
              requestState: "google-challenge",
              inputResponses: { approval_choice: answer },
            },
          },
        };
        await firewall.requestFirewallAuth(host, request, [200]);
        await firewall.requestFirewallAuth(host, request, [403]);
      },
    );
  },
);
