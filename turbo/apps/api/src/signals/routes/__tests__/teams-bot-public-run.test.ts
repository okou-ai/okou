import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/contracts/custom-connectors";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  integrationsTeamsMessageContract,
  integrationsTeamsDownloadFileContract,
} from "@okouai/api-contracts/contracts/integrations";
import { teamsBotContract } from "@okouai/api-contracts/contracts/teams-bot";
import { teamsConnectContract } from "@okouai/api-contracts/contracts/teams-connect";
import { teamsOauthContract } from "@okouai/api-contracts/contracts/teams-oauth";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test, onTestFinished } from "vitest";
import {
  array,
  literal,
  object,
  record,
  string,
  unknown as zUnknown,
} from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { chatThreadRoutes } from "../chat-threads";
import { integrationsTeamsDownloadFileRoutes } from "../integrations-teams-download-file";
import { teamsBotRoutes } from "../teams-bot";
import { teamsConnectRoutes } from "../teams-connect";
import { teamsOauthRoutes } from "../teams-oauth";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockOAuthProviderDns,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { integrationsTeamsMessageRoutes } from "../integrations-teams-message";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import {
  captureIntegrationInputUploads,
  expectIntegrationInputPreview,
} from "./helpers/integration-input-assets";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import {
  removeTeamsForTest,
  setupTeamsConnectTestEnv,
  teamsActivityHeadersForTest,
  teamsConnectFixture,
  teamsMessageActivityForTest,
} from "./helpers/teams-connect";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const model = createBddIntegrationApi(context);
const botTokenUrl = "https://teams-auth.test/token";
const graphTokenUrl = "https://teams-graph-token.okou.test/oauth2/token";
const graph = "https://graph.microsoft.com/v1.0";
const providerToken = Object.freeze({
  access_token: "fixture-teams-token",
  token_type: "Bearer",
  expires_in: 3600,
});
const optionalEnvironmentNames = Object.freeze([
  "MICROSOFT_OAUTH_CLIENT_ID",
  "MICROSOFT_OAUTH_CLIENT_SECRET",
  "MICROSOFT_TEAMS_BOT_TOKEN_URL",
  "MICROSOFT_TEAMS_GRAPH_TOKEN_URL",
]);
const downloadUrl = "https://release-docs.sharepoint.com/review/download.txt";
const downloadInfo = "application/vnd.microsoft.teams.file.download.info";
const sourceLink = "https://release-docs.sharepoint.com/review/spec.png";
const reference = Object.freeze({
  name: "spec.png",
  contentType: "reference",
  contentUrl: sourceLink,
});
const fileToken = "fixture-teams-user-token";
const standaloneToken = "fixture-microsoft-365-user-token";
const outgoing = object({
  type: string().optional(),
  text: string().optional(),
  attachments: array(
    object({
      content: object({
        body: array(object({ text: string().optional() })).optional(),
        actions: array(
          object({
            title: string().optional(),
            data: record(string(), zUnknown()).optional(),
          }),
        ).optional(),
      }).optional(),
    }),
  ).optional(),
});

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function deliver(activity: Record<string, unknown>) {
  const response = await accept(
    setupApp({ context, routes: teamsBotRoutes })(teamsBotContract).post({
      body: activity,
      extraHeaders: teamsActivityHeadersForTest(),
    }),
    [200],
  );
  return response.body;
}

function threadOf(execution: RunnerExecutionInput) {
  const id = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!id) {
    throw new Error("Expected a user-visible Teams chat thread");
  }
  return id;
}

async function complete(execution: RunnerExecutionInput) {
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      completion: {},
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
}

function downloadAttachment(id: string, name: string) {
  return { id, name, contentType: downloadInfo, content: { downloadUrl } };
}

function teamsInbox(fileConsent?: "connected" | "expiring") {
  const installation = teamsConnectFixture();
  const actor = bdd.user({
    userId: installation.userId,
    orgId: installation.orgId,
  });
  const messages: {
    id: string | undefined;
    body: ReturnType<typeof outgoing.parse>;
  }[] = [];
  const reactions: { id: string; action: "add" | "remove" }[] = [];
  const dmChat = `a:personal-${installation.fixtureId}`;
  const appInstallation = `app-install-${installation.fixtureId}`;
  const graphChat = `graph-chat-${installation.fixtureId}`;
  let isMember = true;
  function graphMessage(
    id: string,
    text: string,
    minutes: number,
    attachments: object[] = [],
  ) {
    return {
      id,
      createdDateTime: new Date(
        Date.UTC(2026, 5, 30, 9, minutes),
      ).toISOString(),
      body: { contentType: "text", content: text },
      from: {
        user: {
          id: installation.teamsAadObjectId,
          displayName: "Ada Lovelace",
        },
      },
      attachments,
    };
  }
  const history = {
    channel: [] as ReturnType<typeof graphMessage>[],
    personal: [] as ReturnType<typeof graphMessage>[],
    root: graphMessage(
      installation.teamsThreadId,
      "Review the deployment target",
      2,
    ),
    replies: [] as ReturnType<typeof graphMessage>[],
  };
  if (fileConsent) {
    mockOAuthProviderDns(context, ["https://login.microsoftonline.com"]);
  }
  function mockProvider() {
    setupTeamsConnectTestEnv();
    mockEnv("MICROSOFT_TEAMS_BOT_APP_PASSWORD", "fixture-bot-password");
    mockEnv("MICROSOFT_OAUTH_CLIENT_ID", "teams-fixture-client");
    mockEnv("MICROSOFT_OAUTH_CLIENT_SECRET", "teams-fixture-secret");
    mockOptionalEnv("MICROSOFT_OAUTH_CLIENT_ID", "teams-fixture-client");
    mockOptionalEnv("MICROSOFT_OAUTH_CLIENT_SECRET", "teams-fixture-secret");
    mockOptionalEnv("MICROSOFT_TEAMS_BOT_TOKEN_URL", botTokenUrl);
    mockOptionalEnv("MICROSOFT_TEAMS_GRAPH_TOKEN_URL", graphTokenUrl);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const service = installation.serviceUrl;
    const channel = `${graph}/teams/:team/channels/:channel/messages`;
    const installedApps = `${graph}/users/:id/teamwork/installedApps`;
    const activity = `${service}v3/conversations/:chat/activities`;
    server.use(
      http.post(botTokenUrl, () => {
        return HttpResponse.json(providerToken);
      }),
      http.post(graphTokenUrl, () => {
        return HttpResponse.json(providerToken);
      }),
      http.post(
        `https://login.microsoftonline.com/${installation.teamsTenantId}/oauth2/v2.0/token`,
        () => {
          return HttpResponse.json(providerToken);
        },
      ),
      http.post(
        "https://login.microsoftonline.com/common/oauth2/v2.0/token",
        async ({ request }) => {
          const form = new URLSearchParams(await request.text());
          const files = form
            .get("scope")
            ?.split(" ")
            .includes("Files.Read.All");
          const claims = Buffer.from(
            JSON.stringify({ tid: installation.teamsTenantId }),
          ).toString("base64url");
          return HttpResponse.json({
            ...providerToken,
            ...(files
              ? {
                  access_token: fileToken,
                  refresh_token: "fixture-teams-file-refresh",
                  scope: "User.Read Files.Read.All",
                  expires_in: fileConsent === "expiring" ? 30 : 3600,
                }
              : {}),
            id_token: `e30.${claims}.provider`,
          });
        },
      ),
      http.get(`${graph}/me`, () => {
        return HttpResponse.json({
          id: installation.teamsAadObjectId,
          displayName: "Ada Lovelace",
          userPrincipalName: installation.teamsUserPrincipalName,
        });
      }),
      http.get(`${graph}/users/:id`, () => {
        return HttpResponse.json({
          id: installation.teamsAadObjectId,
          displayName: "Ada Lovelace",
          userPrincipalName: installation.teamsUserPrincipalName,
        });
      }),
      http.get(installedApps, () => {
        return HttpResponse.json({
          value: [
            {
              id: appInstallation,
              teamsApp: { externalId: "00000000-0000-0000-0000-000000000001" },
            },
          ],
        });
      }),
      http.get(`${installedApps}/${appInstallation}/chat`, () => {
        return HttpResponse.json({ id: graphChat, chatType: "oneOnOne" });
      }),
      http.get(`${graph}/chats/${graphChat}/messages`, () => {
        return HttpResponse.json({ value: history.personal });
      }),
      http.get(channel, () => {
        return HttpResponse.json({ value: history.channel });
      }),
      http.get(`${channel}/:id`, () => {
        return HttpResponse.json(history.root);
      }),
      http.get(`${channel}/:id/replies`, () => {
        return HttpResponse.json({ value: history.replies });
      }),
      http.get(`${service}v3/conversations/:chat/members/:user`, () => {
        if (!isMember) {
          return HttpResponse.json(
            { error: { code: "MemberNotFound" } },
            { status: 404 },
          );
        }
        return HttpResponse.json({
          id: installation.teamsUserId,
          tenantId: installation.teamsTenantId,
          aadObjectId: installation.teamsAadObjectId,
        });
      }),
      http.post(`${service}v3/conversations`, () => {
        return HttpResponse.json({ id: `welcome-${installation.fixtureId}` });
      }),
      http.post(`${activity}/:id?`, async ({ params, request }) => {
        messages.push({
          id: typeof params.id === "string" ? params.id : undefined,
          body: outgoing.parse(await request.json()),
        });
        return HttpResponse.json({ id: `reply-${messages.length}` });
      }),
      http.put(`${activity}/:id/reactions/:reaction`, ({ params }) => {
        reactions.push({ id: String(params.id), action: "add" });
        return new HttpResponse(null, { status: 204 });
      }),
      http.delete(`${activity}/:id/reactions/:reaction`, ({ params }) => {
        reactions.push({ id: String(params.id), action: "remove" });
        return new HttpResponse(null, { status: 204 });
      }),
    );
  }
  function personal(
    text: string,
    id = installation.teamsActivityId,
    conversationId = dmChat,
    replyToId: string | null = null,
  ) {
    return teamsMessageActivityForTest(installation, {
      id,
      conversation: { id: conversationId, conversationType: "personal" },
      channelData: {
        tenant: {
          id: installation.teamsTenantId,
          name: installation.teamsTenantName,
        },
      },
      text,
      entities: [],
      replyToId,
    });
  }
  async function connect(confirm = true) {
    await deliver(
      teamsMessageActivityForTest(installation, {
        id: `install-${installation.fixtureId}`,
        text: "Install Teams",
        entities: [],
        replyToId: null,
      }),
    );
    const headers = session(actor);
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [{ organization: { id: installation.orgId }, role: "org:admin" }],
      totalCount: 1,
    });
    const client = setupApp({ context, routes: teamsOauthRoutes })(
      teamsOauthContract,
    );
    for (const flow of ["install", "connect"] as const) {
      const start = await accept(
        client.connect({ query: { flow }, extraHeaders: headers }),
        [307],
      );
      const location = start.headers.get("location");
      const state = location
        ? new URL(location).searchParams.get("state")
        : null;
      if (!state) {
        throw new Error(`Teams ${flow} did not return a public OAuth state`);
      }
      const confirmed = await accept(
        client.callback({
          query: { state, code: "verified-fixture-code" },
          extraHeaders: headers,
        }),
        [307],
      );
      const redirect = confirmed.headers.get("location");
      expect(
        redirect && new URL(redirect).searchParams.get("error"),
      ).toBeNull();
    }
    if (confirm) {
      await deliver(personal("/connect", `identity-${installation.fixtureId}`));
    }
    messages.length = 0;
    reactions.length = 0;
  }
  function userNotices() {
    return messages.flatMap(({ body }) => {
      return [
        body.text,
        ...(body.attachments ?? []).flatMap(({ content }) => {
          return (content?.body ?? []).map(({ text }) => {
            return text;
          });
        }),
      ].filter(Boolean);
    });
  }
  async function ready() {
    return (
      await accept(
        setupApp({ context, routes: teamsConnectRoutes })(
          teamsConnectContract,
        ).getStatus({ headers: session(actor) }),
        [200],
      )
    ).body;
  }
  function remove() {
    mockProvider();
    return removeTeamsForTest(context.signal, installation);
  }
  return {
    actor,
    installation,
    history,
    graphMessage,
    messages,
    reactions,
    userNotices,
    personal,
    connect,
    mockProvider,
    ready,
    remove,
    revokeMembership() {
      isMember = false;
    },
    async entitled(
      confirm = true,
      tier: "pro" | "team" = "pro",
      setupIndependently = false,
    ) {
      mockProvider();
      const preparing = publicChatActor(context, {
        actor,
        tier,
        optionalEnvironmentNames,
        restoreEnvironment: mockProvider,
        beforeWorkspaceCleanup: remove,
      });
      const [owner] = await Promise.all([
        preparing,
        setupIndependently ? connect(confirm) : undefined,
      ]);
      if (!setupIndependently) {
        if (fileConsent) {
          owner.ownsFeatureSwitches();
          await createConnectorBddApi(context).updateFeatureSwitches(actor, {
            [FeatureSwitchKey.TeamsFileConnector]: true,
          });
        }
        await owner.run(() => {
          return connect(confirm);
        });
      }
      async function next() {
        const execution = await runs.nextReceivedExecution(owner.runnerGroup);
        owner.rememberExecution(execution.runId, execution.sandboxToken);
        return execution;
      }
      return {
        owner,
        next,
        async receive(activity: Record<string, unknown>) {
          return await owner.run(async () => {
            await deliver(activity);
            return await next();
          });
        },
      };
    },
  };
}

async function canonical(execution: RunnerExecutionInput, actor: ApiTestUser) {
  return await readProjectedChatEvents(context, {
    threadId: threadOf(execution),
    headers: session(actor),
  });
}

async function connectFileAccount(
  inbox: ReturnType<typeof teamsInbox>,
  objectId = inbox.installation.teamsAadObjectId,
) {
  server.use(
    http.post(
      "https://login.microsoftonline.com/common/oauth2/v2.0/token",
      () => {
        return HttpResponse.json({
          access_token: standaloneToken,
          refresh_token: "fixture-microsoft-365-refresh",
          expires_in: 3600,
        });
      },
    ),
    http.get(`${graph}/me`, () => {
      return HttpResponse.json({
        id: objectId,
        userPrincipalName: inbox.installation.teamsUserPrincipalName,
      });
    }),
  );
  const connectors = createConnectorBddApi(context);
  const start = await connectors.startOauth(
    inbox.actor,
    "microsoft-365",
    "oauth",
  );
  const state = new URL(start.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing Microsoft 365 OAuth state");
  }
  const result = await connectors.completeOauthCallbackResult("microsoft-365", {
    code: "authorized",
    state,
  });
  expect(result.body.status).toBe("success");
}

function referencedFile(execution: RunnerExecutionInput) {
  const fileId = /\[ID\] (teams_file_[\w-]+)/u.exec(execution.prompt)?.[1];
  if (!fileId) {
    throw new Error("Expected a scoped Teams file ID");
  }
  const client = setupApp({
    context,
    routes: integrationsTeamsDownloadFileRoutes,
  })(integrationsTeamsDownloadFileContract);
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return () => {
    return client.download({ headers, query: { file_id: fileId } });
  };
}

test(
  "teams-bot-001 opens a historical Teams file only while the sender is a conversation member",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    inbox.history.replies.push(
      inbox.graphMessage("history-note", "Review this attachment", 4, [
        downloadAttachment("historical-attachment", "historical note.txt"),
      ]),
    );
    const fixture = await inbox.entitled();
    const execution = await fixture.receive(
      teamsMessageActivityForTest(inbox.installation, {
        text: "<at>Nova</at> read the historical note",
      }),
    );
    const history = execution.prompt;
    expect(history).toContain("[Teams file] historical note.txt (text/plain)");
    expect(history).toContain("[Teams attachment ID] historical-attachment");
    const fileId = /\[ID\] (teams_file_[\w-]+)/u.exec(history)?.[1];
    if (!fileId) {
      throw new Error("Expected a scoped Teams file ID");
    }
    const client = setupApp({
      context,
      routes: integrationsTeamsDownloadFileRoutes,
    })(integrationsTeamsDownloadFileContract);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const download = await accept(
      client.download({ headers, query: { file_id: fileId } }),
      [302],
    );
    expect(download.headers.get("location")).toBe(downloadUrl);
    expect(download.headers.get("cache-control")).toBe("private, no-store");
    expect(download.headers.get("x-file-mimetype")).toBe("text/plain");
    expect(download.headers.get("x-file-name")).toContain("historical");
    const missing = await accept(
      client.download({
        headers,
        query: { file_id: "teams_file_not_assigned" },
      }),
      [404],
    );
    expect(missing.body.error.code).toBe("NOT_FOUND");
    inbox.revokeMembership();
    await accept(
      client.download({ headers, query: { file_id: fileId } }),
      [404],
    );
  },
);

test(
  "uses the Teams connector only for its own attachment views",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const service = inbox.installation.serviceUrl;
    const attachment = `${service}v3/attachments/review/views/original`;
    const redirect = `${service}v3/attachments/redirect/views/original`;
    const files = [
      ["review", attachment],
      ["direct", downloadUrl],
      ["moved", redirect],
      ["other", "https://regional.trafficmanager.net/v3/attachments/notes"],
      ["path", `${service}archive/v3/attachments/notes`],
      ["port", "https://smba.trafficmanager.net:8443/v3/attachments/notes"],
      ["userinfo", "https://user@smba.trafficmanager.net/v3/attachments/notes"],
      ["insecure", "http://smba.trafficmanager.net/v3/attachments/notes"],
    ] as const;
    inbox.history.replies.push(
      inbox.graphMessage(
        "earlier",
        "Review these notes",
        4,
        files.map(([id, contentUrl]) => {
          return {
            id,
            contentType: "text/plain",
            name: `${id}.txt`,
            contentUrl,
          };
        }),
      ),
    );
    const fixture = await inbox.entitled();
    const requests: { url: string; authorization: string | null }[] = [];
    function note({ request }: { request: Request }) {
      requests.push({
        url: request.url,
        authorization: request.headers.get("authorization"),
      });
      return HttpResponse.text("Review notes");
    }
    server.use(
      http.get(attachment, note),
      http.get(downloadUrl, note),
      http.get(redirect, () => {
        return HttpResponse.redirect(downloadUrl, 302);
      }),
    );
    const execution = await fixture.receive(
      teamsMessageActivityForTest(inbox.installation, {
        text: "<at>Nova</at> read the earlier notes",
      }),
    );
    const client = setupApp({
      context,
      routes: integrationsTeamsDownloadFileRoutes,
    })(integrationsTeamsDownloadFileContract);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    for (const [id] of files) {
      const entry = execution.prompt.split(`[Teams attachment ID] ${id}\n`)[1];
      const fileId = /^\s*\[ID\] (teams_file_[\w-]+)/u.exec(entry ?? "")?.[1];
      if (!fileId) {
        throw new Error(`Missing Teams file ID for ${id}`);
      }
      const status =
        id === "review" || id === "direct" ? 200 : id === "moved" ? 502 : 400;
      await accept(client.download({ headers, query: { file_id: fileId } }), [
        status,
      ]);
    }
    expect(requests).toStrictEqual([
      {
        url: attachment,
        authorization: `Bearer ${providerToken.access_token}`,
      },
      { url: downloadUrl, authorization: null },
    ]);
  },
);

test(
  "teams-bot-019 exposes a Graph reference image as a canonical chat file",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox("connected");
    const fixture = await inbox.entitled();
    const actualImage = Buffer.from(
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aIGsAAAAASUVORK5CYII=",
      "base64",
    );
    const files = captureIntegrationInputUploads(context);
    server.use(
      http.get(`${graph}/shares/:share/driveItem/content`, ({ request }) => {
        expect(request.headers.get("authorization")).toBe(
          `Bearer ${fileToken}`,
        );
        return HttpResponse.redirect(
          "https://release-docs.sharepoint.com/review/image-bytes.png",
          302,
        );
      }),
      http.get(
        "https://release-docs.sharepoint.com/review/image-bytes.png",
        ({ request }) => {
          expect(request.headers.get("authorization")).toBeNull();
          return new HttpResponse(new Uint8Array(actualImage), {
            headers: { "content-type": "image/png" },
          });
        },
      ),
    );
    const message = teamsMessageActivityForTest(inbox.installation, {
      text: "<at>Nova</at> inspect this plan",
      replyToId: null,
      attachments: [reference],
    });
    const execution = await fixture.receive(message);
    expect(execution.prompt).toContain("[Web file] spec.png (image/png)");
    expect(execution.prompt).not.toContain(sourceLink);
    expect(JSON.stringify(execution)).not.toContain(fileToken);
    expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
      "okou teams download-file -h",
    );
    const fileId = /\[ID\] ([\da-f-]{36})/u.exec(execution.prompt)?.[1];
    if (!fileId) {
      throw new Error("Expected a canonical file ID");
    }
    await expectIntegrationInputPreview(context, {
      actor: inbox.actor,
      fileId,
      contentType: "image/png",
      bytes: actualImage,
      uploads: files,
      okouToken: okouTokenFromExecution(execution),
    });
    expect(JSON.stringify(await canonical(execution, inbox.actor))).toContain(
      "https://teams.microsoft.com/l/message/",
    );
    await complete(execution);
    server.use(
      http.get(`${graph}/shares/:share/driveItem/content`, () => {
        return new HttpResponse(null, { status: 403 });
      }),
    );
    const repeated = await fixture.receive({
      ...message,
      id: "another-review",
    });
    expect(repeated.prompt).toContain("[Teams file] spec.png");
    expect(repeated.prompt).not.toContain(fileId);
  },
);

test.each(["Teams", "Microsoft 365"])(
  "checks the requesting member's %s consent on every file download from channel history",
  async (consent) => {
    const inbox = teamsInbox(consent === "Teams" ? "expiring" : undefined);
    const earlier = inbox.graphMessage("previous", "Review this file", 1, [
      reference,
    ]);
    earlier.from.user.id = "another-channel-member";
    inbox.history.channel.push(earlier);
    const fixture = await inbox.entitled();
    if (consent === "Microsoft 365") {
      await connectFileAccount(inbox);
    }
    const requests: (string | null)[] = [];
    const refreshes: string[] = [];
    let readable = true;
    server.use(
      http.post(
        "https://login.microsoftonline.com/common/oauth2/v2.0/token",
        async ({ request }) => {
          const form = new URLSearchParams(await request.text());
          expect(form.get("grant_type")).toBe("refresh_token");
          expect(form.get("refresh_token")).toBe("fixture-teams-file-refresh");
          refreshes.push(form.get("scope") ?? "");
          return HttpResponse.json({
            access_token: "renewed-file-token",
            refresh_token: "rotated-refresh-token",
            expires_in: 3600,
            scope: "User.Read https://graph.microsoft.com/Files.Read.All",
          });
        },
      ),
      http.get(`${graph}/shares/:share/driveItem/content`, ({ request }) => {
        requests.push(request.headers.get("authorization"));
        return readable
          ? HttpResponse.redirect(downloadUrl, 302)
          : new HttpResponse(null, { status: 403 });
      }),
    );
    const execution = await fixture.receive(
      teamsMessageActivityForTest(inbox.installation, { replyToId: null }),
    );
    const download = referencedFile(execution);
    const allowed = await accept(download(), [302]);
    expect(allowed.headers.get("location")).toBe(downloadUrl);
    readable = false;
    const denied = await accept(download(), [404]);
    expect(denied.headers.get("location")).toBeNull();
    const [custom] = await createConnectorBddApi(context).listCustomConnectors(
      inbox.actor,
    );
    const managed = consent === "Teams";
    const access = createChatConnectorAccessApi(context);
    if (managed) {
      if (
        !custom ||
        !isIntegrationManagedCustomConnector(custom) ||
        !custom.connectedAccountId
      ) {
        throw new Error("Missing managed Teams account");
      }
      expect(custom).toMatchObject({ slug: "_teams-files", connected: true });
      const selection = {
        target: { kind: "custom" as const, customConnectorId: custom.id },
        connectionId: custom.connectedAccountId,
      };
      await access.setPolicy(inbox.actor, selection, false);
      await accept(download(), [404]);
      await access.setPolicy(inbox.actor, selection, true);
    }
    await access.applyPermissions(inbox.actor, {
      target: managed
        ? { kind: "custom", customConnectorId: custom?.id ?? "" }
        : { kind: "builtin", connectorSlug: "microsoft-365" },
      mode: "replace",
      grants: [
        {
          permission: managed ? "Files.Read.All" : "Files.ReadWrite.All",
          action: "deny",
        },
      ],
    });
    await accept(download(), [404]);
    const expected = managed ? "renewed-file-token" : standaloneToken;
    expect(requests).toStrictEqual([
      `Bearer ${expected}`,
      `Bearer ${expected}`,
    ]);
    expect(refreshes).toStrictEqual(
      consent === "Teams"
        ? ["openid profile email User.Read offline_access Files.Read.All"]
        : [],
    );
  },
);

test.each(["User.Read", "User.Read Files.Read.All Files.ReadWrite.All"])(
  "requires new Teams consent when refresh returns %s even with a separate Microsoft 365 account",
  async (scope) => {
    const inbox = teamsInbox("expiring");
    const earlier = inbox.graphMessage("previous", "Review this file", 1, [
      reference,
    ]);
    earlier.from.user.id = "another-channel-member";
    inbox.history.channel.push(earlier);
    const fixture = await inbox.entitled();
    await connectFileAccount(inbox);
    const requests: string[] = [];
    server.use(
      http.post(
        "https://login.microsoftonline.com/common/oauth2/v2.0/token",
        () => {
          return HttpResponse.json({
            access_token: "unusable-file-token",
            expires_in: 3600,
            scope,
          });
        },
      ),
      http.get(`${graph}/shares/:share/driveItem/content`, ({ request }) => {
        requests.push(request.url);
        return HttpResponse.redirect(downloadUrl, 302);
      }),
    );
    const execution = await fixture.receive(
      teamsMessageActivityForTest(inbox.installation, { replyToId: null }),
    );
    const download = referencedFile(execution);
    await accept(download(), [404]);
    expect(requests).toStrictEqual([]);
    const status = await inbox.ready();
    expect(status.isConnected).toBeTruthy();
    expect(status.connectUrl).toBeTruthy();
  },
);

test("uses the managed Teams firewall for a run refresh without a Microsoft 365 credential", async () => {
  const inbox = teamsInbox("connected");
  const fixture = await inbox.entitled();
  const execution = await fixture.receive(
    teamsMessageActivityForTest(inbox.installation, { replyToId: null }),
  );
  expect(
    execution.secretConnectorMetadataMap?.MICROSOFT_365_TOKEN,
  ).toBeUndefined();
  const [custom] = await createConnectorBddApi(context).listCustomConnectors(
    inbox.actor,
  );
  const entry = execution.firewalls?.find((item) => {
    return item.kind === "inline" && item.customConnectorId === custom?.id;
  });
  if (!custom || entry?.kind !== "inline") {
    throw new Error("Expected a managed Teams file firewall");
  }
  const [api] = entry.firewall.apis;
  if (!api?.id) {
    throw new Error("Missing Teams file API");
  }
  expect(api).toMatchObject({
    base: "https://graph.microsoft.com/v1.0/shares/",
    permissions: [
      { name: "Files.Read.All", rules: ["GET /{shareId}/driveItem/content"] },
    ],
  });
  const refreshes: (string | null)[] = [];
  server.use(
    http.post(
      "https://login.microsoftonline.com/common/oauth2/v2.0/token",
      async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        refreshes.push(form.get("scope"));
        return HttpResponse.json({
          access_token: "runner-file-token",
          refresh_token: "rotated-refresh-token",
          expires_in: 3600,
          scope: "User.Read Files.Read.All",
        });
      },
    ),
  );
  const response = await createFirewallApi(context).requestFirewallAuth(
    { authorization: `Bearer ${execution.firewallToken}` },
    {
      authHeaders: api.auth.headers ?? {},
      matchedFirewall: {
        name: entry.firewall.name,
        apiId: api.id,
        customConnectorId: custom.id,
        ...(entry.sourceId ? { sourceId: entry.sourceId } : {}),
        routingVariables: {},
      },
      ...(api.networkIntent ? { networkIntent: api.networkIntent } : {}),
      forceRefresh: true,
    },
    [200],
  );
  expect(response.body).toMatchObject({
    headers: { Authorization: "Bearer runner-file-token" },
  });
  expect(refreshes).toStrictEqual([
    "openid profile email User.Read offline_access Files.Read.All",
  ]);
});

test("keeps a reference unavailable without a matching Microsoft 365 identity", async () => {
  const inbox = teamsInbox();
  const fixture = await inbox.entitled();
  const requests: string[] = [];
  server.use(
    http.get(`${graph}/shares/:share/driveItem/content`, ({ request }) => {
      requests.push(request.url);
      return new HttpResponse(null, { status: 404 });
    }),
  );
  const execution = await fixture.receive(
    teamsMessageActivityForTest(inbox.installation, {
      attachments: [reference],
    }),
  );
  expect(execution.prompt).toContain("[Teams file] spec.png");
  const download = referencedFile(execution);
  await accept(download(), [404]);
  await connectFileAccount(inbox, "different-object-id");
  await accept(download(), [404]);
  expect(requests).toStrictEqual([]);
});

test(
  "teams-bot-020 links a personal prompt back to the Teams bot chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const execution = await fixture.receive(
      inbox.personal("Review my meeting notes"),
    );
    const list = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).events({ headers: session(inbox.actor), query: {} }),
      [200],
    );
    expect(list.body.events).toContainEqual(
      expect.objectContaining({
        kind: "created",
        chatThreadId: threadOf(execution),
      }),
    );
    const expected = new URL("https://teams.microsoft.com/l/chat/0/0");
    expected.searchParams.set("tenantId", inbox.installation.teamsTenantId);
    expected.searchParams.set("users", inbox.installation.teamsBotId);
    const projected = await canonical(execution, inbox.actor);
    expect(
      JSON.stringify(
        projected.filter((entry) => {
          return entry.eventType === "input.prompt";
        }),
      ),
    ).toContain(expected.toString());
  },
);

test(
  "internal-callbacks-teams-001 steers a Teams personal follow-up with the current activity context",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const firstId = "deployment-first";
    const followupId = "deployment-followup";
    const prompt = "Include the deployment owners";
    const run = await fixture.receive(
      inbox.personal("Review the deployment", firstId),
    );
    const { runId, sandboxToken } = run;
    await expect(
      runs.nextSteerableInput(sandboxToken, runId),
    ).resolves.toStrictEqual({ input: null });
    await fixture.owner.run(() => {
      return deliver(inbox.personal(prompt, followupId));
    });
    const { input } = await runs.nextSteerableInput(sandboxToken, runId);
    if (!input) {
      throw new Error("Expected the queued Teams follow-up");
    }
    const events = await canonical(run, inbox.actor);
    expect(events).toContainEqual(
      expect.objectContaining({ id: input.eventId, eventType: "input.prompt" }),
    );
    for (const expected of [
      prompt,
      `Tenant ID: ${inbox.installation.teamsTenantId}`,
      `Conversation ID: a:personal-${inbox.installation.fixtureId}`,
      "Conversation type: personal",
      `Activity ID: ${followupId}`,
      `Thread ID: ${followupId}`,
    ]) {
      expect(input.prompt).toContain(expected);
    }
    expect(input.prompt).not.toContain(`Activity ID: ${firstId}`);
    expect(input.prompt).not.toMatch(/Team ID:|Channel ID:/u);
    await expect(
      runs.declareSteeredInput(sandboxToken, runId, input.eventId),
    ).resolves.toStrictEqual({ outcome: "steered" });
    await expect(
      runs.nextSteerableInput(sandboxToken, runId),
    ).resolves.toStrictEqual({ input: null });
    await complete(run);
    await expect(
      runs.readThreadRunOutcome(inbox.actor, threadOf(run), runId),
    ).resolves.toMatchObject({
      status: "completed",
    });
  },
);

test(
  "internal-callbacks-teams-015 delivers a safe Teams channel reply after a failed native session and accepts a follow-up",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const failure = "Cannot continue session from history";
    const notice = "Oops, something went wrong. Please try again later.";
    const inbox = teamsInbox();
    const fixture = await inbox.entitled(false);
    const { installation } = inbox;
    const first = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        text: "<at>Nova</at> review the deployment log",
      }),
    );
    await callbacks.requestAgentComplete(
      {
        runId: first.runId,
        exitCode: 1,
        error: failure,
      },
      { authorization: `Bearer ${first.sandboxToken}` },
      [200],
    );
    const notices = inbox.userNotices().filter((text) => {
      return text?.includes(notice);
    });
    expect(notices).toStrictEqual([expect.stringContaining(notice)]);
    expect(notices[0]).not.toContain(failure);
    expect(
      inbox.reactions.filter(({ action }) => {
        return action === "remove";
      }),
    ).toStrictEqual([{ id: installation.teamsActivityId, action: "remove" }]);
    const next = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        id: "deployment-retry",
        text: "<at>Nova</at> list the deployment owners",
      }),
    );
    expect(next.runId).not.toBe(first.runId);
    expect(threadOf(next)).toBe(threadOf(first));
    expect(next.prompt).toContain("list the deployment owners");
  },
);

test(
  "teams-bot-026 accepts ordinary work between Teams connection commands",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    await deliver(inbox.personal("/help", "command-help"));
    await deliver(inbox.personal("/connect", "command-connect"));
    expect(inbox.userNotices()).toStrictEqual(
      expect.arrayContaining([
        expect.stringContaining("Teams Bot Help"),
        expect.stringContaining("already connected"),
      ]),
    );
    const execution = await fixture.receive(
      inbox.personal("Run after connection commands"),
    );
    expect(
      execution.prompt.endsWith("Run after connection commands"),
    ).toBeTruthy();
    expect(execution.appendSystemPrompt).toContain("Your name is Okou.");
    await deliver(inbox.personal("/disconnect", "command-disconnect"));
    expect(inbox.userNotices()).toContainEqual(
      expect.stringContaining("agent access has been revoked"),
    );
    expect((await inbox.ready()).isConnected).toBeFalsy();
  },
);

test(
  "teams-bot-027 keeps the personal thread model after changing the workspace member default",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const first = await fixture.receive(
      inbox.personal(
        "Start the deployment review",
        "review-first",
        undefined,
        "review-root",
      ),
    );
    expect(first.cliAgentType).toBe("claude-code");
    await runs.requestCancelRun(inbox.actor, first.runId, [200]);
    await complete(first);
    mockCodexDeviceAuthProvider();
    const auth = createAuthDeviceApiActions(context);
    const start = await auth.requestCodexStart(inbox.actor, "personal", [200], {
      mode: "add",
    });
    if (start.status !== 200) {
      throw new Error("Expected a personal Codex device sign-in");
    }
    await auth.requestCodexComplete(
      inbox.actor,
      start.body.sessionToken,
      [200],
    );
    await model.updateUserModelPreference(inbox.actor, "gpt-6-astra");
    const next = await fixture.receive(
      inbox.personal(
        "Continue the deployment review",
        "review-followup",
        undefined,
        "review-root",
      ),
    );
    expect(next.cliAgentType).toBe(first.cliAgentType);
    expect(executionEnvironment(next).ANTHROPIC_MODEL).toBe("claude-fable-5-1");
    expect(next.appendSystemPrompt).toContain("Your name is Okou.");
    expect(threadOf(next)).toBe(threadOf(first));
  },
);

test(
  "teams-bot-028 acknowledges a full workspace and launches a waiting Teams task when capacity frees",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const blockingRun = await fixture.owner.sendChatRun(inbox.actor, {
      prompt: "Occupy the workspace slot",
    });
    const first = await fixture.next();
    expect(first.runId).toBe(blockingRun.runId);
    await deliver(
      inbox.personal("Wait until a slot frees", "capacity-waiting"),
    );
    const queue = await runs.readRunQueue(inbox.actor);
    expect(
      queue.body.runningTasks.map(({ runId }) => {
        return runId;
      }),
    ).toStrictEqual([first.runId]);
    expect(inbox.userNotices()).toContainEqual(
      expect.stringContaining("All Okou Computers are busy"),
    );
    await runs.requestCancelRun(inbox.actor, first.runId, [200]);
    await complete(first);
    expect(
      (await fixture.next()).prompt.endsWith("Wait until a slot frees"),
    ).toBeTruthy();
  },
);

test(
  "teams-route-ownership-001 keeps distinct activities and a replay in one durable Chat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    server.use(
      http.post(OPENROUTER_URL, () => {
        return openRouterTextResponse("Release document review");
      }),
    );
    const fixture = await inbox.entitled(false);
    const { installation, actor } = inbox;
    const firstText = "Check the release document";
    const secondText = "Review the signed copy next";
    const threads = setupApp({ context, routes: chatThreadRoutes })(
      chatThreadsContract,
    );
    const baseline = await accept(
      threads.events({ headers: session(actor), query: {} }),
      [200],
    );
    const query = { sinceSeqId: baseline.body.events.at(-1)?.seqId };
    const initial = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        text: `<at>Nova</at> ${firstText}`,
      }),
    );
    const before = await accept(
      threads.events({ headers: session(actor), query }),
      [200],
    );
    const created = before.body.events.filter(({ kind }) => {
      return kind === "created";
    });
    expect(
      created.map(({ chatThreadId }) => {
        return chatThreadId;
      }),
    ).toStrictEqual([threadOf(initial)]);

    const followup = teamsMessageActivityForTest(installation, {
      id: `${installation.fixtureId}-second`,
      text: `<at>Nova</at> ${secondText}`,
    });
    await deliver(followup);
    await deliver(followup);
    const [later, history] = await Promise.all([
      accept(threads.events({ headers: session(actor), query }), [200]),
      canonical(initial, actor),
    ]);
    expect(
      later.body.events.filter(({ kind }) => {
        return kind === "created";
      }),
    ).toStrictEqual(created);
    const revoked = revokedChatEventIds(history);
    const prompts = history
      .filter((event) => {
        return event.eventType === "input.prompt";
      })
      .filter((event) => {
        return !revoked.has(event.id);
      });
    expect(
      prompts.map((event) => {
        return event.userMessage?.parts.find(({ type }) => {
          return type === "text";
        });
      }),
    ).toStrictEqual([
      { type: "text", text: `@Nova ${firstText}` },
      { type: "text", text: `@Nova ${secondText}` },
    ]);
    await createChatFilesBddApi(context).deleteThread(actor, threadOf(initial));
  },
);

test(
  "teams-bot-030 starts one Teams Run after a repeated provider delivery",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const original = inbox.personal("Run this review only once");
    const execution = await fixture.receive(original);
    await deliver(original);
    expect(
      runs.receivedDispatches(fixture.owner.runnerGroup).map((dispatch) => {
        return dispatch.executionContext.runId;
      }),
    ).toStrictEqual([execution.runId]);
    expect(
      inbox.messages.filter(({ body }) => {
        return body.type === "typing";
      }),
    ).toHaveLength(1);
    expect(inbox.reactions).toStrictEqual([]);
  },
);

test(
  "teams-bot-031 includes earlier top-level channel messages without mistaking them for a thread",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const { teamsActivityId } = inbox.installation;
    inbox.history.channel.push(
      inbox.graphMessage("earlier", "api channel planning", 3),
      inbox.graphMessage(teamsActivityId, "start another topic", 10),
      inbox.graphMessage("later", "future channel topic", 20),
    );
    const fixture = await inbox.entitled();
    const execution = await fixture.receive(
      teamsMessageActivityForTest(inbox.installation, {
        text: "<at>Nova</at>",
        replyToId: null,
      }),
    );
    expect(execution.prompt.endsWith("@Nova")).toBeTruthy();
    expect(execution.prompt).toContain("Recent Channel Messages");
    expect(execution.prompt).toContain("api channel planning");
    for (const excluded of [
      "start another topic",
      "Microsoft Teams Thread Context",
    ]) {
      expect(execution.prompt).not.toContain(excluded);
    }
    expect(inbox.messages).toStrictEqual([]);
    expect(inbox.reactions).toStrictEqual([
      { id: teamsActivityId, action: "add" },
    ]);
  },
);

test(
  "teams-bot-032 keeps the current file separate from earlier conversation files",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const { installation, graphMessage, history } = inbox;
    history.root = graphMessage(
      installation.teamsThreadId,
      "remember the deployment target",
      2,
    );
    history.replies.push(
      graphMessage("reply-plan", "Coordinate the launch", 4, [
        downloadAttachment("prior-plan", "deployment-plan.pdf"),
      ]),
      graphMessage("reply-checklist", "", 5, [
        downloadAttachment("prior-list", "release-checklist.txt"),
      ]),
    );
    history.channel.push(
      graphMessage("channel-planning", "api channel planning", 1),
      history.root,
    );
    const fixture = await inbox.entitled();
    // An unavailable download keeps the current file as a Teams reference.
    server.use(
      http.get(downloadUrl, () => {
        return new HttpResponse(null, { status: 404 });
      }),
    );
    const execution = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        text: "<at>Nova</at> ship the Teams dispatch",
        attachments: [downloadAttachment("current-task", "current-task.txt")],
      }),
    );
    expect(execution.prompt).toContain(
      "[Teams file] current-task.txt (text/plain)",
    );
    expect(execution.appendSystemPrompt).not.toContain("deployment-plan.pdf");
    expect(execution.appendSystemPrompt).not.toContain("release-checklist.txt");

    for (const expected of [
      "Microsoft Teams Thread Context",
      "Recent Channel Messages",
      "remember the deployment target",
      "deployment-plan.pdf",
      "release-checklist.txt",
      "api channel planning",
      "prior-plan",
      "prior-list",
    ]) {
      expect(execution.prompt).toContain(expected);
    }
    for (const expected of [
      installation.teamsUserPrincipalName,
      installation.teamsThreadId,
    ]) {
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        expected,
      );
    }
    expect(inbox.reactions).toContainEqual({
      id: installation.teamsActivityId,
      action: "add",
    });
  },
);

test(
  "teams-bot-033 reuses the earlier personal chat history without repeating the current message",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const prompt = "continue this private task";
    const earlier = [
      "the target is staging",
      "unrelated private task",
      "remember the private deployment target",
    ];
    inbox.history.personal.push(
      ...earlier.map((text, index) => {
        return inbox.graphMessage(`earlier-${index}`, text, 3 + index);
      }),
      inbox.graphMessage(inbox.installation.teamsActivityId, prompt, 10),
    );
    const fixture = await inbox.entitled();
    const execution = await fixture.receive(inbox.personal(prompt));
    expect(execution.prompt.endsWith(prompt)).toBeTruthy();
    for (const text of earlier) {
      expect(execution.prompt).toContain(text);
    }
    expect(execution.appendSystemPrompt).not.toContain(prompt);
  },
);

test("teams-bot-035 gives the connected member an insufficient credits reply", async () => {
  const inbox = teamsInbox();
  inbox.mockProvider();
  onTestFinished(inbox.remove);
  await inbox.connect();
  await deliver(
    teamsMessageActivityForTest(inbox.installation, {
      text: "<at>Nova</at> help with the release",
    }),
  );
  expect(inbox.userNotices()).toContainEqual(
    expect.stringContaining("Insufficient credits"),
  );
});

async function teamsNativeSender() {
  const inbox = teamsInbox();
  const fixture = await inbox.entitled();
  const { installation } = inbox;
  const execution = await fixture.receive(
    teamsMessageActivityForTest(installation),
  );
  const deliveries: {
    path: string;
    authorization: string | null;
    body: unknown;
  }[] = [];
  const directConversations: unknown[] = [];
  const dmId = `a:pick-workflow-${installation.fixtureId}`;
  const conversationsUrl = `${installation.serviceUrl}v3/conversations`;
  server.use(
    http.post(conversationsUrl, async ({ request }) => {
      directConversations.push(await request.json());
      return HttpResponse.json({ id: dmId });
    }),
    http.post(
      `${conversationsUrl}/:conversation/activities/:activity?`,
      async ({ request }) => {
        deliveries.push({
          path: new URL(request.url).pathname,
          authorization: request.headers.get("authorization"),
          body: await request.json(),
        });
        return HttpResponse.json({ id: "native-delivery" });
      },
    ),
    http.get(`${conversationsUrl}/${dmId}/members/:user`, ({ params }) => {
      return HttpResponse.json({
        id: params.user,
        tenantId: installation.teamsTenantId,
        ...(params.user === installation.teamsUserId
          ? { aadObjectId: installation.teamsAadObjectId }
          : {}),
      });
    }),
  );
  const client = setupApp({ context, routes: integrationsTeamsMessageRoutes })(
    integrationsTeamsMessageContract,
  );
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return {
    installation,
    client,
    headers,
    deliveries,
    directConversations,
    dmId,
    conversationsUrl,
  };
}

test("keeps a Teams personal conversation reply free of self mentions", async () => {
  const inbox = teamsInbox();
  const fixture = await inbox.entitled();
  const conversationId = `a:personal-${inbox.installation.fixtureId}`;
  const execution = await fixture.receive(
    inbox.personal("Send the agenda", undefined, conversationId),
  );
  const text = "Here is the agenda";
  await accept(
    setupApp({ context, routes: integrationsTeamsMessageRoutes })(
      integrationsTeamsMessageContract,
    ).sendMessage({
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
      body: { conversationId, text },
    }),
    [200],
  );
  expect(inbox.messages.at(-1)?.body.text).toBe(text);
});

test(
  "integrations-teams-001 attributes a Markdown reply in the connected Teams thread",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await teamsNativeSender();
    const {
      teamsConversationId,
      teamsThreadId,
      teamsTenantId,
      teamsAadObjectId,
    } = sender.installation;
    const r = await accept(
      sender.client.sendMessage({
        headers: sender.headers,
        body: {
          conversationId: teamsConversationId,
          activityId: teamsThreadId,
          text: "Hello from Teams CLI",
        },
      }),
      [200],
    );
    expect(r.body).toStrictEqual({
      ok: true,
      activityId: "native-delivery",
      conversationId: teamsConversationId,
    });
    expect(sender.deliveries).toHaveLength(1);
    expect(sender.deliveries[0]).toMatchObject({
      authorization: `Bearer ${providerToken.access_token}`,
      body: {
        type: "message",
        textFormat: "markdown",
        text: "Hello from Teams CLI\n\nTriggered by <at>Ada Lovelace</at>",
        replyToId: teamsThreadId,
        channelData: { tenant: { id: teamsTenantId } },
        entities: [
          {
            type: "mention",
            mentioned: { id: teamsAadObjectId, name: "Ada Lovelace" },
            text: "<at>Ada Lovelace</at>",
          },
        ],
      },
    });
  },
);

async function sendWithoutMembership(kind: "missing" | "different-tenant") {
  const sender = await teamsNativeSender();
  const { teamsConversationId, teamsUserId, teamsAadObjectId } =
    sender.installation;
  server.use(
    http.get(`${sender.conversationsUrl}/:conversation/members/:user`, () => {
      if (kind === "missing") {
        return HttpResponse.json(
          { error: { code: "MemberNotFound" } },
          { status: 404 },
        );
      }
      return HttpResponse.json({
        id: teamsUserId,
        aadObjectId: teamsAadObjectId,
        tenantId: "different-tenant",
      });
    }),
  );
  const response = await accept(
    sender.client.sendMessage({
      headers: sender.headers,
      body: {
        conversationId: teamsConversationId,
        text: "Do not deliver this update",
      },
    }),
    [404],
  );
  return { response, deliveries: sender.deliveries };
}

test(
  "integrations-teams-002 keeps a message from a conversation the member has left",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { response, deliveries } = await sendWithoutMembership("missing");
    expect(response.body.error.code).toBe("NOT_FOUND");
    expect(deliveries).toStrictEqual([]);
  },
);

test(
  "integrations-teams-003 requires membership in the connected tenant for a Teams message",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { response, deliveries } =
      await sendWithoutMembership("different-tenant");
    expect(response.body.error.code).toBe("NOT_FOUND");
    expect(deliveries).toStrictEqual([]);
  },
);

async function sendWorkflowCard(user: "me" | "29:other-recipient") {
  const sender = await teamsNativeSender();
  const { teamsUserId, teamsTenantId, teamsBotId, teamsAadObjectId } =
    sender.installation;
  const original = { type: "TextBlock", text: "Pick a workflow" };
  const r = await accept(
    sender.client.sendMessage({
      headers: sender.headers,
      body: {
        user,
        text: "Pick a workflow",
        card: {
          type: "AdaptiveCard",
          version: "1.5",
          msteams: { width: "Full" },
          body: [original],
        },
      },
    }),
    [200],
  );
  expect(r.body).toStrictEqual({
    ok: true,
    activityId: "native-delivery",
    conversationId: sender.dmId,
  });
  expect(sender.deliveries).toHaveLength(1);
  expect(sender.deliveries[0]).toMatchObject({
    path: expect.stringContaining(encodeURIComponent(sender.dmId)),
    authorization: `Bearer ${providerToken.access_token}`,
    body: {
      type: "message",
      summary:
        user === "me"
          ? "Pick a workflow"
          : "Pick a workflow\n\nTriggered by <at>Ada Lovelace</at>",
      channelData: { tenant: { id: teamsTenantId } },
      attachments: [
        {
          contentType: "application/vnd.microsoft.card.adaptive",
          content:
            user === "me"
              ? {
                  type: "AdaptiveCard",
                  body: [original],
                  msteams: { width: "Full" },
                }
              : {
                  type: "AdaptiveCard",
                  body: [
                    original,
                    {
                      type: "TextBlock",
                      size: "Small",
                      isSubtle: true,
                      separator: true,
                      text: "Triggered by <at>Ada Lovelace</at>",
                    },
                  ],
                  msteams: {
                    width: "Full",
                    entities: [
                      {
                        type: "mention",
                        mentioned: {
                          id: teamsAadObjectId,
                          name: "Ada Lovelace",
                        },
                        text: "<at>Ada Lovelace</at>",
                      },
                    ],
                  },
                },
        },
      ],
    },
  });
  return {
    created: sender.directConversations,
    teamsUserId,
    teamsTenantId,
    teamsBotId,
  };
}

test(
  "integrations-teams-004 sends a full-width workflow card to the connected member",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { created, teamsUserId, teamsTenantId, teamsBotId } =
      await sendWorkflowCard("me");
    expect(created).toMatchObject([
      {
        isGroup: false,
        bot: { id: teamsBotId, name: "Nova" },
        members: [{ id: teamsUserId, name: "Ada Lovelace" }],
        channelData: { tenant: { id: teamsTenantId } },
      },
    ]);
  },
);

test(
  "integrations-teams-005 sends a full-width workflow card to the selected Teams user",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const user = "29:other-recipient";
    const { created, teamsTenantId, teamsBotId } = await sendWorkflowCard(user);
    expect(created).toMatchObject([
      {
        isGroup: false,
        bot: { id: teamsBotId, name: "Nova" },
        members: [{ id: user }],
        channelData: { tenant: { id: teamsTenantId } },
      },
    ]);
  },
);

test(
  "chat-event-annotations-003 links an Okou prompt to its exact Teams message and tenant",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const { installation } = inbox;
    const execution = await fixture.receive(
      teamsMessageActivityForTest(installation, { replyToId: null }),
    );
    const events = await canonical(execution, inbox.actor);
    const prompt = events.find((event) => {
      return (
        event.eventType === "input.prompt" && event.runId === execution.runId
      );
    });
    const source =
      prompt?.eventType === "input.prompt"
        ? prompt.userMessage?.parts.find((part) => {
            return part.type === "source" && part.kind === "teams";
          })
        : undefined;
    expect(source).toMatchObject({
      type: "source",
      kind: "teams",
      href: expect.stringContaining("https://teams.microsoft.com/l/message/"),
    });
    const url =
      source?.type === "source" && source.kind === "teams"
        ? source.href
        : undefined;
    if (!url) {
      throw new Error("Expected the Teams source URL");
    }
    const link = new URL(url);
    expect(link.pathname).toBe(
      `/l/message/${encodeURIComponent(installation.teamsChannelId)}/${encodeURIComponent(installation.teamsActivityId)}`,
    );
    expect(link.searchParams.get("tenantId")).toBe(installation.teamsTenantId);
  },
);

test(
  "internal-callbacks-teams-011 delivers the fallback Markdown only after the signed Teams Run completes",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled(false);
    const installation = inbox.installation;
    const task = "Review the release sign-off";
    const titleInputs: string[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const input = openRouterTextRequest(await request.json());
        titleInputs.push(
          input.messages
            .filter(({ role }) => {
              return role === "user";
            })
            .map(({ content }) => {
              return content;
            })
            .join("\n"),
        );
        return openRouterTextResponse("Release sign-off");
      }),
    );
    const execution = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        text: `<at>Nova</at> ${task}`,
      }),
    );
    const projected = await canonical(execution, inbox.actor);
    expect(projected).toContainEqual(
      expect.objectContaining({
        eventType: "input.prompt",
        userMessage: expect.objectContaining({
          parts: expect.arrayContaining([
            expect.objectContaining({
              type: "text",
              text: expect.stringContaining(task),
            }),
            expect.objectContaining({
              type: "source",
              kind: "teams",
              href: expect.stringContaining(installation.teamsActivityId),
            }),
          ]),
        }),
      }),
    );
    const emitted: { authorization: string | null; body: unknown }[] = [];
    let tokenRequests = 0;
    server.use(
      http.post(botTokenUrl, () => {
        tokenRequests += 1;
        return HttpResponse.json(providerToken);
      }),
      http.post(
        `${installation.serviceUrl}v3/conversations/:conversationId/activities/:activityId`,
        async ({ request, params }) => {
          if (
            params.conversationId !== installation.teamsConversationId ||
            params.activityId !== installation.teamsActivityId
          ) {
            return;
          }
          emitted.push({
            authorization: request.headers.get("authorization"),
            body: await request.json(),
          });
          return HttpResponse.json({ id: "release-completion" });
        },
      ),
    );
    const messages = inbox.messages.length;
    const reactions = inbox.reactions.length;
    const ping = await callbacks.requestAgentHeartbeat(
      { runId: execution.runId },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    expect(ping.body).toStrictEqual({ ok: true });
    expect(tokenRequests).toBe(0);
    expect(emitted).toStrictEqual([]);
    expect(inbox.messages).toHaveLength(messages);
    expect(inbox.reactions).toHaveLength(reactions);

    const reply = "Task completed successfully.";
    await complete(execution);
    expect(emitted).toStrictEqual([
      expect.objectContaining({
        authorization: `Bearer ${providerToken.access_token}`,
        body: expect.objectContaining({
          text: expect.stringContaining(reply),
          textFormat: "markdown",
        }),
      }),
    ]);
    expect(inbox.reactions.slice(reactions)).toStrictEqual([
      { id: installation.teamsActivityId, action: "remove" },
    ]);
    await expect(canonical(execution, inbox.actor)).resolves.toContainEqual(
      expect.objectContaining({
        eventType: "output.message",
        runId: execution.runId,
        content: reply,
      }),
    );
    expect(titleInputs).toContainEqual(expect.stringContaining(task));
  },
);

test(
  "internal-callbacks-teams-013 launches the next Teams participant without the first member's native session",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled(false, "team");
    const installed = inbox.installation;
    const grace = teamsConnectFixture({
      orgId: installed.orgId,
      teamsTenantId: installed.teamsTenantId,
    });
    const member = bdd.user({
      userId: grace.userId,
      orgId: grace.orgId,
      orgRole: "org:member",
    });
    server.use(
      http.get(`${graph}/me`, () => {
        return HttpResponse.json({
          id: grace.teamsAadObjectId,
          displayName: "Grace Hopper",
          userPrincipalName: grace.teamsUserPrincipalName,
        });
      }),
      http.get(`${graph}/users/${grace.teamsAadObjectId}`, () => {
        return HttpResponse.json({
          id: grace.teamsAadObjectId,
          displayName: "Grace Hopper",
          userPrincipalName: grace.teamsUserPrincipalName,
        });
      }),
      http.get(
        `${installed.serviceUrl}v3/conversations/:chat/members/${grace.teamsUserId}`,
        () => {
          return HttpResponse.json({
            id: grace.teamsUserId,
            tenantId: grace.teamsTenantId,
            aadObjectId: grace.teamsAadObjectId,
          });
        },
      ),
    );
    const memberRuns = publicRunOwner(context, member);
    await bdd.completeOnboarding(member);
    await runs.ensurePersonalSubscriptionModel(member, {
      model: "claude-opus-5-5",
    });
    const oauth = setupApp({ context, routes: teamsOauthRoutes })(
      teamsOauthContract,
    );
    const headers = session(member);
    const start = await accept(
      oauth.connect({ query: { flow: "connect" }, extraHeaders: headers }),
      [307],
    );
    const location = start.headers.get("location");
    const state = location && new URL(location).searchParams.get("state");
    if (!state) {
      throw new Error("Expected Teams to return a member OAuth state");
    }
    const link = await accept(
      oauth.callback({
        query: { state, code: "verified-grace-code" },
        extraHeaders: headers,
      }),
      [307],
    );
    const finished = link.headers.get("location");
    if (!finished) {
      throw new Error("Expected Teams to acknowledge the second account");
    }
    expect(new URL(finished).searchParams.get("error")).toBeNull();

    const initial = await fixture.receive(
      teamsMessageActivityForTest(installed, {
        text: "<at>Nova</at> Draft the release checklist",
      }),
    );
    await complete(initial);
    const prompt =
      "Cross-check the release checklist against the rollback plan";
    const followup = await fixture.receive(
      teamsMessageActivityForTest(installed, {
        id: grace.teamsActivityId,
        from: {
          id: grace.teamsUserId,
          name: "Grace Hopper",
          aadObjectId: grace.teamsAadObjectId,
          userPrincipalName: grace.teamsUserPrincipalName,
        },
        text: `<at>Nova</at> ${prompt}`,
      }),
    );
    memberRuns.rememberExecution(followup.runId, followup.sandboxToken);
    expect(followup.prompt).toContain(prompt);
    expect(executionEnvironment(followup).ANTHROPIC_MODEL).toBe(
      "claude-opus-5-5",
    );
    expect(followup.runId).not.toBe(initial.runId);
    expect(followup.continueSession).toBeFalsy();
    await complete(followup);
  },
);

test(
  "internal-callbacks-teams-016 clears the Teams reaction and links billing after a credit failure",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled(false, "pro", true);
    const { installation } = inbox;
    const first = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        text: "<at>Nova</at> Check the release readiness",
      }),
    );
    const completed = await callbacks.requestAgentComplete(
      {
        runId: first.runId,
        exitCode: 1,
        failureReason: "insufficient_credits",
      },
      { authorization: `Bearer ${first.sandboxToken}` },
      [200],
    );
    expect(completed.body).toMatchObject({ status: "failed" });
    const notices = inbox.userNotices().filter((notice) => {
      return notice?.includes("?settings=billing");
    });
    expect(notices).toMatchObject([
      expect.stringMatching(/insufficient credits|add credits/iu),
    ]);
    expect(
      inbox.reactions.filter(({ action }) => {
        return action === "remove";
      }),
    ).toStrictEqual([{ id: installation.teamsActivityId, action: "remove" }]);

    const prompt = "Review the rollback checks";
    const second = await fixture.receive(
      teamsMessageActivityForTest(installation, {
        id: "continue-after-billing-notice",
        text: `<at>Nova</at> ${prompt}`,
      }),
    );
    expect(second.runId).not.toBe(first.runId);
    expect(threadOf(second)).toBe(threadOf(first));
    expect(second.prompt).toContain(prompt);
    expect(second.continueSession).toBeTruthy();
    await complete(second);
  },
);

test(
  "test-teams-state-001 dispatches a personal Teams message with its Runner context and Chat source",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled(false, "pro", true);
    const tenantId = inbox.installation.teamsTenantId;
    const conversation = "19:e2e-dm@thread.v2";
    const activityId = "activity-e2e";
    const prompt = "hello from teams diagnostics";
    await expect(inbox.ready()).resolves.toMatchObject({
      isInstalled: true,
      isConnected: true,
      tenantId,
    });
    server.use(
      http.get(
        `${graph}/users/${inbox.installation.teamsAadObjectId}/teamwork/installedApps`,
        () => {
          return HttpResponse.json({ value: [] });
        },
      ),
    );
    const execution = await fixture.receive(
      inbox.personal(prompt, activityId, conversation),
    );
    const [outcome, events] = await Promise.all([
      runs.readThreadRunOutcome(
        inbox.actor,
        threadOf(execution),
        execution.runId,
      ),
      canonical(execution, inbox.actor),
    ]);
    expect(outcome).toMatchObject({
      status: "running",
    });
    expect(execution.prompt.endsWith(prompt)).toBeTruthy();
    for (const field of [
      `Tenant ID: ${tenantId}`,
      `Conversation ID: ${conversation}`,
      "Conversation type: personal",
      `Thread ID: ${activityId}`,
      `Activity ID: ${activityId}`,
    ]) {
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(field);
    }
    const input = events.find((event) => {
      return (
        event.eventType === "input.prompt" && event.runId === execution.runId
      );
    });
    if (input?.eventType !== "input.prompt") {
      throw new Error("Expected the personal Teams input in Chat history");
    }
    expect(input.userMessage.parts).toContainEqual({
      type: "text",
      text: prompt,
    });
    const source = input.userMessage.parts.find((part) => {
      return part.type === "source" && part.kind === "teams";
    });
    if (source?.type !== "source" || source.kind !== "teams" || !source.href) {
      throw new Error("Expected a Teams source link");
    }
    const link = new URL(source.href);
    expect(link.origin).toBe("https://teams.microsoft.com");
    expect(link.searchParams.get("tenantId")).toBe(tenantId);
    expect(decodeURIComponent(link.pathname)).toBe(
      `/l/message/${conversation}/${activityId}`,
    );
    expect(
      JSON.parse(link.searchParams.get("context") ?? "null"),
    ).toStrictEqual({ contextType: "chat" });
    await complete(execution);
  },
);

const teamsRecoverySwitchActionDataSchema = object({
  action: string(),
  eventId: string(),
});

const teamsRecoveryDialogResponseSchema = object({
  task: object({
    type: literal("continue"),
    value: object({
      title: literal("Switch model"),
      card: object({
        content: object({
          actions: array(
            object({
              title: string(),
              data: object({
                action: string(),
                eventId: string(),
                selectedModel: string(),
                updatedAt: string(),
              }).optional(),
            }),
          ),
        }),
      }),
    }),
  }),
});

const teamsRecoveryMessageResponseSchema = object({
  task: object({
    type: literal("message"),
    value: string(),
  }),
});

test(
  "integration-model-recovery-teams-001 opens a native dialog and saves only the requesting owner's conversation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = teamsInbox();
    const fixture = await inbox.entitled();
    const conversationId = `a:personal-${inbox.installation.fixtureId}`;
    const execution = await fixture.receive(
      inbox.personal("Review the quarterly roadmap", undefined, conversationId),
    );
    const threadId = threadOf(execution);

    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 1,
        error: "Your Claude account requires verification.",
        failureReason: "account_verification_required",
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );

    const switchActionData = inbox.messages
      .flatMap(({ body }) => {
        return (body.attachments ?? []).flatMap(({ content }) => {
          return content?.actions ?? [];
        });
      })
      .find((action) => {
        return action.title === "Switch model";
      })?.data;
    const recoveryAction =
      teamsRecoverySwitchActionDataSchema.parse(switchActionData);

    const rawTeamsBot = setupRawAppRequest({
      context,
      routes: teamsBotRoutes,
    });
    let invokeSeq = 0;
    async function postInvoke(
      name: "task/fetch" | "task/submit",
      from: { readonly id: string; readonly aadObjectId: string },
      data: Record<string, unknown>,
    ) {
      invokeSeq += 1;
      const response = await rawTeamsBot("/api/webhooks/teams/bot", {
        method: "POST",
        headers: teamsActivityHeadersForTest(),
        body: JSON.stringify({
          id: `invoke-${inbox.installation.fixtureId}-${invokeSeq}`,
          type: "invoke",
          name,
          serviceUrl: inbox.installation.serviceUrl,
          channelId: "msteams",
          from,
          conversation: { id: conversationId },
          channelData: { tenant: { id: inbox.installation.teamsTenantId } },
          value: { data },
        }),
      });
      expect(response.status).toBe(200);
      return response.body;
    }

    const ownerFrom = {
      id: inbox.installation.teamsUserId,
      aadObjectId: inbox.installation.teamsAadObjectId,
    };
    const dialog = teamsRecoveryDialogResponseSchema.parse(
      await postInvoke("task/fetch", ownerFrom, recoveryAction),
    );
    const saveData = dialog.task.value.card.content.actions.find((action) => {
      return action.title === "Save";
    })?.data;
    if (!saveData) {
      throw new Error("Expected Save action data in Teams recovery dialog");
    }

    const chat = createChatFilesBddApi(context);
    const foreignResult = teamsRecoveryMessageResponseSchema.parse(
      await postInvoke(
        "task/submit",
        { id: "foreign-teams-user", aadObjectId: "foreign-aad-object-id" },
        { ...saveData, model: "auto" },
      ),
    );
    expect(foreignResult.task.value).toContain("no longer current");
    await expect(
      chat.readThreadMetadata(inbox.actor, threadId),
    ).resolves.toMatchObject({ selectedModel: "claude-fable-5-1" });

    const ownerResult = teamsRecoveryMessageResponseSchema.parse(
      await postInvoke("task/submit", ownerFrom, {
        ...saveData,
        model: "auto",
      }),
    );
    expect(ownerResult.task.value).toContain("Switched to Okou");
    const continuedRun = await fixture.next();
    expect(threadOf(continuedRun)).toBe(threadId);
    await expect(
      chat.readThreadMetadata(inbox.actor, threadId),
    ).resolves.toMatchObject({ selectedModel: "auto" });
  },
);
