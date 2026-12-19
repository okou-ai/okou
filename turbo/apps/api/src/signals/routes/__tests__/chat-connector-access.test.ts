import { nowDate } from "../../../lib/time";
import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { createRouteMocks } from "./helpers/route-test";
import { channelsPublishedTo } from "./helpers/realtime-publications";

const context = testContext();

const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const OPENAI = { kind: "builtin", connectorSlug: "openai" } as const;

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function member(orgId = `org_${randomUUID()}`): Member {
  return { userId: `user_${randomUUID()}`, orgId };
}

function signIn(
  actor: Member,
  role: "org:admin" | "org:member" = "org:member",
): void {
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId, role);
}

function accessApi() {
  return setupApp({ context, routes: chatConnectorAccessRoutes })(
    chatConnectorAccessContract,
  );
}

function accountsApi() {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
}

/** Requests run as whichever member signed in last. */
async function addOpenAiAccount(displayName: string): Promise<string> {
  const connected = await accept(
    setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorManualGrantContract,
    ).connect({
      headers,
      params: { connectorSlug: "openai" },
      body: {
        authMethod: "api-token",
        values: { apiKey: `sk-test-${randomUUID()}` },
        account: { intent: "add", displayName },
      },
    }),
    [200],
  );
  return connected.body.connectionId;
}

describe("Chat connector account configuration", () => {
  it("chat-connector-access-005 rejects foreign accounts and mismatched targets", async () => {
    const owner = member();
    signIn(owner);
    const ownAccount = await addOpenAiAccount("Work");
    signIn(member(owner.orgId));
    const colleagueAccount = await addOpenAiAccount("Colleague");
    signIn({ userId: owner.userId, orgId: `org_${randomUUID()}` });
    const otherOrgAccount = await addOpenAiAccount("Elsewhere");

    signIn(owner);
    const foreign = [colleagueAccount, otherOrgAccount, randomUUID()];
    const [own, ...rejected] = await Promise.all([
      accept(
        accountsApi().connection({
          headers,
          params: { connectionId: ownAccount },
          query: OPENAI,
        }),
        [200],
      ),
      ...foreign.flatMap((connectionId) => {
        return [
          accept(
            accessApi().updateAccountPolicy({
              headers,
              params: { connectionId },
              body: { target: OPENAI, policy: "allow-always" },
            }),
            [404],
          ),
          accept(
            accessApi().approveAccount({
              headers,
              params: { connectionId },
              body: { target: OPENAI },
            }),
            [404],
          ),
        ];
      }),
      accept(
        accessApi().updateAccountPolicy({
          headers,
          params: { connectionId: ownAccount },
          body: {
            target: { kind: "builtin", connectorSlug: "slack" },
            policy: "allow-always",
          },
        }),
        [404],
      ),
      accept(
        accessApi().approveAccount({
          headers,
          params: { connectionId: ownAccount },
          body: { target: { kind: "builtin", connectorSlug: "slack" } },
        }),
        [404],
      ),
    ]);
    expect(own.body.id).toBe(ownAccount);
    expect(
      rejected.map((response) => {
        return response.status;
      }),
    ).toStrictEqual(
      Array.from({ length: 8 }, () => {
        return 404;
      }),
    );

    const ownPolicies = await accept(
      accessApi().accountPolicies({ headers, query: OPENAI }),
      [200],
    );
    expect(ownPolicies.body).toStrictEqual([
      {
        connectionId: ownAccount,
        allowed: true,
        enabled: true,
        expiresAt: null,
      },
    ]);
  });

  it("pf-328 projects the saved member policy through account policies and member overview", async () => {
    signIn(member());
    const connectionId = await addOpenAiAccount("Work");
    const api = accessApi();
    await accept(
      api.updateAccountPolicy({
        headers,
        params: { connectionId },
        body: { target: OPENAI, policy: "deny" },
      }),
      [200],
    );
    const overview = setupApp({ context, routes: connectedConnectorsRoutes })(
      chatConnectorAccessContract,
    );
    const [policies, summary] = await Promise.all([
      accept(api.accountPolicies({ headers, query: OPENAI }), [200]),
      accept(overview.memberOverviewTarget({ headers, query: OPENAI }), [200]),
    ]);
    expect(policies.headers.get("cache-control")).toBe("no-store");
    expect(policies.body).toStrictEqual([
      { connectionId, allowed: false, enabled: false, expiresAt: null },
    ]);
    expect(summary.body).toStrictEqual([
      expect.objectContaining({
        target: OPENAI,
        accounts: [expect.objectContaining({ connectionId, enabled: false })],
      }),
    ]);
  });

  it("uses the selected account duration and preserves a longer existing approval", async () => {
    signIn(member());
    const connectionId = await addOpenAiAccount("Work");
    const api = accessApi();
    const params = { connectionId };
    await accept(
      api.updateAccountPolicy({
        headers,
        params,
        body: { target: OPENAI, policy: "deny" },
      }),
      [200],
    );
    const grant = await accept(
      api.approveAccount({
        headers,
        params,
        body: { target: OPENAI, expiresIn: "24h" },
      }),
      [200],
    );
    expect(grant.body).toMatchObject({ enabled: true });
    expect(
      Date.parse(grant.body.expiresAt ?? "") - nowDate().getTime(),
    ).toBeGreaterThan(23 * 3_600_000);
    const shorter = await accept(
      api.approveAccount({ headers, params, body: { target: OPENAI } }),
      [200],
    );
    expect(shorter.body.expiresAt).toBe(grant.body.expiresAt);
  });

  it("publishes connectorAccountAccessChanged when approving or updating an account policy", async () => {
    const actor = member();
    signIn(actor);
    const connectionId = await addOpenAiAccount("Work");
    const api = accessApi();

    await accept(
      api.approveAccount({
        headers,
        params: { connectionId },
        body: { target: OPENAI },
      }),
      [200],
    );
    expect(
      channelsPublishedTo(context.mocks, "connectorAccountAccessChanged"),
    ).toStrictEqual([`user-org:${actor.userId}:${actor.orgId}:member`]);

    await accept(
      api.updateAccountPolicy({
        headers,
        params: { connectionId },
        body: { target: OPENAI, policy: "deny" },
      }),
      [200],
    );
    expect(
      channelsPublishedTo(context.mocks, "connectorAccountAccessChanged"),
    ).toStrictEqual([
      `user-org:${actor.userId}:${actor.orgId}:member`,
      `user-org:${actor.userId}:${actor.orgId}:member`,
    ]);
  });
});
