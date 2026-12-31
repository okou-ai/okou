import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { cronChatActionReceiptsContract } from "@okouai/api-contracts/contracts/cron";
import { chatActionsRoutes } from "../chat-actions";
import { cronChatActionReceiptsRoutes } from "../cron-chat-action-receipts";
import { teamsConnectContract } from "@okouai/api-contracts/contracts/teams-connect";
import { teamsOauthContract } from "@okouai/api-contracts/contracts/teams-oauth";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/contracts/custom-connectors";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { randomUUID } from "node:crypto";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { teamsConnectRoutes } from "../teams-connect";
import { teamsOauthRoutes } from "../teams-oauth";
import { createBddApi } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
} from "./helpers/api-bdd-connectors";
import {
  deleteOrgMembership$,
  seedOrgMembership$,
} from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import {
  setupTeamsConnectTestEnv,
  teamsConnectFixture,
  type TeamsConnectFixture,
} from "./helpers/teams-connect";

const context = testContext();
const connectors = createConnectorBddApi(context);
const memberships = createStore();

const APP_URL = "https://app.okou.test";
const SETTINGS_URL = `${APP_URL}/settings/teams`;
const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });
const INVALID_STATE = "Invalid connect state.";

interface MicrosoftProfile {
  readonly tenantId: string;
  readonly aadObjectId: string;
  readonly displayName: string;
  readonly principalName: string;
}

function setupEnv(): void {
  setupTeamsConnectTestEnv(APP_URL);
  mockEnv("MICROSOFT_OAUTH_CLIENT_ID", "teams-client");
  mockEnv("MICROSOFT_OAUTH_CLIENT_SECRET", "teams-secret");
  mockOptionalEnv("MICROSOFT_OAUTH_CLIENT_ID", "teams-client");
  mockOptionalEnv("MICROSOFT_OAUTH_CLIENT_SECRET", "teams-secret");
}

async function seedMember(
  orgId: string,
  userId: string,
  role: "admin" | "member" = "admin",
): Promise<void> {
  await memberships.set(
    seedOrgMembership$,
    { orgId, userId, role },
    context.signal,
  );
}

function profileOf(
  fixture: TeamsConnectFixture,
  overrides: Partial<MicrosoftProfile> = {},
): MicrosoftProfile {
  return {
    tenantId: fixture.teamsTenantId,
    aadObjectId: fixture.teamsAadObjectId,
    displayName: "Ada Lovelace",
    principalName: fixture.teamsUserPrincipalName,
    ...overrides,
  };
}

/** Microsoft accepts any code and answers with this profile. */
function serveMicrosoft(
  profile: MicrosoftProfile,
  grant?: { readonly scope: string; readonly refresh_token?: string },
): string[] {
  const redirectUris: string[] = [];
  server.use(
    http.post(
      "https://login.microsoftonline.com/common/oauth2/v2.0/token",
      async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        redirectUris.push(form.get("redirect_uri") ?? "");
        const claims = Buffer.from(
          JSON.stringify({ tid: profile.tenantId, oid: profile.aadObjectId }),
        ).toString("base64url");
        return HttpResponse.json({
          access_token: "microsoft-access-token",
          id_token: `e30.${claims}.signature`,
          expires_in: 3600,
          ...grant,
        });
      },
    ),
    http.get("https://graph.microsoft.com/v1.0/me", () => {
      return HttpResponse.json({
        id: profile.aadObjectId,
        displayName: profile.displayName,
        userPrincipalName: profile.principalName,
      });
    }),
  );
  return redirectUris;
}

function oauthClient() {
  return setupApp({ context, routes: teamsOauthRoutes })(teamsOauthContract);
}

function signIn(userId: string, orgId: string): void {
  createRouteMocks(context).clerk.session(userId, orgId);
}

function locationOf(response: { readonly headers: Headers }): URL {
  const location = response.headers.get("location");
  return new URL(location ?? "");
}

async function readStatus(userId: string, orgId: string) {
  signIn(userId, orgId);
  const response = await accept(
    setupApp({ context, routes: teamsConnectRoutes })(
      teamsConnectContract,
    ).getStatus({ headers: SESSION }),
    [200],
  );
  return response.body;
}

async function expectDisconnected(
  userId: string,
  orgId: string,
): Promise<void> {
  const status = await readStatus(userId, orgId);
  expect(status).toMatchObject({
    isConnected: false,
    linkedAccounts: [],
    pendingInstallation: false,
  });
}

/** The signed-in member starts OAuth and receives Microsoft authorization state. */
async function startConnect(userId: string, orgId: string): Promise<string> {
  signIn(userId, orgId);
  const response = await accept(
    oauthClient().connect({ query: {}, extraHeaders: SESSION }),
    [307],
  );
  const state = locationOf(response).searchParams.get("state");
  expect(state).toMatch(/^teams-callback\./u);
  return state ?? "";
}

async function callback(
  query: {
    readonly state?: string;
    readonly code?: string;
    readonly error?: string;
  },
  headers: Record<string, string> = SESSION,
) {
  return await accept(
    oauthClient().callback({ query, extraHeaders: headers }),
    [307],
  );
}

describe("Teams OAuth API routes", () => {
  const fileGrant = {
    scope: "User.Read Files.Read.All",
    refresh_token: "microsoft-refresh-token",
  };

  async function fileConnection(fixture = teamsConnectFixture()) {
    setupEnv();
    const actor = createBddApi(context).user({
      orgId: fixture.orgId,
      userId: fixture.userId,
    });
    await seedMember(fixture.orgId, fixture.userId);
    await connectors.updateFeatureSwitches(actor, {
      [FeatureSwitchKey.TeamsFileConnector]: true,
    });
    return {
      fixture,
      actor,
      accounts: async () => {
        const definitions = await connectors.listCustomConnectors(actor);
        return definitions
          .filter((entry) => {
            return isIntegrationManagedCustomConnector(entry);
          })
          .filter((entry) => {
            return (
              entry.oauthConfig.providerAdapter === "teams" && entry.connected
            );
          });
      },
      start: () => {
        return startConnect(fixture.userId, fixture.orgId);
      },
    };
  }

  it("creates only a managed Teams connector with one personal consent, independently of installation", async () => {
    const { fixture, actor, accounts, start } = await fileConnection();
    const exchanges = serveMicrosoft(profileOf(fixture), fileGrant);
    const install = await accept(
      oauthClient().connect({
        query: { flow: "install" },
        extraHeaders: SESSION,
      }),
      [307],
    );
    expect(locationOf(install).searchParams.get("scope")).toBe(
      "openid profile email User.Read",
    );
    const entry = await readStatus(fixture.userId, fixture.orgId);
    const opened = await accept(
      oauthClient().connect({
        query: {
          connectState:
            new URL(entry.connectUrl ?? "").searchParams.get("connectState") ??
            "",
        },
      }),
      [307],
    );
    const url = locationOf(opened);
    expect(url.searchParams.get("scope")?.split(" ").sort()).toStrictEqual(
      [
        "openid",
        "profile",
        "email",
        "User.Read",
        "offline_access",
        "Files.Read.All",
      ].sort(),
    );
    const query = {
      state: url.searchParams.get("state") ?? "",
      code: "file-consent",
    };
    signIn(fixture.userId, fixture.orgId);
    expect(locationOf(await callback(query)).searchParams.get("status")).toBe(
      "connected",
    );
    expect(locationOf(await callback(query)).searchParams.get("error")).toBe(
      INVALID_STATE,
    );
    expect(exchanges).toHaveLength(1);
    await expect(
      readStatus(fixture.userId, fixture.orgId),
    ).resolves.toMatchObject({
      isConnected: true,
      isInstalled: false,
      connectUrl: null,
    });
    await expect(
      connectors.listBuiltinConnectorAccounts(actor, "microsoft-365"),
    ).resolves.toStrictEqual([]);
    const [saved] = await accounts();
    expect(saved).toMatchObject({
      slug: "_teams-files",
      connectedAccountId: expect.any(String),
      prefixTemplates: ["https://graph.microsoft.com/v1.0/shares/"],
      permissionBundleRef: "builtin:teams-files@1",
      oauthConfig: {
        providerAdapter: "teams",
        clientId: "teams-client",
        scopes: [
          "openid",
          "profile",
          "email",
          "User.Read",
          "offline_access",
          "Files.Read.All",
        ],
      },
    });
    expect(JSON.stringify(saved)).not.toContain("teams-secret");
    const id = saved?.id ?? "";
    await connectors.requestDeleteCustomConnector(actor, id, [403]);
    await connectors.requestUpdateCustomConnector(
      actor,
      id,
      manualHttpCustomConnectorCreateBody({
        displayName: "Other",
        prefixTemplates: ["https://example.org/"],
      }),
      [403],
    );
    const again = await callback({ state: await start(), code: "repeat" });
    expect(locationOf(again).searchParams.get("status")).toBe("connected");
    expect(
      (await accounts()).map(({ connectedAccountId }) => {
        return connectedAccountId;
      }),
    ).toStrictEqual([saved?.connectedAccountId]);
  });

  it("offers a signed permissions update for an existing Teams-only account without changing the linked identity", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    const state = await startConnect(fixture.userId, fixture.orgId);
    const { accounts } = await fileConnection(fixture);
    await callback({ state, code: "identity-only" });
    await expect(accounts()).resolves.toStrictEqual([]);
    const linked = await readStatus(fixture.userId, fixture.orgId);
    expect(linked.isConnected).toBeTruthy();
    const connectState =
      new URL(linked.connectUrl ?? "").searchParams.get("connectState") ?? "";
    const opened = await accept(
      oauthClient().connect({ query: { connectState } }),
      [307],
    );
    serveMicrosoft(profileOf(fixture), fileGrant);
    signIn(fixture.userId, fixture.orgId);
    await callback({
      state: locationOf(opened).searchParams.get("state") ?? "",
      code: "add-files",
    });
    await expect(accounts()).resolves.toHaveLength(1);
    await expect(
      readStatus(fixture.userId, fixture.orgId),
    ).resolves.toMatchObject({
      linkedAccounts: linked.linkedAccounts,
      connectUrl: null,
    });
  });

  it.each([
    ["denied", null],
    ["missing file scope", { ...fileGrant, scope: "User.Read" }],
    [
      "unexpected write access",
      { ...fileGrant, scope: "User.Read Files.Read.All Files.ReadWrite.All" },
    ],
    ["missing refresh token", { scope: fileGrant.scope }],
  ] as const)(
    "does not save either account on incomplete consent (%s)",
    async (_, grant) => {
      const { fixture, accounts, start } = await fileConnection();
      serveMicrosoft(profileOf(fixture), grant ?? undefined);
      const state = await start();
      const response = await callback(
        grant
          ? { state, code: "incomplete" }
          : { state, error: "access_denied" },
      );
      expect(locationOf(response).searchParams.get("error")).toBeTruthy();
      await expectDisconnected(fixture.userId, fixture.orgId);
      await expect(accounts()).resolves.toStrictEqual([]);
    },
  );

  it("does not link a file account for someone else's Teams identity", async () => {
    const { fixture, start } = await fileConnection();
    serveMicrosoft(profileOf(fixture), fileGrant);
    await callback({ state: await start(), code: "original" });
    const other = await fileConnection(
      teamsConnectFixture({ orgId: fixture.orgId }),
    );
    const response = await callback({
      state: await other.start(),
      code: "conflict",
    });
    expect(locationOf(response).searchParams.get("error")).toContain(
      "Disconnect",
    );
    await expect(other.accounts()).resolves.toStrictEqual([]);
    await expectDisconnected(other.fixture.userId, fixture.orgId);
  });

  it.each([
    { identity: "same", scope: fileGrant.scope },
    { identity: "same", scope: "User.Read Files.Read.All Files.ReadWrite.All" },
    { identity: "different", scope: fileGrant.scope },
  ])(
    "preserves the full Microsoft 365 grant and default for a $identity identity when Teams receives $scope",
    async ({ identity, scope }) => {
      const { fixture, actor, start, accounts } = await fileConnection();
      const original =
        identity === "same" ? fixture.teamsAadObjectId : randomUUID();
      serveMicrosoft(profileOf(fixture, { aadObjectId: original }), {
        ...fileGrant,
        scope: "User.Read Files.ReadWrite.All Sites.ReadWrite.All",
      });
      const oauth = await connectors.startOauth(
        actor,
        "microsoft-365",
        "oauth",
      );
      const url = new URL(oauth.authorizationUrl);
      expect(url.searchParams.get("scope")).toContain("Files.ReadWrite.All");
      const result = await connectors.completeOauthCallbackResult(
        "microsoft-365",
        {
          code: "standalone",
          state: url.searchParams.get("state") ?? "",
        },
      );
      expect(result.body.status).toBe("success");
      const before = await connectors.listBuiltinConnectorAccounts(
        actor,
        "microsoft-365",
      );
      expect(before).toHaveLength(1);
      serveMicrosoft(profileOf(fixture), { ...fileGrant, scope });
      const response = await callback({ state: await start(), code: "teams" });
      await expect(
        connectors.listBuiltinConnectorAccounts(actor, "microsoft-365"),
      ).resolves.toStrictEqual(before);
      if (scope.includes("Files.ReadWrite.All")) {
        expect(locationOf(response).searchParams.get("error")).toBeTruthy();
        await expect(accounts()).resolves.toHaveLength(0);
        await expectDisconnected(fixture.userId, fixture.orgId);
        return;
      }
      expect(locationOf(response).searchParams.get("status")).toBe("connected");
      await expect(accounts()).resolves.toHaveLength(1);
      signIn(fixture.userId, fixture.orgId);
      await accept(
        setupApp({ context, routes: teamsConnectRoutes })(
          teamsConnectContract,
        ).disconnect({ headers: SESSION, query: {} }),
        [200],
      );
      await expect(accounts()).resolves.toHaveLength(0);
      await expect(
        connectors.listBuiltinConnectorAccounts(actor, "microsoft-365"),
      ).resolves.toStrictEqual(before);
    },
  );

  it("routes chat setup to Teams and resumes only after a matching file grant", async () => {
    const { fixture, start, accounts } = await fileConnection();
    const state = await start();
    const actions = setupApp({ context, routes: chatActionsRoutes })(
      chatActionsContract,
    );
    const cron = setupApp({ context, routes: cronChatActionReceiptsRoutes })(
      cronChatActionReceiptsContract,
    );
    mockEnv("CRON_SECRET", "receipts-operator-test");
    const reconcile = async () => {
      return (
        await accept(
          cron.reconcile({
            headers: { authorization: "Bearer receipts-operator-test" },
          }),
          [200],
        )
      ).body.completed;
    };
    async function open(connectorSlug: string, connectionId?: string) {
      signIn(fixture.userId, fixture.orgId);
      const created = await accept(
        actions.create({
          headers: SESSION,
          body: {
            schemaVersion: 1,
            request: {
              actionType: "connector.connect",
              arguments: { connectorSlug, connectionId },
            },
          },
        }),
        [201],
      );
      const params = { actionId: created.body.actionId };
      const view = await accept(
        actions.get({ headers: SESSION, params }),
        [200],
      );
      expect(view.body.request).toStrictEqual({
        actionType: "channel.connect",
        arguments: { channel: "teams" },
      });
      const target = await accept(
        actions.decide({ headers: SESSION, params, body: { choice: "open" } }),
        [202],
      );
      expect(new URL(target.body.url).pathname).toBe("/settings/teams");
    }
    await open("_teams-files");
    await expect(reconcile()).resolves.toBe(0);
    serveMicrosoft(profileOf(fixture), fileGrant);
    signIn(fixture.userId, fixture.orgId);
    const linked = await callback({ state, code: "bind" });
    expect(locationOf(linked).searchParams.get("status")).toBe("connected");
    await expect(reconcile()).resolves.toBe(1);
    await expect(reconcile()).resolves.toBe(0);
    const [saved] = await accounts();
    await open("custom:" + saved?.id, saved?.connectedAccountId);
    await expect(reconcile()).resolves.toBe(1);
  });

  it("does not authorize a manually created connector with the Teams slug", async () => {
    const { fixture, actor, accounts } = await fileConnection();
    const existing = await connectors.createCustomConnector(
      actor,
      manualHttpCustomConnectorCreateBody({
        slug: "_teams-files",
        displayName: "Other",
        prefixTemplates: ["https://example.org/"],
      }),
    );
    signIn(fixture.userId, fixture.orgId);
    const response = await accept(
      oauthClient().connect({ query: {}, extraHeaders: SESSION }),
      [307],
    );
    expect(locationOf(response).searchParams.get("error")).toBeTruthy();
    await expect(accounts()).resolves.toHaveLength(0);
    await expect(connectors.listCustomConnectors(actor)).resolves.toStrictEqual(
      [existing],
    );
    await expectDisconnected(fixture.userId, fixture.orgId);
  });

  it("shares a managed definition but keeps accounts and disconnects personal", async () => {
    const first = await fileConnection();
    const second = await fileConnection(
      teamsConnectFixture({ orgId: first.fixture.orgId }),
    );
    for (const member of [first, second]) {
      serveMicrosoft(profileOf(member.fixture), fileGrant);
      const linked = await callback({
        state: await member.start(),
        code: "bind",
      });
      expect(locationOf(linked).searchParams.get("status")).toBe("connected");
    }
    const [one] = await first.accounts();
    const [two] = await second.accounts();
    expect(one?.connectedAccountId).toBeTruthy();
    expect(two?.connectedAccountId).toBeTruthy();
    expect(one?.id).toBe(two?.id);
    expect(one?.connectedAccountId).not.toBe(two?.connectedAccountId);
    signIn(first.fixture.userId, first.fixture.orgId);
    await accept(
      setupApp({ context, routes: teamsConnectRoutes })(
        teamsConnectContract,
      ).disconnect({ headers: SESSION, query: {} }),
      [200],
    );
    await expect(first.accounts()).resolves.toHaveLength(0);
    await expect(second.accounts()).resolves.toStrictEqual([two]);
  });

  it("does not consume the file grant if rollout stops mid-consent", async () => {
    const { fixture, actor, accounts, start } = await fileConnection();
    const exchanges = serveMicrosoft(profileOf(fixture), fileGrant);
    const state = await start();
    await connectors.updateFeatureSwitches(actor, {
      [FeatureSwitchKey.TeamsFileConnector]: false,
    });
    const response = await callback({ state, code: "disabled" });
    expect(locationOf(response).searchParams.get("error")).toBeTruthy();
    expect(exchanges).toStrictEqual([]);
    await expect(accounts()).resolves.toStrictEqual([]);
    await expectDisconnected(fixture.userId, fixture.orgId);
  });

  it("teams-oauth-001 sends a signed-out browser to sign in before a legacy connect link", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();

    const response = await accept(
      oauthClient().connect({
        query: { orgId: fixture.orgId, userId: fixture.userId },
      }),
      [307],
    );

    const location = locationOf(response);
    expect(`${location.origin}${location.pathname}`).toBe(`${APP_URL}/sign-in`);
    expect(response.headers.get("cache-control")).toBe("no-store");
  });

  it("teams-oauth-002 rejects a connect link naming a different workspace member", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    const otherUserId = `user_other_${fixture.fixtureId}`;
    await seedMember(fixture.orgId, fixture.userId);
    await seedMember(fixture.orgId, otherUserId, "member");
    signIn(fixture.userId, fixture.orgId);

    const response = await accept(
      oauthClient().connect({
        query: { orgId: fixture.orgId, userId: otherUserId },
        extraHeaders: SESSION,
      }),
      [307],
    );

    const location = locationOf(response);
    expect(`${location.origin}${location.pathname}`).toBe(SETTINGS_URL);
    expect(location.searchParams.get("error")).toContain(
      "different account or organization",
    );
  });

  it("teams-oauth-003 rejects caller-authored callback state without connecting", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    signIn(fixture.userId, fixture.orgId);
    const forged = Buffer.from(
      JSON.stringify({ orgId: fixture.orgId, userId: fixture.userId }),
    ).toString("base64url");

    const response = await callback({ state: forged, code: "accepted-code" });

    expect(locationOf(response).searchParams.get("error")).toBe(INVALID_STATE);
    await expectDisconnected(fixture.userId, fixture.orgId);
  });

  it("teams-oauth-004 opens a settings link without credentials and completes it once", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    const status = await readStatus(fixture.userId, fixture.orgId);
    const connectState = new URL(status.connectUrl ?? "").searchParams.get(
      "connectState",
    );
    expect(connectState).toBeTruthy();
    const entryQuery = { connectState: connectState ?? "" };

    const opened = await accept(
      oauthClient().connect({ query: entryQuery }),
      [307],
    );
    const authorize = locationOf(opened);
    expect(`${authorize.origin}${authorize.pathname}`).toBe(
      "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
    );
    const state = authorize.searchParams.get("state") ?? "";

    signIn(fixture.userId, fixture.orgId);
    const completed = await callback({ state, code: "first-code" });
    const replayed = await callback({ state, code: "first-code" });
    const reopened = await accept(
      oauthClient().connect({ query: entryQuery }),
      [307],
    );

    expect(locationOf(completed).searchParams.get("status")).toBe("connected");
    expect(locationOf(replayed).searchParams.get("error")).toBe(INVALID_STATE);
    expect(locationOf(reopened).searchParams.get("error")).toBe(
      "This connection link has expired or was already used. Please connect again.",
    );
    const after = await readStatus(fixture.userId, fixture.orgId);
    expect(after.linkedAccounts).toHaveLength(1);
  });

  it("teams-oauth-005 expires an abandoned callback after 15 minutes", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    const startedAt = now();
    mockNow(startedAt);
    const state = await startConnect(fixture.userId, fixture.orgId);

    mockNow(startedAt + 15 * 60 * 1000);
    const response = await callback({ state, code: "late-code" });

    expect(locationOf(response).searchParams.get("error")).toBe(INVALID_STATE);
    await expectDisconnected(fixture.userId, fixture.orgId);
  });

  it("teams-oauth-006 rejects a callback after the signed-in user switches", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    const otherUserId = `user_other_${fixture.fixtureId}`;
    await seedMember(fixture.orgId, fixture.userId);
    await seedMember(fixture.orgId, otherUserId);
    serveMicrosoft(profileOf(fixture));
    const state = await startConnect(fixture.userId, fixture.orgId);

    signIn(otherUserId, fixture.orgId);
    const response = await callback({ state, code: "switched-code" });

    expect(locationOf(response).searchParams.get("error")).toBe(
      "The active account or organization changed. Please reconnect from settings.",
    );
    await expectDisconnected(fixture.userId, fixture.orgId);
  });

  it("teams-oauth-009 returns a provider error with malformed state to the configured app", async () => {
    setupEnv();

    const response = await callback(
      { state: "not-a-teams-state", error: "access_denied" },
      {},
    );

    const location = locationOf(response);
    expect(`${location.origin}${location.pathname}`).toBe(SETTINGS_URL);
    expect(location.searchParams.get("error")).toBe("access_denied");
  });

  it.each([
    "https://pr-59648-api.omby.ai",
    "https://okou-api-preview-pr-59648.vm0.workers.dev",
  ])("registers the configured preview callback under %s", async (origin) => {
    setupEnv();
    mockEnv("APP_URL", "https://pr-59648-app.omby.ai");
    mockEnv("OKOU_API_BACKEND_URL", origin);
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    signIn(fixture.userId, fixture.orgId);
    const response = await accept(
      oauthClient().connect({ query: {}, extraHeaders: SESSION }),
      [307],
    );
    expect(locationOf(response).searchParams.get("redirect_uri")).toBe(
      `${origin}/api/integrations/teams/oauth/callback`,
    );
  });

  it("teams-oauth-010 exchanges the code with the redirect URI recorded at start", async () => {
    setupEnv();
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    const redirectUris = serveMicrosoft(profileOf(fixture));
    const state = await startConnect(fixture.userId, fixture.orgId);
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.test");

    const response = await callback({ state, code: "recorded-code" });

    expect(redirectUris).toStrictEqual([
      "https://api.okou.ai/api/integrations/teams/oauth/callback",
    ]);
    const location = locationOf(response);
    expect(`${location.origin}${location.pathname}`).toBe(SETTINGS_URL);
    expect(Object.fromEntries(location.searchParams)).toStrictEqual({
      status: "connected",
      botName: "Okou",
    });
  });

  it("teams-oauth-011 rejects callback state for a user no longer in the workspace", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    const state = await startConnect(fixture.userId, fixture.orgId);
    await memberships.set(
      deleteOrgMembership$,
      { orgId: fixture.orgId, userId: fixture.userId },
      context.signal,
    );

    const response = await callback({ state, code: "departed-code" });

    const location = locationOf(response);
    expect(`${location.origin}${location.pathname}`).toBe(SETTINGS_URL);
    expect(location.searchParams.get("error")).toBe(INVALID_STATE);
  });

  it("teams-oauth-013 refuses a second owner of a linked Teams identity", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    const secondUserId = `user_second_${fixture.fixtureId}`;
    await seedMember(fixture.orgId, fixture.userId);
    await seedMember(fixture.orgId, secondUserId, "member");
    serveMicrosoft(profileOf(fixture));
    const firstState = await startConnect(fixture.userId, fixture.orgId);
    await callback({ state: firstState, code: "first-owner-code" });

    serveMicrosoft(
      profileOf(fixture, {
        displayName: "Changed Name",
        principalName: `changed-${fixture.fixtureId}@example.test`,
      }),
    );
    const secondState = await startConnect(secondUserId, fixture.orgId);
    const response = await callback({
      state: secondState,
      code: "second-owner-code",
    });

    expect(locationOf(response).searchParams.get("error")).toBe(
      "Disconnect your current Teams account before connecting another identity or organization.",
    );
    const first = await readStatus(fixture.userId, fixture.orgId);
    expect(first.linkedAccounts).toStrictEqual([
      {
        tenantId: fixture.teamsTenantId,
        teamsUserId: null,
        teamsAadObjectId: fixture.teamsAadObjectId,
        displayName: "Ada Lovelace",
        userPrincipalName: fixture.teamsUserPrincipalName,
      },
    ]);
    await expectDisconnected(secondUserId, fixture.orgId);
  });

  it("teams-oauth-017 requires the initiating session before claiming the tenant", async () => {
    setupEnv();
    const fixture = teamsConnectFixture();
    await seedMember(fixture.orgId, fixture.userId);
    serveMicrosoft(profileOf(fixture));
    const state = await startConnect(fixture.userId, fixture.orgId);
    const query = { state, code: `code-${randomUUID()}` };

    const redirected = await callback(query, {});
    const unauthenticated = await accept(
      oauthClient().callback({ query: { ...query, responseMode: "json" } }),
      [401],
    );

    expect(locationOf(redirected).searchParams.get("integration")).toBe(
      "teams",
    );
    expect(unauthenticated.status).toBe(401);
    await expectDisconnected(fixture.userId, fixture.orgId);

    const resumed = await accept(
      oauthClient().callback({
        query: { ...query, responseMode: "json" },
        extraHeaders: SESSION,
      }),
      [200],
    );
    expect(new URL(resumed.body.redirectUrl).searchParams.get("status")).toBe(
      "connected",
    );
    const status = await readStatus(fixture.userId, fixture.orgId);
    expect(status.linkedAccounts).toMatchObject([
      {
        tenantId: fixture.teamsTenantId,
        teamsAadObjectId: fixture.teamsAadObjectId,
      },
    ]);
  });
});
