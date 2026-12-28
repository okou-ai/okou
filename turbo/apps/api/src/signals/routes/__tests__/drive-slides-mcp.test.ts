import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const slug = "google-drive-slides-mcp";
const connectors = createConnectorBddApi(context);
const mcp = setupApp({ context, routes: mcpConnectorsRoutes })(
  mcpConnectorsContract,
);

test("one Drive MCP connection routes both servers, honors grants and stops an active Run on rollback", async () => {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  mockGoogleDriveConnectorOAuth();
  const started = await connectors.startOauth(actor, slug, "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Drive OAuth state");
  }
  const callback = await connectors.completeOauthCallbackResult(slug, {
    code: "slides-test",
    state,
  });
  expect(callback.body.status).toBe("success");
  const [account] = await connectors.listBuiltinConnectorAccounts(actor, slug);
  if (!account) {
    throw new Error("Missing Drive MCP account");
  }
  const connectionId = account.id;
  const { id: threadId } = await createChatFilesBddApi(context).createThread(
    actor,
    { model: null },
  );
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      const routes = async () => {
        const list = await accept(mcp.list({ headers }), [200]);
        return list.body.connectors.filter((entry) => {
          return entry.slug === slug;
        });
      };
      const endpoints = await routes();
      expect(endpoints).toHaveLength(2);
      const firewall = createFirewallApi(context);
      const host = { authorization: "Bearer " + execution.firewallToken };
      const access = (index: number, endpoint: string) => {
        return {
          authHeaders: {
            Authorization:
              "Bearer " + secretTemplate("GOOGLE_DRIVE_SLIDES_MCP_TOKEN"),
          },
          matchedFirewall: {
            name: slug,
            connectorSlug: slug,
            sourceId: connectionId,
            apiId: slug + ":" + index,
            base: endpoint,
            routingVariables: {},
          },
          mcpRequest: { endpoint },
        };
      };
      for (const [index, server, toolName] of [
        [0, "drive", "search_files"],
        [1, "slides", "read_presentation"],
      ] as const) {
        const endpoint = "https://" + server + "mcp.googleapis.com/mcp/v1";
        expect(endpoints).toContainEqual(
          expect.objectContaining({
            connectionId,
            server,
            endpoint,
            toolPermissions: expect.objectContaining({ allowed: [toolName] }),
          }),
        );
        expect(
          execution.networkPolicies?.[slug]?.mcpTools?.[endpoint],
        ).toStrictEqual([toolName]);
        const grant = await firewall.requestFirewallAuth(
          host,
          access(index, endpoint),
          [200],
        );
        expect(grant.body).toMatchObject({
          headers: { Authorization: "Bearer drive-access-slides-test" },
        });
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
      await connectors.updateFeatureSwitches(actor, {
        _googleOAuthRemediation: false,
      });
      await expect(routes()).resolves.toStrictEqual([]);
      await accept(mcp.tools(write), [404]);
      await firewall.requestFirewallAuth(
        host,
        access(0, "https://drivemcp.googleapis.com/mcp/v1"),
        [424],
      );
    },
  );
});
