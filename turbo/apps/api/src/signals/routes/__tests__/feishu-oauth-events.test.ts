import { startOAuth, completeOAuth } from "./helpers/connector-oauth-client";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { connectorOAuthCompletionRoutes } from "../connector-oauth-completion";
import { setupMembershipStore } from "./helpers/membership-store";
import { seedOrgMembership$ } from "./helpers/org-membership";
import {
  createCipheriv,
  createHash,
  randomBytes,
  randomUUID,
} from "node:crypto";

import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import {
  customConnectorByIdContract,
  customConnectorOAuth2Contract,
  customConnectorProposalContract,
  customConnectorsContract,
  customConnectorValuesContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { feishuBrowserConnectContract } from "@okouai/api-contracts/contracts/feishu-browser-connect";
import {
  FEISHU_OAUTH_SCOPES,
  feishuConnectContract,
  larkConnectContract,
} from "@okouai/api-contracts/contracts/feishu-connect";
import {
  feishuOauthCallbackQuerySchema,
  feishuOauthContract,
} from "@okouai/api-contracts/contracts/feishu-oauth";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { useClerkMembershipHttp } from "./helpers/clerk-http";
import { beforeEach, describe, expect, it, test } from "vitest";
import { boolean, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { customConnectorsRoutes } from "../custom-connectors";
import { feishuBrowserConnectRoutes } from "../feishu-browser-connect";
import { feishuConnectRoutes } from "../feishu-connect";
import { feishuEventsRoutes } from "../feishu-events";
import { feishuOauthRoutes } from "../feishu-oauth";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowStorageHttp } from "./helpers/workflow-storage-http";

const context = testContext();
const memberships = setupMembershipStore();

beforeEach(useClerkMembershipHttp);

const FEISHU_API = "https://open.feishu.cn";
const minutesScopes = [
  "minutes:minutes.search:read",
  "minutes:minutes.basic:read",
  "minutes:minutes.artifacts:read",
  "minutes:minutes.transcript:export",
  "vc:meeting.meetingid:read",
  "vc:note:read",
] as const;

function serveFeishuAppScopes(
  appId: string,
  scopes: readonly { scope: string; token_types: string[] }[],
) {
  server.use(
    http.get(
      `${FEISHU_API}/open-apis/application/v6/applications/me`,
      ({ request }) => {
        if (
          !request.headers.get("authorization")?.startsWith("Bearer tenant-")
        ) {
          return new HttpResponse(null, { status: 401 });
        }
        return HttpResponse.json({
          code: 0,
          data: { app: { app_id: appId, scopes } },
        });
      },
    ),
  );
}

type Platform = "feishu" | "lark";

const PLATFORMS = {
  feishu: {
    apiOrigin: FEISHU_API,
    accountsOrigin: "https://accounts.feishu.cn",
    appLinkOrigin: "https://applink.feishu.cn",
    callbackPath: "/connectors/feishu/callback",
    contract: feishuConnectContract,
    featureSwitch: FeatureSwitchKey.FeishuIntegration,
  },
  lark: {
    apiOrigin: "https://open.larksuite.com",
    accountsOrigin: "https://accounts.larksuite.com",
    appLinkOrigin: "https://applink.larksuite.com",
    callbackPath: "/integrations/lark/callback",
    contract: larkConnectContract,
    featureSwitch: FeatureSwitchKey.LarkIntegration,
  },
} as const;

interface Actor {
  readonly userId: string;
  readonly orgId: string;
  readonly role?: "org:admin" | "org:member";
}

async function signIn(actor: Actor): Promise<{ authorization: string }> {
  await memberships().set(
    seedOrgMembership$,
    { ...actor, role: actor.role === "org:member" ? "member" : "admin" },
    context.signal,
  );
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.role,
  );
  return { authorization: "Bearer clerk-session" };
}

function encryptFor(encryptKey: string, payload: unknown): string {
  const iv = randomBytes(16);
  const cipher = createCipheriv(
    "aes-256-cbc",
    createHash("sha256").update(encryptKey).digest(),
    iv,
  );
  const encrypted = Buffer.concat([
    cipher.update(JSON.stringify(payload), "utf8"),
    cipher.final(),
  ]);
  return JSON.stringify({
    encrypt: Buffer.concat([iv, encrypted]).toString("base64"),
  });
}

interface SignedDelivery {
  readonly timestamp?: number;
  readonly signature?: string;
}

async function deliver(
  callbackUrl: string,
  body: string,
  encryptKey: string,
  delivery: SignedDelivery = {},
) {
  const timestamp = String(delivery.timestamp ?? Math.floor(now() / 1000));
  const nonce = randomUUID();
  const signature =
    delivery.signature ??
    createHash("sha256")
      .update(`${timestamp}${nonce}${encryptKey}${body}`)
      .digest("hex");
  const request = setupRawAppRequest({ context, routes: feishuEventsRoutes });
  return await request(callbackUrl, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "x-lark-request-timestamp": timestamp,
      "x-lark-request-nonce": nonce,
      "x-lark-signature": signature,
    },
    body,
  });
}

async function postUnsigned(callbackUrl: string, body: string) {
  const request = setupRawAppRequest({ context, routes: feishuEventsRoutes });
  return await request(callbackUrl, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body,
  });
}

interface InstalledBot {
  readonly admin: Actor;
  readonly appId: string;
  readonly installationId: string;
  readonly callbackUrl: string;
  readonly verificationToken: string;
  readonly encryptKey: string;
  readonly botOpenId: string;
}

async function installFeishuBot(
  platform: Platform = "feishu",
): Promise<InstalledBot> {
  const apiOrigin = PLATFORMS[platform].apiOrigin;
  const admin = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  const appId = `cli_${randomUUID()}`;
  const botOpenId = `ou_bot_${randomUUID()}`;
  const verificationToken = `token-${randomUUID()}`;
  const encryptKey = `encrypt-${randomUUID()}`;
  server.use(
    http.post(
      `${apiOrigin}/open-apis/auth/v3/tenant_access_token/internal`,
      () => {
        return HttpResponse.json({
          code: 0,
          tenant_access_token: `tenant-${randomUUID()}`,
          expire: 7200,
        });
      },
    ),
    http.get(`${apiOrigin}/open-apis/bot/v3/info`, () => {
      return HttpResponse.json({
        code: 0,
        bot: { open_id: botOpenId, app_name: "Okou Feishu" },
      });
    }),
  );
  installWorkflowStorageHttp(context);
  await updateFeatureSwitchesForUser(context, admin, {
    [PLATFORMS[platform].featureSwitch]: true,
  });
  const configured = await accept(
    feishuClient(platform).setup({
      headers: await signIn(admin),
      body: {
        appId,
        appSecret: "app-secret",
        verificationToken,
        encryptKey,
      },
    }),
    [200],
  );
  const { installationId, callbackUrl } = configured.body;
  if (!installationId || !callbackUrl) {
    throw new Error("Expected a configured Feishu installation");
  }
  return {
    admin,
    appId,
    installationId,
    callbackUrl,
    verificationToken,
    encryptKey,
    botOpenId,
  };
}

function feishuClient(platform: Platform = "feishu") {
  return setupApp({ context, routes: feishuConnectRoutes })(
    PLATFORMS[platform].contract,
  );
}

async function completeSetup(
  bot: InstalledBot,
  platform: Platform = "feishu",
): Promise<void> {
  await accept(
    feishuClient(platform).updateInstallation({
      headers: await signIn(bot.admin),
      params: { installationId: bot.installationId },
      body: { setupCompleted: true },
    }),
    [200],
  );
}

async function readStatus(admin: Actor) {
  const status = await accept(
    feishuClient().getStatus({ headers: await signIn(admin) }),
    [200],
  );
  return status.body;
}

const ORIGINS = {
  app: "https://app.okou-origin.test",
  api: "https://api.okou-origin.test",
} as const;

function useSeparateOrigins(appOrigin: string): void {
  mockEnv("APP_URL", appOrigin);
  mockEnv("OKOU_API_BACKEND_URL", ORIGINS.api);
}

function oauthClient() {
  return setupApp({ context, routes: feishuOauthRoutes })(feishuOauthContract);
}

function connectorAccountsClient() {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
}

async function startAuthorization(connectUrl: string): Promise<URL> {
  const started = await accept(
    oauthClient().connect({
      query: { state: new URL(connectUrl).searchParams.get("state") ?? "" },
    }),
    [307],
  );
  return new URL(started.headers.get("location") ?? "");
}

type CallbackQuery = ReturnType<typeof feishuOauthCallbackQuerySchema.parse>;

async function completeAuthorization(query: CallbackQuery) {
  return await accept(
    oauthClient().callback({
      headers: { authorization: "Bearer clerk-session" },
      query,
    }),
    [200, 307],
  );
}

interface TokenExchange {
  readonly redirectUri: unknown;
}

function acceptFeishuAuthorization(
  platform: Platform,
  openId: string,
  tenantKey = "tenant_member",
): TokenExchange[] {
  const apiOrigin = PLATFORMS[platform].apiOrigin;
  const exchanges: TokenExchange[] = [];
  server.use(
    http.post(
      `${apiOrigin}/open-apis/authen/v2/oauth/token`,
      async ({ request }) => {
        const body = object({ redirect_uri: string() }).parse(
          await request.json(),
        );
        exchanges.push({ redirectUri: body.redirect_uri });
        return HttpResponse.json({
          code: 0,
          access_token: `u-${randomUUID()}`,
          refresh_token: `r-${randomUUID()}`,
          expires_in: 7200,
        });
      },
    ),
    http.get(`${apiOrigin}/open-apis/authen/v1/user_info`, () => {
      return HttpResponse.json({
        code: 0,
        data: { open_id: openId, name: "Feishu Member", tenant_key: tenantKey },
      });
    }),
    http.post(`${apiOrigin}/open-apis/im/v1/messages`, () => {
      return HttpResponse.json({
        code: 0,
        data: { message_id: `om_${randomUUID()}`, chat_id: "oc_welcome" },
      });
    }),
  );
  return exchanges;
}

interface ProviderMessage {
  readonly content: string;
}

function captureBotMessages(platform: Platform): ProviderMessage[] {
  const apiOrigin = PLATFORMS[platform].apiOrigin;
  const messages: ProviderMessage[] = [];
  const record = async (request: Request) => {
    const body = object({ content: string() }).parse(await request.json());
    messages.push({ content: body.content });
    return HttpResponse.json({
      code: 0,
      data: { message_id: `om_${randomUUID()}`, chat_id: "oc_dm" },
    });
  };
  server.use(
    http.post(`${apiOrigin}/open-apis/im/v1/messages`, ({ request }) => {
      return record(request);
    }),
    http.post(
      `${apiOrigin}/open-apis/im/v1/messages/:messageId/reply`,
      ({ request }) => {
        return record(request);
      },
    ),
  );
  return messages;
}

function sendDirectMessage(
  bot: InstalledBot,
  sender: { readonly openId: string; readonly tenantKey: string },
) {
  return deliver(
    bot.callbackUrl,
    encryptFor(bot.encryptKey, {
      schema: "2.0",
      header: {
        event_id: randomUUID(),
        event_type: "im.message.receive_v1",
        tenant_key: sender.tenantKey,
        app_id: bot.appId,
        token: bot.verificationToken,
      },
      event: {
        sender: {
          sender_id: { open_id: sender.openId },
          sender_type: "user",
        },
        message: {
          message_id: `om_${randomUUID()}`,
          chat_id: `oc_dm_${randomUUID()}`,
          chat_type: "p2p",
          message_type: "text",
          content: JSON.stringify({ text: "hello" }),
        },
      },
    }),
    bot.encryptKey,
  );
}

function connectLinkIn(messages: readonly ProviderMessage[]): URL {
  const escapedOrigin = ORIGINS.app.replaceAll(".", String.raw`\.`);
  for (const message of messages) {
    const match = new RegExp(`${escapedOrigin}[^"\\s)]*`).exec(
      message.content.replaceAll(String.raw`\u0026`, "&"),
    );
    if (match) {
      return new URL(match[0]);
    }
  }
  throw new Error("Expected a connection link from the bot");
}

function browserConnectClient() {
  return setupApp({ context, routes: feishuBrowserConnectRoutes })(
    feishuBrowserConnectContract,
  );
}

function messageLinkInput(link: URL) {
  return {
    installationId: link.searchParams.get("installationId") ?? "",
    openId: link.searchParams.get("openId") ?? "",
    chatId: link.searchParams.get("chatId") ?? "",
    ts: Number(link.searchParams.get("ts")),
    sig: link.searchParams.get("sig") ?? "",
  };
}

async function connectFromMessageLink(platform: Platform) {
  useSeparateOrigins(ORIGINS.app);
  const bot = await installFeishuBot(platform);
  await completeSetup(bot, platform);
  serveFeishuAppScopes(
    bot.appId,
    minutesScopes.map((scope) => {
      return { scope, token_types: ["tenant", "user"] };
    }),
  );
  const sender = {
    openId: `ou_${randomUUID()}`,
    tenantKey: `tenant_${randomUUID()}`,
  };
  const messages = captureBotMessages(platform);
  const exchanges = acceptFeishuAuthorization(
    platform,
    sender.openId,
    sender.tenantKey,
  );

  const delivered = await sendDirectMessage(bot, sender);
  expect(delivered.status).toBe(200);
  const link = connectLinkIn(messages);

  const connected = await accept(
    browserConnectClient().connectFromApp({
      headers: await signIn(bot.admin),
      body: messageLinkInput(link),
    }),
    [200],
  );
  const authorize = new URL(connected.body.openUrl);
  const state = authorize.searchParams.get("state") ?? "";

  const completed = await completeAuthorization({
    state,
    code: "authorization-code",
    responseMode: "json",
  });
  if (completed.status !== 200) {
    throw new Error("Expected a JSON completion redirect");
  }
  return {
    linkOrigin: link.origin,
    scopes: authorize.searchParams.get("scope")?.split(" "),
    authorizeOrigin: authorize.origin,
    authorizeRedirectUri: authorize.searchParams.get("redirect_uri"),
    hexState: /^[0-9a-f]{64}$/.test(state),
    completionOrigin: new URL(completed.body.redirectUrl).origin,
    exchanges,
  };
}

function customConnectorsClient() {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorsContract,
  );
}

function customConnectorByIdClient() {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorByIdContract,
  );
}

function customConnectorValuesClient() {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorValuesContract,
  );
}

function customConnectorOAuth2Client() {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorOAuth2Contract,
  );
}

function customConnectorProposalClient() {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorProposalContract,
  );
}

function connectedConnectorsClient() {
  return setupApp({ context, routes: connectedConnectorsRoutes })(
    connectedConnectorsContract,
  );
}

interface WelcomeDelivery {
  readonly receiveIdType: string | null;
  readonly receiveId: string;
  readonly msgType: string;
}

function acceptFeishuAuthorizationWithWelcome(
  platform: Platform,
  openId: string,
  tenantKey = "tenant_member",
): {
  readonly exchanges: TokenExchange[];
  readonly welcomes: WelcomeDelivery[];
} {
  const apiOrigin = PLATFORMS[platform].apiOrigin;
  const exchanges: TokenExchange[] = [];
  const welcomes: WelcomeDelivery[] = [];
  server.use(
    http.post(
      `${apiOrigin}/open-apis/authen/v2/oauth/token`,
      async ({ request }) => {
        const body = object({ redirect_uri: string() }).parse(
          await request.json(),
        );
        exchanges.push({ redirectUri: body.redirect_uri });
        return HttpResponse.json({
          code: 0,
          access_token: `u-${randomUUID()}`,
          refresh_token: `r-${randomUUID()}`,
          expires_in: 7200,
        });
      },
    ),
    http.get(`${apiOrigin}/open-apis/authen/v1/user_info`, () => {
      return HttpResponse.json({
        code: 0,
        data: { open_id: openId, name: "Feishu Member", tenant_key: tenantKey },
      });
    }),
    http.post(`${apiOrigin}/open-apis/im/v1/messages`, async ({ request }) => {
      const body = object({
        receive_id: string(),
        msg_type: string(),
      }).parse(await request.json());
      welcomes.push({
        receiveIdType: new URL(request.url).searchParams.get("receive_id_type"),
        receiveId: body.receive_id,
        msgType: body.msg_type,
      });
      return HttpResponse.json({
        code: 0,
        data: { message_id: `om_${randomUUID()}`, chat_id: "oc_welcome" },
      });
    }),
  );
  return { exchanges, welcomes };
}

async function installBotWithMember(
  platform: Platform,
  appOrigin: string = ORIGINS.app,
) {
  useSeparateOrigins(appOrigin);
  const bot = await installFeishuBot(platform);
  await completeSetup(bot, platform);
  const member: Actor = {
    userId: `user_${randomUUID()}`,
    orgId: bot.admin.orgId,
    role: "org:member",
  };
  await updateFeatureSwitchesForUser(context, member, {
    [PLATFORMS[platform].featureSwitch]: true,
  });
  return {
    bot,
    member,
    appCallback: `${appOrigin}${PLATFORMS[platform].callbackPath}`,
  };
}

async function assertManagedConnectorAndForbiddenMutations(platform: Platform) {
  const { bot } = await installBotWithMember(platform);
  const apiPrefix = `${PLATFORMS[platform].apiOrigin}/open-apis/`;

  const listed = await accept(
    customConnectorsClient().list({ headers: await signIn(bot.admin) }),
    [200],
  );
  expect(listed.body.connectors).toHaveLength(1);
  const connector = listed.body.connectors[0];
  if (
    !connector ||
    connector.kind !== "http" ||
    connector.authMode !== "oauth"
  ) {
    throw new Error("Expected one integration-managed OAuth HTTP connector");
  }
  expect(connector.prefixTemplates).toStrictEqual([apiPrefix]);
  expect(connector.permissionBundleRef).toBe("builtin:feishu@1");
  expect(connector.oauthConfig.providerAdapter).toBe("feishu");
  expect(connector.oauthConfig.scopes).toStrictEqual([...FEISHU_OAUTH_SCOPES]);
  expect(connector.skillMarkdown).toContain(apiPrefix);
  expect("connected" in connector && connector.connected).toBeFalsy();

  const bundle = await accept(
    customConnectorByIdClient().permissions({
      headers: await signIn(bot.admin),
      params: { id: connector.id },
    }),
    [200],
  );
  expect(bundle.body.ref).toBe("builtin:feishu@1");

  const adminBriefs = await accept(
    connectedConnectorsClient().list({ headers: await signIn(bot.admin) }),
    [200],
  );
  expect(adminBriefs.body.customConnectors).toStrictEqual([]);

  const adminStatus = await accept(
    feishuClient(platform).getStatus({ headers: await signIn(bot.admin) }),
    [200],
  );
  expect(adminStatus.body).toMatchObject({
    isInstalled: true,
    isConnected: false,
  });

  const expectedForbidden = {
    error: { message: "This connector is managed by its integration" },
  };
  const updated = await accept(
    customConnectorByIdClient().update({
      headers: await signIn(bot.admin),
      params: { id: connector.id },
      body: {
        kind: "http",
        displayName: "Renamed connector",
        prefixTemplates: [apiPrefix],
        fields: [],
        headerInjections: [],
        queryInjections: [],
        authMode: "none",
      },
    }),
    [403],
  );
  expect(updated.body).toMatchObject(expectedForbidden);

  const deleted = await accept(
    customConnectorByIdClient().delete({
      headers: await signIn(bot.admin),
      params: { id: connector.id },
    }),
    [403],
  );
  expect(deleted.body).toMatchObject(expectedForbidden);

  const valuesSet = await accept(
    customConnectorValuesClient().set({
      headers: await signIn(bot.admin),
      params: { id: connector.id },
      body: {
        values: [],
        account: { intent: "add" },
      },
    }),
    [403],
  );
  expect(valuesSet.body).toMatchObject(expectedForbidden);

  const proposalSaved = await accept(
    customConnectorProposalClient().save({
      headers: await signIn(bot.admin),
      body: {
        proposal: {
          operation: "update",
          connectorId: connector.id,
          displayName: "Proposed connector",
          prefixTemplates: [apiPrefix],
          fields: [
            {
              key: "token",
              kind: "secret",
              label: "Token",
              required: true,
            },
          ],
          headerInjections: [
            {
              name: "Authorization",
              valueTemplate: "Bearer {{secrets.token}}",
            },
          ],
          queryInjections: [],
        },
        values: [{ key: "token", kind: "secret", value: "proposal-token" }],
      },
    }),
    [403],
  );
  expect(proposalSaved.body).toMatchObject(expectedForbidden);
  return {
    permissionBundleRef: connector.permissionBundleRef,
    adminConnected: adminStatus.body.isConnected,
    forbiddenStatuses: [
      updated.status,
      deleted.status,
      valuesSet.status,
      proposalSaved.status,
    ],
  };
}

async function assertCustomConnectorOAuthConnectAndReconnect(
  platform: Platform,
) {
  const { bot, member, appCallback } = await installBotWithMember(platform);
  const memberOpenId = `ou_custom_${randomUUID()}`;
  const { exchanges } = acceptFeishuAuthorizationWithWelcome(
    platform,
    memberOpenId,
  );

  const listed = await accept(
    customConnectorsClient().list({ headers: await signIn(member) }),
    [200],
  );
  const connector = listed.body.connectors[0];
  if (!connector) {
    throw new Error("Expected managed custom connector");
  }
  const target = {
    kind: "custom" as const,
    customConnectorId: connector.id,
  };

  // Start initial connect through custom-connector OAuth start.
  const started = await accept(
    startOAuth(context, async ({ extraHeaders, completion }) => {
      return customConnectorOAuth2Client().start({
        extraHeaders,
        headers: await signIn(member),
        params: { id: connector.id },
        body: { completion, account: { intent: "add" } },
      });
    }),
    [200],
  );
  if (started.body.result !== "authorization") {
    throw new Error("Expected OAuth authorization response");
  }
  const authorizeUrl = new URL(started.body.authorizationUrl);
  expect(authorizeUrl.origin).toBe(PLATFORMS[platform].accountsOrigin);
  expect(authorizeUrl.searchParams.get("client_id")).toBe(bot.appId);
  expect(authorizeUrl.searchParams.get("redirect_uri")).toBe(appCallback);

  const completed = await accept(
    completeOAuth(
      context,
      { kind: "custom" },
      {
        code: "custom-connect-code",
        state: authorizeUrl.searchParams.get("state") ?? "",
      },
    ),
    [200],
  );
  expect(completed.body).toMatchObject({
    status: "success",
    customConnectorId: connector.id,
    username: "Feishu Member",
  });
  expect(exchanges.at(-1)).toStrictEqual({ redirectUri: appCallback });

  // OAuth completion receipt and exact read-only account lookup succeed.
  const receipt = await accept(
    connectorAccountsClient().oauthCompletion({
      headers: await signIn(member),
      params: { attemptId: started.body.oauthAttemptId },
      query: target,
    }),
    [200],
  );
  const connectionId = receipt.body.connectionId;

  const account = await accept(
    connectorAccountsClient().connection({
      headers: await signIn(member),
      params: { connectionId },
      query: target,
    }),
    [200],
  );
  expect(account.body).toMatchObject({
    id: connectionId,
    target,
    connectionStatus: "connected",
    externalUsername: "Feishu Member",
  });

  const inspected = await accept(
    connectorAccountsClient().inspect({
      headers: await signIn(member),
      query: { includeReconnectAction: "true" },
      body: { selections: [{ target, connectionId }] },
    }),
    [200],
  );
  expect(inspected.body.results).toStrictEqual([
    expect.objectContaining({
      kind: "available",
      connectionId,
      target,
      connectionStatus: "connected",
      externalUsername: "Feishu Member",
    }),
  ]);

  // Generic account list and write operations remain unavailable.
  const headers = await signIn(member);
  await accept(
    connectorAccountsClient().connections({
      headers,
      query: { ...target, limit: 10 },
    }),
    [404],
  );
  await accept(
    connectorAccountsClient().rename({
      headers,
      params: { connectionId },
      body: { target, displayName: "Renamed" },
    }),
    [404],
  );
  await accept(
    connectorAccountsClient().setDefault({
      headers,
      params: { connectionId },
      body: { target },
    }),
    [404],
  );
  await accept(
    connectorAccountsClient().delete({
      headers,
      params: { connectionId },
      body: { target },
    }),
    [404],
  );

  // Reconnect the exact account in place through custom-connector OAuth start.
  serveFeishuAppScopes(bot.appId, [
    { scope: "vc:note:read", token_types: ["user"] },
  ]);
  const reconnectStarted = await accept(
    startOAuth(context, async ({ extraHeaders, completion }) => {
      return customConnectorOAuth2Client().start({
        extraHeaders,
        headers: await signIn(member),
        params: { id: connector.id },
        body: { completion, account: { intent: "reconnect", connectionId } },
      });
    }),
    [200],
  );
  if (reconnectStarted.body.result !== "authorization") {
    throw new Error("Expected OAuth authorization response on reconnect");
  }
  const reconnectAuthorize = new URL(reconnectStarted.body.authorizationUrl);
  expect(reconnectAuthorize.searchParams.get("redirect_uri")).toBe(appCallback);
  expect(
    reconnectAuthorize.searchParams.get("scope")?.split(" "),
  ).toStrictEqual(
    platform === "feishu"
      ? [...FEISHU_OAUTH_SCOPES, "vc:note:read"]
      : [...FEISHU_OAUTH_SCOPES],
  );
  const reconnectDone = await accept(
    completeOAuth(
      context,
      { kind: "custom" },
      {
        code: "custom-reconnect-code",
        state: reconnectAuthorize.searchParams.get("state") ?? "",
      },
    ),
    [200],
  );
  expect(reconnectDone.body).toMatchObject({
    status: "success",
    customConnectorId: connector.id,
  });
  const reconnectReceipt = await accept(
    connectorAccountsClient().oauthCompletion({
      headers: await signIn(member),
      params: { attemptId: reconnectStarted.body.oauthAttemptId },
      query: target,
    }),
    [200],
  );
  expect(reconnectReceipt.body.connectionId).toBe(connectionId);

  // Calling with intent "add" on an existing connection resolves to the same account.
  const addOnExisting = await accept(
    startOAuth(context, async ({ extraHeaders, completion }) => {
      return customConnectorOAuth2Client().start({
        extraHeaders,
        headers: await signIn(member),
        params: { id: connector.id },
        body: { completion, account: { intent: "add" } },
      });
    }),
    [200],
  );
  if (addOnExisting.body.result !== "authorization") {
    throw new Error("Expected OAuth authorization response on add retry");
  }
  const addError = await accept(
    completeOAuth(
      context,
      { kind: "custom" },
      {
        error: "access_denied",
        state:
          new URL(addOnExisting.body.authorizationUrl).searchParams.get(
            "state",
          ) ?? "",
      },
    ),
    [200],
  );
  expect(addError.body).toStrictEqual({
    status: "error",
    message: "Connector authorization cancelled",
  });

  return {
    sameConnectionId: reconnectReceipt.body.connectionId === connectionId,
    connected: completed.body.status,
    denied: addError.body.status,
  };
}

async function assertAuthenticatedOAuthConnectAndWelcome(platform: Platform) {
  const { bot, member, appCallback } = await installBotWithMember(platform);
  const memberOpenId = `ou_member_${randomUUID()}`;
  const { exchanges, welcomes } = acceptFeishuAuthorizationWithWelcome(
    platform,
    memberOpenId,
  );

  const connectUrl = await memberConnectUrl(platform, member);
  const connectState = new URL(connectUrl).searchParams.get("state") ?? "";
  // The member's connect link can start authorization, but only the
  // provider state issued for that attempt can complete it.
  await accept(
    oauthClient().callback({
      headers: { authorization: "Bearer clerk-session" },
      query: {
        code: "member-oauth-code",
        state: connectState,
        responseMode: "json",
      },
    }),
    [400],
  );
  expect(exchanges).toHaveLength(0);

  const authorize = await startAuthorization(connectUrl);
  expect(authorize.origin).toBe(PLATFORMS[platform].accountsOrigin);
  expect(authorize.searchParams.get("client_id")).toBe(bot.appId);
  expect(authorize.searchParams.get("redirect_uri")).toBe(appCallback);
  expect((authorize.searchParams.get("scope") ?? "").split(" ")).toStrictEqual([
    ...FEISHU_OAUTH_SCOPES,
  ]);
  const oauthState = authorize.searchParams.get("state") ?? "";

  const handoff = await completeAuthorization({
    code: "member-oauth-code",
    state: oauthState,
  });
  expect(handoff.status).toBe(307);
  const handoffUrl = new URL(handoff.headers.get("location") ?? "");
  expect(`${handoffUrl.origin}${handoffUrl.pathname}`).toBe(appCallback);
  expect(handoffUrl.searchParams.get("code")).toBe("member-oauth-code");
  expect(handoffUrl.searchParams.get("state")).toBe(oauthState);

  const returns = setupApp({
    context,
    routes: connectorOAuthCompletionRoutes,
  })(connectorOAuthCompletionContract);
  await accept(
    returns.submitReturn({
      body: {
        target: { kind: "custom" },
        query: { code: "member-oauth-code", state: oauthState },
      },
    }),
    [409],
  );
  const completed = await completeAuthorization({
    code: "member-oauth-code",
    state: oauthState,
    responseMode: "json",
  });
  if (completed.status !== 200) {
    throw new Error("Expected JSON completion redirect");
  }
  const completedRedirect = new URL(completed.body.redirectUrl);
  expect(completedRedirect.origin).toBe(PLATFORMS[platform].appLinkOrigin);
  expect(completedRedirect.searchParams.get("appId")).toBe(bot.appId);
  expect(exchanges).toStrictEqual([{ redirectUri: appCallback }]);

  expect(welcomes).toStrictEqual([
    {
      receiveIdType: "open_id",
      receiveId: memberOpenId,
      msgType: "interactive",
    },
  ]);

  const customList = await accept(
    customConnectorsClient().list({ headers: await signIn(member) }),
    [200],
  );
  expect(customList.body.connectors).toMatchObject([{ connected: true }]);
  const connectorId = customList.body.connectors[0]?.id;

  const briefs = await accept(
    connectedConnectorsClient().list({ headers: await signIn(member) }),
    [200],
  );
  expect(briefs.body.customConnectors).toMatchObject([
    {
      id: connectorId,
      integrationManaged: true,
      permissionBundleRef: "builtin:feishu@1",
    },
  ]);
  return {
    completionOrigin: completedRedirect.origin,
    completionAppId: completedRedirect.searchParams.get("appId"),
    welcomes,
    connectedCustomBriefCount: briefs.body.customConnectors.length,
  };
}

async function completeMemberOAuth(connectUrl: string, code: string) {
  const authorize = await startAuthorization(connectUrl);
  const completed = await completeAuthorization({
    code,
    state: authorize.searchParams.get("state") ?? "",
    responseMode: "json",
  });
  if (completed.status !== 200) {
    throw new Error("Expected JSON completion redirect");
  }
  return { authorize, redirectUrl: completed.body.redirectUrl };
}

async function memberConnectUrl(platform: Platform, member: Actor) {
  const status = await accept(
    feishuClient(platform).getStatus({ headers: await signIn(member) }),
    [200],
  );
  const connectUrl = status.body.connectUrl;
  if (!connectUrl) {
    throw new Error("Expected member connect URL");
  }
  return connectUrl;
}

async function assertReconnectWithPinnedUri(platform: Platform) {
  const { member, appCallback } = await installBotWithMember(platform);
  const memberOpenId = `ou_member_${randomUUID()}`;
  const { exchanges } = acceptFeishuAuthorizationWithWelcome(
    platform,
    memberOpenId,
  );
  const connectUrl = await memberConnectUrl(platform, member);
  await completeMemberOAuth(connectUrl, "initial-code");

  const reconnected = await completeMemberOAuth(connectUrl, "reconnect-code");
  expect(reconnected.authorize.searchParams.get("redirect_uri")).toBe(
    appCallback,
  );
  return {
    reconnectOrigin: new URL(reconnected.redirectUrl).origin,
    latestExchangeRedirectUri: exchanges.at(-1)?.redirectUri,
  };
}

async function assertDisconnectAndRemoveInstallation(platform: Platform) {
  const { bot, member } = await installBotWithMember(platform);
  const memberOpenId = `ou_member_${randomUUID()}`;
  acceptFeishuAuthorizationWithWelcome(platform, memberOpenId);
  const connectUrl = await memberConnectUrl(platform, member);
  await completeMemberOAuth(connectUrl, "initial-code");

  await accept(
    feishuClient(platform).disconnect({ headers: await signIn(member) }),
    [200],
  );
  const afterDisconnect = await accept(
    feishuClient(platform).getStatus({ headers: await signIn(member) }),
    [200],
  );
  expect(afterDisconnect.body).toMatchObject({
    isInstalled: true,
    isConnected: false,
  });
  const connectorsAfterDisconnect = await accept(
    customConnectorsClient().list({ headers: await signIn(member) }),
    [200],
  );
  expect(connectorsAfterDisconnect.body.connectors).toMatchObject([
    { connected: false },
  ]);
  const briefsAfterDisconnect = await accept(
    connectedConnectorsClient().list({ headers: await signIn(member) }),
    [200],
  );
  expect(briefsAfterDisconnect.body.customConnectors).toStrictEqual([]);

  await accept(
    feishuClient(platform).remove({ headers: await signIn(bot.admin) }),
    [200],
  );
  const afterRemove = await accept(
    feishuClient(platform).getStatus({ headers: await signIn(bot.admin) }),
    [200],
  );
  expect(afterRemove.body).toMatchObject({
    isInstalled: false,
    installations: [],
  });
  const connectorsAfterRemove = await accept(
    customConnectorsClient().list({ headers: await signIn(bot.admin) }),
    [200],
  );
  expect(connectorsAfterRemove.body.connectors).toMatchObject([
    { connected: false },
  ]);
  return {
    afterDisconnectInstalled: afterDisconnect.body.isInstalled,
    afterDisconnectConnected: afterDisconnect.body.isConnected,
    afterRemoveInstalled: afterRemove.body.isInstalled,
    afterRemoveConnectors: connectorsAfterRemove.body.connectors.map(
      (connector) => {
        if (!("connected" in connector)) {
          throw new Error("Expected the retained OAuth connector");
        }
        return { connected: connector.connected };
      },
    ),
  };
}

test.each(["feishu", "lark"] as const)(
  "keeps the existing %s account when another identity authorizes a custom reconnect",
  async (platform) => {
    const { bot, member } = await installBotWithMember(platform);
    const openId = `ou_original_${randomUUID()}`;
    acceptFeishuAuthorization(platform, openId);
    await completeMemberOAuth(
      await memberConnectUrl(platform, member),
      "initial-code",
    );
    const listed = await accept(
      customConnectorsClient().list({ headers: await signIn(member) }),
      [200],
    );
    const [connector] = listed.body.connectors;
    if (
      !connector ||
      !("connectedAccountId" in connector) ||
      !connector.connectedAccountId
    ) {
      throw new Error("Expected a connected managed account");
    }
    const connectionId = connector.connectedAccountId;
    const target = { kind: "custom" as const, customConnectorId: connector.id };
    const params = { id: connector.id };
    const reconnect = { intent: "reconnect" as const, connectionId };
    const adminHeaders = await signIn(bot.admin);
    await accept(
      connectorAccountsClient().connection({
        headers: adminHeaders,
        params: { connectionId },
        query: target,
      }),
      [404],
    );
    await accept(
      startOAuth(context, ({ extraHeaders, completion }) => {
        return customConnectorOAuth2Client().start({
          extraHeaders,
          headers: adminHeaders,
          params,
          body: { completion, account: reconnect },
        });
      }),
      [404],
    );
    const headers = await signIn(member);
    acceptFeishuAuthorization(platform, `ou_other_${randomUUID()}`);
    for (const account of [reconnect, { intent: "add" }] as const) {
      const started = await accept(
        startOAuth(context, ({ extraHeaders, completion }) => {
          return customConnectorOAuth2Client().start({
            extraHeaders,
            headers,
            params,
            body: { completion, account },
          });
        }),
        [200],
      );
      if (started.body.result !== "authorization") {
        throw new Error("Expected a managed OAuth authorization");
      }
      const state = new URL(started.body.authorizationUrl).searchParams.get(
        "state",
      );
      if (!state) {
        throw new Error("Expected OAuth state");
      }
      const completed = await accept(
        completeOAuth(
          context,
          { kind: "custom" },
          { state, code: `different-user-${account.intent}` },
        ),
        [200],
      );
      expect(completed.body).toMatchObject({
        status: "error",
        customConnectorId: connector.id,
        message: `Reconnect using the original ${platform === "feishu" ? "Feishu" : "Lark"} account.`,
      });
      await accept(
        connectorAccountsClient().oauthCompletion({
          headers,
          params: { attemptId: started.body.oauthAttemptId },
          query: target,
        }),
        [404],
      );
    }
    const retained = await accept(
      connectorAccountsClient().connection({
        headers,
        params: { connectionId },
        query: target,
      }),
      [200],
    );
    expect(retained.body).toMatchObject({
      id: connectionId,
      externalId: openId,
      connectionStatus: "connected",
    });
  },
);

describe("feishu integration", () => {
  it("stops before user consent when Feishu rejects the app credentials during tenant token renewal", async () => {
    const { bot, member } = await installBotWithMember("feishu");
    // The bot sends a ten-minute link just before its two-hour token expires.
    mockNow(now() + 115 * 60 * 1000);
    const messages = captureBotMessages("feishu");
    const delivered = await sendDirectMessage(bot, {
      openId: `ou_${randomUUID()}`,
      tenantKey: `tenant_${randomUUID()}`,
    });
    expect(delivered.status).toBe(200);
    const messageInput = messageLinkInput(connectLinkIn(messages));
    mockNow(now() + 5 * 60 * 1000);
    server.use(
      http.post(
        `${FEISHU_API}/open-apis/auth/v3/tenant_access_token/internal`,
        () => {
          return HttpResponse.json({ code: 10_014, msg: "app secret invalid" });
        },
      ),
    );
    const link = new URL(await memberConnectUrl("feishu", member));
    const result = await accept(
      oauthClient().connect({
        query: { state: link.searchParams.get("state") ?? "" },
      }),
      [400],
    );
    expect(result.body.error).toContain("Feishu app credentials");
    const browser = await accept(
      browserConnectClient().connectFromApp({
        headers: await signIn(member),
        body: messageInput,
      }),
      [400],
    );
    expect(browser.body.error.message).toBe(result.body.error);
  });

  it("offers Minutes user permissions in setup and requests only the ones enabled for this app on reconnect", async () => {
    const { bot, member } = await installBotWithMember("feishu");
    const status = await readStatus(bot.admin);
    expect(status.oauthScopes).toStrictEqual([
      ...FEISHU_OAUTH_SCOPES,
      ...minutesScopes,
    ]);
    const connectUrl = await memberConnectUrl("feishu", member);
    acceptFeishuAuthorizationWithWelcome("feishu", `ou_${randomUUID()}`);
    const initial = await completeMemberOAuth(connectUrl, "initial");
    expect(
      initial.authorize.searchParams.get("scope")?.split(" "),
    ).toStrictEqual([...FEISHU_OAUTH_SCOPES]);
    serveFeishuAppScopes(bot.appId, [
      { scope: "minutes:minutes.search:read", token_types: ["user"] },
      { scope: "vc:note:read", token_types: ["user"] },
      { scope: "minutes:minutes.transcript:export", token_types: ["tenant"] },
      { scope: "minutes:minutes.media:export", token_types: ["user"] },
    ]);
    const retry = await completeMemberOAuth(connectUrl, "reconnect");
    expect(retry.authorize.searchParams.get("scope")?.split(" ")).toStrictEqual(
      [...FEISHU_OAUTH_SCOPES, "minutes:minutes.search:read", "vc:note:read"],
    );
  });

  it("feishu-oauth-events-004 verifies plaintext and encrypted URL challenges and rejects forged or stale events", async () => {
    const bot = await installFeishuBot();
    const challengeFor = (challenge: string) => {
      return {
        type: "url_verification",
        challenge,
        token: bot.verificationToken,
      };
    };

    const plaintext = await postUnsigned(
      bot.callbackUrl,
      JSON.stringify(challengeFor("plain-challenge")),
    );
    expect(plaintext.body).toStrictEqual({ challenge: "plain-challenge" });
    const encrypted = await postUnsigned(
      bot.callbackUrl,
      encryptFor(bot.encryptKey, challengeFor("encrypted-challenge")),
    );
    expect(encrypted.body).toStrictEqual({ challenge: "encrypted-challenge" });
    await expect(readStatus(bot.admin)).resolves.toMatchObject({
      callbackVerified: true,
    });

    const event = encryptFor(bot.encryptKey, {
      schema: "2.0",
      header: {
        event_id: randomUUID(),
        event_type: "im.chat.updated_v1",
        tenant_key: `tenant_${randomUUID()}`,
        app_id: bot.appId,
        token: bot.verificationToken,
      },
      event: {},
    });
    const forged = await deliver(bot.callbackUrl, event, bot.encryptKey, {
      signature: "0".repeat(64),
    });
    expect(forged.status).toBe(401);
    const stale = await deliver(bot.callbackUrl, event, bot.encryptKey, {
      timestamp: Math.floor(now() / 1000) - 3600,
    });
    expect(stale.status).toBe(401);
    await expect(readStatus(bot.admin)).resolves.toMatchObject({
      callbackVerified: true,
    });
  });

  it("feishu-oauth-events-005 backfills the bot identity before inviting an unconnected group sender", async () => {
    const bot = await installFeishuBot();
    const replies: { messageId: string; body: unknown }[] = [];
    server.use(
      http.post(
        `${FEISHU_API}/open-apis/im/v1/messages/:messageId/reply`,
        async ({ params, request }) => {
          replies.push({
            messageId: String(params.messageId),
            body: await request.json(),
          });
          return HttpResponse.json({
            code: 0,
            data: { message_id: `om_${randomUUID()}`, chat_id: "oc_group" },
          });
        },
      ),
    );
    const messageId = `om_${randomUUID()}`;

    const response = await deliver(
      bot.callbackUrl,
      encryptFor(bot.encryptKey, {
        schema: "2.0",
        header: {
          event_id: randomUUID(),
          event_type: "im.message.receive_v1",
          tenant_key: `tenant_${randomUUID()}`,
          app_id: bot.appId,
          token: bot.verificationToken,
        },
        event: {
          sender: {
            sender_id: { open_id: `ou_${randomUUID()}` },
            sender_type: "user",
          },
          message: {
            message_id: messageId,
            chat_id: "oc_group",
            chat_type: "group",
            message_type: "text",
            content: JSON.stringify({ text: "@_user_1 help me" }),
            mentions: [
              {
                key: "@_user_1",
                id: { open_id: bot.botOpenId },
                name: "Okou Feishu",
              },
            ],
          },
        },
      }),
      bot.encryptKey,
    );
    expect(response.status).toBe(200);

    const reply = object({ content: string(), reply_in_thread: boolean() });
    expect(
      replies.map((sent) => {
        const parsed = reply.parse(sent.body);
        return {
          messageId: sent.messageId,
          inThread: parsed.reply_in_thread,
          invitesToConnect: parsed.content.includes("Connect your account"),
        };
      }),
    ).toStrictEqual([{ messageId, inThread: true, invitesToConnect: true }]);
    await expect(readStatus(bot.admin)).resolves.toMatchObject({
      botName: "Okou Feishu",
      callbackVerified: true,
    });
  });

  it("returns a signed-out member to Feishu settings without exchanging the code", async () => {
    const { member } = await installBotWithMember("feishu");
    const exchanges = acceptFeishuAuthorization("feishu", `ou_${randomUUID()}`);
    const authorize = await startAuthorization(
      await memberConnectUrl("feishu", member),
    );
    const result = await accept(
      oauthClient().callback({
        headers: {},
        query: {
          state: authorize.searchParams.get("state") ?? "",
          code: "member-oauth-code",
          responseMode: "json",
        },
      }),
      [200],
    );
    const redirect = new URL(result.body.redirectUrl);
    expect(redirect.origin + redirect.pathname).toBe(
      `${ORIGINS.app}/settings/feishu`,
    );
    expect(redirect.searchParams.get("error")).toBeTruthy();
    expect(exchanges).toHaveLength(0);
  });

  it("feishu-oauth-events-002 keeps Feishu OAuth on the configured app and API origins", async () => {
    useSeparateOrigins(ORIGINS.app);
    const bot = await installFeishuBot();
    await completeSetup(bot);
    const exchanges = acceptFeishuAuthorization("feishu", `ou_${randomUUID()}`);
    const appCallback = `${ORIGINS.app}/connectors/feishu/callback`;

    const status = await readStatus(bot.admin);
    expect(status.oauthRedirectUrl).toBe(appCallback);
    expect(status.installations?.[0]).toMatchObject({
      oauthRedirectUrl: appCallback,
    });
    const connectUrl = status.connectUrl;
    if (!connectUrl) {
      throw new Error("Expected a connect URL");
    }
    expect(new URL(connectUrl).origin).toBe(ORIGINS.api);

    const authorize = await startAuthorization(connectUrl);
    expect(authorize.origin).toBe("https://accounts.feishu.cn");
    expect(authorize.searchParams.get("client_id")).toBe(bot.appId);
    expect(authorize.searchParams.get("redirect_uri")).toBe(appCallback);
    const deniedState = authorize.searchParams.get("state") ?? "";
    expect(deniedState).toMatch(/^[0-9a-f]{64}$/);

    const denial = {
      state: deniedState,
      error: "access_denied",
      error_description: "The user declined",
    };
    const returns = setupApp({
      context,
      routes: connectorOAuthCompletionRoutes,
    })(connectorOAuthCompletionContract);
    await accept(
      returns.submitReturn({
        body: { target: { kind: "custom" }, query: denial },
      }),
      [409],
    );
    const browser = await completeAuthorization(denial);
    expect(browser.status).toBe(307);
    const handoff = new URL(browser.headers.get("location") ?? "");
    expect(`${handoff.origin}${handoff.pathname}`).toBe(appCallback);
    const denied = await completeAuthorization({
      ...denial,
      responseMode: "json",
    });
    if (denied.status !== 200) {
      throw new Error("Expected a JSON redirect for the denial");
    }
    const deniedRedirect = new URL(denied.body.redirectUrl);
    expect(`${deniedRedirect.origin}${deniedRedirect.pathname}`).toBe(
      `${ORIGINS.app}/settings/feishu`,
    );
    expect(deniedRedirect.search).toContain("The+user+declined");

    const retry = await startAuthorization(connectUrl);
    const completed = await completeAuthorization({
      state: retry.searchParams.get("state") ?? "",
      code: "authorization-code",
      responseMode: "json",
    });
    if (completed.status !== 200) {
      throw new Error("Expected a JSON completion redirect");
    }
    expect(new URL(completed.body.redirectUrl).origin).toBe(
      "https://applink.feishu.cn",
    );
    expect(exchanges).toStrictEqual([{ redirectUri: appCallback }]);
  });

  it("feishu-oauth-events-003 connects a DM sender through the app-origin message link", async () => {
    const appCallback = `${ORIGINS.app}${PLATFORMS.feishu.callbackPath}`;

    await expect(connectFromMessageLink("feishu")).resolves.toStrictEqual({
      linkOrigin: ORIGINS.app,
      scopes: [...FEISHU_OAUTH_SCOPES, ...minutesScopes],
      authorizeOrigin: PLATFORMS.feishu.accountsOrigin,
      authorizeRedirectUri: appCallback,
      hexState: true,
      completionOrigin: PLATFORMS.feishu.appLinkOrigin,
      exchanges: [{ redirectUri: appCallback }],
    });
  });

  it("feishu-oauth-events-001 (1/4) publishes the managed Feishu connector and rejects general custom-connector mutations", async () => {
    await expect(
      assertManagedConnectorAndForbiddenMutations("feishu"),
    ).resolves.toStrictEqual({
      permissionBundleRef: "builtin:feishu@1",
      adminConnected: false,
      forbiddenStatuses: [403, 403, 403, 403],
    });
  });

  it.each(["web", "android"] as const)(
    "completes a managed Feishu connection only after the initiating %s client proves ownership",
    async (clientType) => {
      const origin = "https://app.okou.ai";
      const { member, appCallback } = await installBotWithMember(
        "feishu",
        origin,
      );
      const { exchanges } = acceptFeishuAuthorizationWithWelcome(
        "feishu",
        `ou_custom_${randomUUID()}`,
      );
      const headers = await signIn(member);
      const listed = await accept(
        customConnectorsClient().list({ headers }),
        [200],
      );
      const connector = listed.body.connectors[0];
      if (!connector) {
        throw new Error("Expected managed connector");
      }
      const proof =
        clientType === "android"
          ? randomBytes(32).toString("base64url")
          : undefined;
      const started = await accept(
        customConnectorOAuth2Client().start({
          headers,
          extraHeaders: proof
            ? { "x-okou-native-connector-callback": "android-https" }
            : { origin },
          params: { id: connector.id },
          body: {
            account: { intent: "add" },
            completion: proof
              ? {
                  mode: "native",
                  proofHash: createHash("sha256").update(proof).digest("hex"),
                }
              : { mode: "web" },
          },
        }),
        [200],
      );
      const cookie = started.headers.get("set-cookie")?.split(";")[0];
      if (started.body.result !== "authorization") {
        throw new Error("Expected a bound start");
      }
      const url = new URL(started.body.authorizationUrl);
      expect(url.searchParams.get("redirect_uri")).toBe(appCallback);
      const query = {
        state: url.searchParams.get("state") ?? "",
        code: "managed-code",
      };
      await accept(
        oauthClient().callback({
          headers,
          query: { ...query, responseMode: "json" },
        }),
        [400],
      );
      const client = setupApp({
        context,
        routes: connectorOAuthCompletionRoutes,
      })(connectorOAuthCompletionContract);
      const staged = await accept(
        client.submitReturn({ body: { target: { kind: "custom" }, query } }),
        [200],
      );
      const attemptId = started.body.oauthAttemptId;
      const nativeAppReturn = {
        attemptId,
        platform: "android",
        httpsHost: "app.okou.ai",
      };
      expect(staged.body.nativeAppReturn).toStrictEqual(
        proof ? nativeAppReturn : undefined,
      );
      const body = {
        kind: "return",
        attemptId,
        ticket: staged.body.ticket,
      } as const;
      await accept(
        client.complete({ headers, extraHeaders: { origin }, body }),
        [400],
      );
      expect(exchanges).toHaveLength(0);
      const result = await accept(
        client.complete({
          headers,
          extraHeaders: cookie ? { origin, cookie } : {},
          body: { ...body, proof },
        }),
        [200],
      );
      expect(result.body.nativeAppReturn).toStrictEqual(
        proof ? nativeAppReturn : undefined,
      );
      expect(result.body).toMatchObject({
        status: "success",
        customConnectorId: connector.id,
        username: "Feishu Member",
      });
      expect(exchanges).toStrictEqual([{ redirectUri: appCallback }]);
      await accept(
        connectorAccountsClient().oauthCompletion({
          headers,
          params: { attemptId },
          query: { kind: "custom", customConnectorId: connector.id },
        }),
        [200],
      );
    },
  );

  it("feishu-oauth-events-011 connects and reconnects a managed Feishu connector through custom OAuth landing endpoints", async () => {
    await expect(
      assertCustomConnectorOAuthConnectAndReconnect("feishu"),
    ).resolves.toStrictEqual({
      sameConnectionId: true,
      connected: "success",
      denied: "error",
    });
  });

  it("feishu-oauth-events-001 (2/4) connects an authenticated Feishu member with pinned callback and sends interactive welcome", async () => {
    await expect(
      assertAuthenticatedOAuthConnectAndWelcome("feishu"),
    ).resolves.toMatchObject({
      completionOrigin: PLATFORMS.feishu.appLinkOrigin,
      connectedCustomBriefCount: 1,
    });
  });

  it("feishu-oauth-events-001 (3/4) reconnects the Feishu member using the pinned app callback URI", async () => {
    await expect(assertReconnectWithPinnedUri("feishu")).resolves.toStrictEqual(
      {
        reconnectOrigin: PLATFORMS.feishu.appLinkOrigin,
        latestExchangeRedirectUri: `${ORIGINS.app}${PLATFORMS.feishu.callbackPath}`,
      },
    );
  });

  it("feishu-oauth-events-001 (4/4) disconnects the Feishu member and removes the installation", async () => {
    await expect(
      assertDisconnectAndRemoveInstallation("feishu"),
    ).resolves.toStrictEqual({
      afterDisconnectInstalled: true,
      afterDisconnectConnected: false,
      afterRemoveInstalled: false,
      afterRemoveConnectors: [{ connected: false }],
    });
  });
});

describe("lark integration", () => {
  it("feishu-oauth-events-010 connects a Lark DM sender through the app-origin message link", async () => {
    const appCallback = `${ORIGINS.app}${PLATFORMS.lark.callbackPath}`;

    await expect(connectFromMessageLink("lark")).resolves.toStrictEqual({
      linkOrigin: ORIGINS.app,
      scopes: [...FEISHU_OAUTH_SCOPES],
      authorizeOrigin: PLATFORMS.lark.accountsOrigin,
      authorizeRedirectUri: appCallback,
      hexState: true,
      completionOrigin: PLATFORMS.lark.appLinkOrigin,
      exchanges: [{ redirectUri: appCallback }],
    });
  });

  it("feishu-oauth-events-008 (1/4) publishes the managed Lark connector and rejects general custom-connector mutations", async () => {
    await expect(
      assertManagedConnectorAndForbiddenMutations("lark"),
    ).resolves.toStrictEqual({
      permissionBundleRef: "builtin:feishu@1",
      adminConnected: false,
      forbiddenStatuses: [403, 403, 403, 403],
    });
  });

  it("feishu-oauth-events-012 connects and reconnects a managed Lark connector through custom OAuth landing endpoints", async () => {
    await expect(
      assertCustomConnectorOAuthConnectAndReconnect("lark"),
    ).resolves.toStrictEqual({
      sameConnectionId: true,
      connected: "success",
      denied: "error",
    });
  });

  it("feishu-oauth-events-008 (2/4) connects an authenticated Lark member with pinned callback and sends interactive welcome", async () => {
    await expect(
      assertAuthenticatedOAuthConnectAndWelcome("lark"),
    ).resolves.toMatchObject({
      completionOrigin: PLATFORMS.lark.appLinkOrigin,
      connectedCustomBriefCount: 1,
    });
  });

  it("feishu-oauth-events-008 (3/4) reconnects the Lark member using the pinned app callback URI", async () => {
    await expect(assertReconnectWithPinnedUri("lark")).resolves.toStrictEqual({
      reconnectOrigin: PLATFORMS.lark.appLinkOrigin,
      latestExchangeRedirectUri: `${ORIGINS.app}${PLATFORMS.lark.callbackPath}`,
    });
  });

  it("feishu-oauth-events-008 (4/4) disconnects the Lark member and removes the installation", async () => {
    await expect(
      assertDisconnectAndRemoveInstallation("lark"),
    ).resolves.toStrictEqual({
      afterDisconnectInstalled: true,
      afterDisconnectConnected: false,
      afterRemoveInstalled: false,
      afterRemoveConnectors: [{ connected: false }],
    });
  });
});
