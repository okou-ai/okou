import { randomUUID } from "node:crypto";
import {
  connectorAccountsContract,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  builtinConnectorNoAuthGrantContract,
  builtinConnectorsMainContract,
} from "@okouai/api-contracts/contracts/connectors";
import { describe, expect, it } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const runSelections = createRunConnectorSelectionHelper(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...builtinConnectorsRoutes,
    ...connectorAccountRoutes,
    ...chatThreadCreateRoutes,
    ...chatConnectorAccessRoutes,
  ],
});
const target: ConnectorAccountTarget = Object.freeze({
  kind: "builtin",
  connectorSlug: "public-mcp",
});

function signIn() {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
    orgRole: "org:member" as const,
  };
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return actor;
}

async function connectResearch() {
  const connected = await accept(
    app(builtinConnectorNoAuthGrantContract).connect({
      headers,
      params: { connectorSlug: "public-mcp" },
      body: {
        authMethod: "none",
        account: { intent: "add", displayName: "Research" },
      },
    }),
    [200],
  );
  return connected.body.connectionId;
}

describe("builtin MCP account surfaces", () => {
  it("builtin-mcp-account-surfaces-003 manages a Chat's MCP account selection through disable and re-enable", async () => {
    const actor = signIn();
    const [connectionId, thread] = await Promise.all([
      connectResearch(),
      accept(
        app(chatThreadsContract).create({ headers, body: { model: null } }),
        [201],
      ),
    ]);
    const threadId = thread.body.id;
    const selection = { connectionId, target };
    const setOverride = (enabled: boolean) => {
      return accept(
        app(chatConnectorAccessContract).updateAccountPolicy({
          headers,
          params: { connectionId },
          body: { target, policy: enabled ? "allow-always" : "deny" },
        }),
        [200],
      );
    };

    const initialInventory = await runSelections.withThreadRun(
      actor,
      threadId,
      async ({ headers: runHeaders, api }) => {
        const updated = await accept(
          api.select({ headers: runHeaders, body: selection }),
          [200],
        );
        expect(updated.body).toStrictEqual(selection);
        return (
          await accept(api.list({ headers: runHeaders, query: {} }), [200])
        ).body;
      },
    );
    expect(initialInventory.accounts).toContainEqual(
      expect.objectContaining({
        target,
        connectionId,
        enabled: true,
        isCurrent: true,
      }),
    );
    const [inspection, initialImpact] = await Promise.all([
      accept(
        app(connectorAccountsContract).inspect({
          headers,
          body: { selections: [selection] },
        }),
        [200],
      ),
      accept(
        app(connectorAccountsContract).deletionImpact({
          headers,
          params: { connectionId },
          query: target,
        }),
        [200],
      ),
    ]);
    expect(inspection.body.results[0]?.kind).toBe("available");
    expect(initialImpact.body).toStrictEqual({
      connectionId,
      explicitSelectionCount: 1,
      hasSibling: false,
    });

    await setOverride(false);
    const disabledPolicies = await accept(
      app(chatConnectorAccessContract).accountPolicies({
        headers,
        query: target,
      }),
      [200],
    );
    expect(disabledPolicies.body).toStrictEqual([
      { connectionId, allowed: false, enabled: false, expiresAt: null },
    ]);
    await runSelections.withThreadRun(
      actor,
      threadId,
      async ({ headers: runHeaders, api }) => {
        await accept(
          api.select({ headers: runHeaders, body: selection }),
          [400],
        );
      },
    );

    await setOverride(true);
    const restoredInventory = await runSelections.withThreadRun(
      actor,
      threadId,
      async ({ headers: runHeaders, api }) => {
        const updated = await accept(
          api.select({ headers: runHeaders, body: selection }),
          [200],
        );
        expect(updated.body).toStrictEqual(selection);
        return (
          await accept(api.list({ headers: runHeaders, query: {} }), [200])
        ).body;
      },
    );
    expect(restoredInventory.accounts).toContainEqual(
      expect.objectContaining({
        target,
        connectionId,
        enabled: true,
        isCurrent: true,
      }),
    );
  });

  it("builtin-mcp-account-surfaces-002 manages a public MCP account through ordinary connector endpoints", async () => {
    signIn();
    const connectionId = await connectResearch();
    const accounts = app(connectorAccountsContract);

    const [list, connections, detail, scopeDiff, impact, inspection] =
      await Promise.all([
        accept(app(builtinConnectorsMainContract).list({ headers }), [200]),
        accept(
          accounts.connections({
            headers,
            query: { kind: "builtin", connectorSlug: "public-mcp", limit: 50 },
          }),
          [200],
        ),
        accept(
          accounts.connection({
            headers,
            params: { connectionId },
            query: target,
          }),
          [200],
        ),
        accept(
          accounts.scopeDiff({
            headers,
            params: { connectionId },
            query: { connectorSlug: "public-mcp" },
          }),
          [200],
        ),
        accept(
          accounts.deletionImpact({
            headers,
            params: { connectionId },
            query: target,
          }),
          [200],
        ),
        accept(
          accounts.inspect({
            headers,
            body: { selections: [{ connectionId, target }] },
          }),
          [200],
        ),
      ]);

    expect(
      list.body.connectors.find((connector) => {
        return connector.slug === "public-mcp";
      }),
    ).toMatchObject({ id: connectionId, connectionStatus: "connected" });
    expect(
      connections.body.connections.map((account) => {
        return account.id;
      }),
    ).toStrictEqual([connectionId]);
    expect(connections.body.defaultConnection?.id).toBe(connectionId);
    expect(detail.body).toMatchObject({
      id: connectionId,
      target,
      displayName: "Research",
    });
    expect(scopeDiff.body.addedScopes).toStrictEqual([]);
    expect(scopeDiff.body.removedScopes).toStrictEqual([]);
    expect(impact.body).toMatchObject({
      connectionId,
      explicitSelectionCount: 0,
    });
    expect(inspection.body.results).toHaveLength(1);
    expect(inspection.body.results[0]).toMatchObject({
      kind: "available",
      connectionId,
      target,
    });

    const defaulted = await accept(
      accounts.setDefault({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [200],
    );
    expect(defaulted.body).toMatchObject({ id: connectionId, isDefault: true });
    const reread = await accept(
      accounts.connection({ headers, params: { connectionId }, query: target }),
      [200],
    );
    expect(reread.body).toMatchObject({
      id: connectionId,
      target,
      displayName: "Research",
    });
  });
});
