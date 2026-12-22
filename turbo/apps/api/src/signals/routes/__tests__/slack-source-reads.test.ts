import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { integrationsSlackReadContract } from "@okouai/api-contracts/contracts/integrations-slack-read";
import {
  integrationsSlackDownloadFileContract,
  integrationsSlackMessageContract,
} from "@okouai/api-contracts/contracts/integrations";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsSlackReadRoutes } from "../integrations-slack-read";
import { integrationsSlackRoutes } from "../integrations-slack";
import { integrationsSlackMessageRoutes } from "../integrations-slack-message";
import { createBddApi } from "./helpers/api-bdd";
import {
  createBddIntegrationApi,
  mockSlackIdentityLookup,
} from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const channel = "C0SOURCE";
const dm = "D0SOURCE";
const other = "C0OTHER";
const bytes = "Source conversation report";
const reads = setupApp({ context, routes: integrationsSlackReadRoutes })(
  integrationsSlackReadContract,
);
const downloads = setupApp({ context, routes: integrationsSlackRoutes })(
  integrationsSlackDownloadFileContract,
);

async function sourceRun(privateChat = false, ownInstallation = false) {
  const bdd = createBddApi(context);
  const integrations = createBddIntegrationApi(context);
  const workspaces = createPublicSlackOrgApi(context);
  const installed = new Set<string>();
  const owner = await publicChatActor(context, {
    runner: { maxConcurrent: 2 },
    restoreEnvironment: () => {
      integrations.configureSlackAppMocks();
    },
    optionalEnvironmentNames: [
      "SLACK_SIGNING_SECRET",
      "SLACK_OAUTH_CLIENT_ID",
      "SLACK_OAUTH_CLIENT_SECRET",
    ],
    beforeWorkspaceCleanup: async () => {
      for (const workspaceId of installed) {
        await workspaces.uninstallWorkspace(workspaceId);
      }
    },
  });
  const home = await owner.run(() => {
    integrations.configureSlackAppMocks();
    return integrations.installSlackWorkspace(
      ownInstallation
        ? { ...owner.actor, orgRole: "org:admin" }
        : bdd.user({ orgRole: "org:admin" }),
    );
  });
  const workspace = {
    slackWorkspaceId: home.teamId,
    botUserId: home.botUserId,
  };
  installed.add(workspace.slackWorkspaceId);
  const { slackUserId } = ownInstallation
    ? { slackUserId: home.installerSlackUserId }
    : await owner.run(() => {
        if (!owner.actor.orgId) {
          throw new Error("Expected the source user to belong to an org");
        }
        return workspaces.connectMember({
          orgId: owner.actor.orgId,
          userId: owner.actor.userId,
          slackWorkspaceId: workspace.slackWorkspaceId,
        });
      });
  const conversation = privateChat ? dm : channel;
  const permissions = {
    user: true,
    bot: true,
    identity: true,
    revokeDuringFileLookup: false,
  };
  const binaryRequests: string[] = [];
  server.use(
    http.get("https://slack.com/api/users.info", ({ request }) => {
      return HttpResponse.json({
        ok: true,
        user: {
          id: new URL(request.url).searchParams.get("user"),
          team_id: permissions.identity
            ? workspace.slackWorkspaceId
            : "T0WRONG",
          deleted: false,
          is_bot: false,
        },
      });
    }),
    http.get("https://slack.com/api/conversations.members", ({ request }) => {
      const cursor = new URL(request.url).searchParams.get("cursor");
      return HttpResponse.json({
        ok: true,
        members: cursor
          ? permissions.user
            ? [slackUserId]
            : []
          : permissions.bot
            ? [workspace.botUserId]
            : [],
        response_metadata: {
          next_cursor: cursor ? "" : "source-members-page-2",
        },
      });
    }),
    http.get("https://slack.com/api/conversations.info", ({ request }) => {
      const id = new URL(request.url).searchParams.get("channel");
      return HttpResponse.json({
        ok: true,
        channel: {
          id,
          name: "Source group",
          is_private: true,
          is_im: privateChat,
          is_mpim: false,
          is_read_only: true,
          user: slackUserId,
        },
      });
    }),
    http.get("https://slack.com/api/users.conversations", () => {
      return HttpResponse.json({
        ok: true,
        channels: [
          { id: conversation, name: "Source group", is_private: true },
          { id: other, name: "Unrelated group", is_private: true },
        ],
      });
    }),
    http.get("https://slack.com/api/conversations.history", () => {
      return HttpResponse.json({
        ok: true,
        messages: [
          { type: "message", ts: "1710000000.000001", text: "Source history" },
        ],
        has_more: true,
        response_metadata: { next_cursor: "history-page-2" },
      });
    }),
    http.get("https://slack.com/api/conversations.replies", () => {
      return HttpResponse.json({
        ok: true,
        messages: [
          { type: "message", ts: "1710000000.000002", text: "Source reply" },
        ],
        has_more: false,
      });
    }),
    http.get("https://slack.com/api/files.info", ({ request }) => {
      const id = new URL(request.url).searchParams.get("file");
      if (permissions.revokeDuringFileLookup) {
        permissions.user = false;
      }
      return HttpResponse.json({
        ok: true,
        file: {
          id,
          name: "report.txt",
          size: bytes.length,
          mimetype: "text/plain",
          channels: id === "F0SOURCE" ? [conversation] : [other],
          url_private: `https://files.slack.com/files-pri/${id}/report.txt`,
        },
      });
    }),
    http.get("https://files.slack.com/*", ({ request }) => {
      const id = new URL(request.url).pathname.split("/")[2];
      if (!id) {
        throw new Error("Missing Slack file ID");
      }
      binaryRequests.push(id);
      if (
        request.headers.get("authorization") !==
        `Bearer xoxb-bdd-${home.teamId}`
      ) {
        return new HttpResponse(null, { status: 401 });
      }
      return HttpResponse.arrayBuffer(new TextEncoder().encode(bytes).buffer, {
        headers: {
          "content-type": "text/plain",
          "content-length": String(bytes.length),
        },
      });
    }),
  );
  const threadTs = `${Math.floor(now() / 1000)}.000001`;
  const execution = await owner.run(async () => {
    await integrations.postSlackEvent(workspace.slackWorkspaceId, {
      type: privateChat ? "message" : "app_mention",
      user: slackUserId,
      channel: conversation,
      ...(privateChat ? { channel_type: "im" } : {}),
      ts: threadTs,
      text: `<@${workspace.botUserId}> Read the source history and report`,
    });
    await flushApiTasksForTest();
    const dispatched = await createRunsApi(context).nextReceivedExecution(
      owner.runnerGroup,
    );
    owner.rememberExecution(dispatched.runId, dispatched.sandboxToken);
    return dispatched;
  });
  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return {
    owner,
    threadTs,
    execution,
    workspaces,
    workspace,
    slackUserId,
    permissions,
    binaryRequests,
    conversation,
    headers,
    integrations,
  };
}

test(
  "reads only the consumed foreign-org source and its files without granting workspace-wide discovery",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const source = await sourceRun();
    const listed = await accept(
      reads.listChannels({ headers: source.headers, query: { limit: 10 } }),
      [200],
    );
    expect(
      listed.body.channels.map((item) => {
        return item.id;
      }),
    ).toStrictEqual([channel]);
    expect(listed.body.nextCursor).toBeNull();
    const history = await accept(
      reads.history({
        headers: source.headers,
        query: { channel, cursor: "history-page-2", limit: 10 },
      }),
      [200],
    );
    expect(history.body.messages[0]?.text).toBe("Source history");
    expect(history.body.nextCursor).toBe("history-page-2");
    const replies = await accept(
      reads.replies({
        headers: source.headers,
        query: { channel, thread: "1710000000.000001", limit: 10 },
      }),
      [200],
    );
    expect(replies.body.messages[0]?.text).toBe("Source reply");
    await accept(
      reads.history({
        headers: source.headers,
        query: { channel: other, limit: 10 },
      }),
      [404],
    );
    const file = await accept(
      downloads.download({
        headers: source.headers,
        query: { file_id: "F0SOURCE" },
      }),
      [200],
    );
    expect(file.body).toBe(bytes);
    await accept(
      downloads.download({
        headers: source.headers,
        query: { file_id: "F0OTHER" },
      }),
      [404],
    );
    expect(source.binaryRequests).toStrictEqual(["F0SOURCE"]);
    await accept(
      setupApp({ context, routes: integrationsSlackMessageRoutes })(
        integrationsSlackMessageContract,
      ).sendMessage({
        headers: source.headers,
        body: { channel, text: "Read access does not grant posting access" },
      }),
      [404],
    );
    createRouteMocks(context).clerk.session(
      source.owner.actor.userId,
      source.owner.actor.orgId,
    );
    const session = { authorization: "Bearer clerk-session" };
    await accept(
      reads.history({ headers: session, query: { channel, limit: 10 } }),
      [404],
    );
    await accept(
      downloads.download({ headers: session, query: { file_id: "F0SOURCE" } }),
      [404],
    );
    expect(source.binaryRequests).toStrictEqual(["F0SOURCE"]);
  },
);

test.each(["user", "bot", "identity", "disconnect", "uninstall"] as const)(
  "revokes source reads after %s authority is removed",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (revoked) => {
    const source = await sourceRun();
    if (revoked === "disconnect") {
      await source.integrations.requestSlackDisconnect(
        source.owner.actor,
        undefined,
        [200],
      );
    } else if (revoked === "uninstall") {
      await source.workspaces.uninstallWorkspace(
        source.workspace.slackWorkspaceId,
      );
    } else {
      source.permissions[revoked] = false;
      if (revoked === "identity") {
        mockSlackIdentityLookup(context, {
          id: source.slackUserId,
          team_id: "T0WRONG",
          is_bot: false,
          real_name: "Slack User",
          profile: { display_name: "Slack User" },
        });
      }
    }
    await accept(
      reads.history({ headers: source.headers, query: { channel, limit: 10 } }),
      [404],
    );
    await accept(
      downloads.download({
        headers: source.headers,
        query: { file_id: "F0SOURCE" },
      }),
      [404],
    );
    expect(source.binaryRequests).toStrictEqual([]);
  },
);

test(
  "preserves an own-org source Run's existing shared-channel discovery and file access",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const source = await sourceRun(false, true);
    const listed = await accept(
      reads.listChannels({ headers: source.headers, query: { limit: 10 } }),
      [200],
    );
    expect(
      listed.body.channels.map((item) => {
        return item.id;
      }),
    ).toStrictEqual([channel, other]);
    const history = await accept(
      reads.history({
        headers: source.headers,
        query: { channel: other, limit: 10 },
      }),
      [200],
    );
    expect(history.body.messages[0]?.text).toBe("Source history");
    const file = await accept(
      downloads.download({
        headers: source.headers,
        query: { file_id: "F0OTHER" },
      }),
      [200],
    );
    expect(file.body).toBe(bytes);
  },
);

test(
  "does not transfer source access to a separate Web Run of the same user",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const source = await sourceRun();
    const web = await source.owner.sendChatRun(source.owner.actor, {
      prompt: "Read the Slack report from another Run",
    });
    const execution = await source.owner.executionInput(web.runId);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    await accept(
      reads.history({ headers, query: { channel, limit: 10 } }),
      [404],
    );
    await accept(
      downloads.download({ headers, query: { file_id: "F0SOURCE" } }),
      [404],
    );
    expect(source.binaryRequests).toStrictEqual([]);
  },
);

test(
  "rechecks source membership after file metadata is fetched",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const source = await sourceRun();
    source.permissions.revokeDuringFileLookup = true;
    await accept(
      downloads.download({
        headers: source.headers,
        query: { file_id: "F0SOURCE" },
      }),
      [404],
    );
    expect(source.binaryRequests).toStrictEqual([]);
  },
);

test(
  "reads only the verified source DM and does not list private conversations as channels",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const source = await sourceRun(true);
    const history = await accept(
      reads.history({
        headers: source.headers,
        query: { channel: dm, limit: 10 },
      }),
      [200],
    );
    expect(history.body.messages[0]?.text).toBe("Source history");
    const listed = await accept(
      reads.listChannels({ headers: source.headers, query: { limit: 10 } }),
      [200],
    );
    expect(listed.body.channels).toStrictEqual([]);
    await accept(
      reads.history({
        headers: source.headers,
        query: { channel: "D0OTHER", limit: 10 },
      }),
      [404],
    );
  },
);

test("steers a Slack reply into the running conversation with its channel and root thread", async () => {
  const source = await sourceRun(false, true);
  const { sandboxToken, runId } = source.execution;
  const text = "Include the source citations in the report";
  await source.integrations.postSlackEvent(source.workspace.slackWorkspaceId, {
    type: "app_mention",
    user: source.slackUserId,
    channel,
    ts: `${Math.floor(now() / 1000)}.000002`,
    thread_ts: source.threadTs,
    text: `<@${source.workspace.botUserId}> ${text}`,
  });
  await flushApiTasksForTest();
  const runs = createRunsApi(context);
  const { input } = await runs.nextSteerableInput(sandboxToken, runId);
  if (!input) {
    throw new Error("Expected the Slack reply on the original Run");
  }
  expect(input.prompt).toContain(text);
  expect(input.prompt).toContain(`Channel ID: ${channel}`);
  expect(input.prompt).toContain(`Thread ID: ${source.threadTs}`);
  await expect(
    runs.declareSteeredInput(sandboxToken, runId, input.eventId),
  ).resolves.toStrictEqual({ outcome: "steered" });
});
