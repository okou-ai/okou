import { slackChannelsContract } from "@okouai/api-contracts/contracts/slack-channels";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { server } from "../../../mocks/server";
import { slackChannelsRoutes } from "../slack-channels";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createFixtureTracker, createRouteMocks } from "./helpers/route-test";
import {
  createPublicSlackOrgApi,
  type PublicSlackOrgFixture,
} from "./helpers/slack-public-install";

const context = testContext();
const clerkDirectory = createStore();

interface SlackChannelPage {
  readonly channels: readonly {
    readonly id: string;
    readonly name: string;
    readonly is_private: boolean;
  }[];
  readonly nextCursor?: string;
}

interface SlackChannelRequest {
  readonly authorization: string | null;
  readonly params: Record<string, string>;
}

/** Slack answers `users.conversations` with the given pages in order. */
function serveSlackChannels(
  pages: readonly SlackChannelPage[],
): SlackChannelRequest[] {
  const requests: SlackChannelRequest[] = [];
  server.use(
    http.get("https://slack.com/api/users.conversations", ({ request }) => {
      const url = new URL(request.url);
      requests.push({
        authorization: request.headers.get("authorization"),
        params: Object.fromEntries(url.searchParams),
      });
      const cursor = url.searchParams.get("cursor");
      const index = cursor ? Number(cursor) : 0;
      const page = pages[index] ?? { channels: [] };
      return HttpResponse.json({
        ok: true,
        channels: page.channels,
        response_metadata: { next_cursor: page.nextCursor ?? "" },
      });
    }),
  );
  return requests;
}

async function listChannels(userId: string, orgId: string) {
  await clerkDirectory.set(
    seedOrgMembership$,
    { orgId, userId, role: "admin" },
    context.signal,
  );
  createRouteMocks(context).clerk.session(userId, orgId);
  return await accept(
    setupApp({ context, routes: slackChannelsRoutes })(
      slackChannelsContract,
    ).list({ headers: { authorization: "Bearer clerk-session" } }),
    [200, 404],
  );
}

describe("GET /api/slack/channels", () => {
  const trackWorkspace = createFixtureTracker<PublicSlackOrgFixture>(
    (workspace) => {
      return createPublicSlackOrgApi(context).uninstallWorkspace(
        workspace.slackWorkspaceId,
      );
    },
  );

  it("slack-channels-004 collects channels across every Slack page", async () => {
    const slack = createPublicSlackOrgApi(context);
    const org = await slack.installOrg({ withConnection: true });
    const requests = serveSlackChannels([
      {
        channels: [{ id: "C001", name: "page-one", is_private: false }],
        nextCursor: "1",
      },
      { channels: [{ id: "C002", name: "page-two", is_private: false }] },
    ]);

    const response = await listChannels(org.userId, org.orgId);

    expect(response.status).toBe(200);
    expect(response.body).toStrictEqual({
      channels: [
        { id: "C001", name: "page-one" },
        { id: "C002", name: "page-two" },
      ],
    });
    expect(requests).toHaveLength(2);
  });

  it("slack-channels-003 returns channels shared by the connected user and bot sorted by name", async () => {
    const slack = createPublicSlackOrgApi(context);
    const org = await slack.installOrg({ withConnection: true });
    const requests = serveSlackChannels([
      {
        channels: [
          { id: "C001", name: "general", is_private: false },
          { id: "C002", name: "random", is_private: false },
          { id: "C003", name: "alpha", is_private: true },
        ],
      },
    ]);

    const response = await listChannels(org.userId, org.orgId);

    expect(requests).toStrictEqual([
      {
        authorization: `Bearer ${org.botToken}`,
        params: {
          limit: "200",
          user: org.slackUserId,
          types: "public_channel,private_channel",
          exclude_archived: "true",
        },
      },
    ]);
    expect(response.status).toBe(200);
    expect(response.body).toStrictEqual({
      channels: [
        { id: "C003", name: "alpha" },
        { id: "C001", name: "general" },
        { id: "C002", name: "random" },
      ],
    });
  });

  function channelScope() {
    const integrations = createBddIntegrationApi(context);
    const requests = serveSlackChannels([
      { channels: [{ id: "C001", name: "releases", is_private: false }] },
    ]);
    return {
      integrations,
      async list(actor: PublicSlackOrgFixture["actor"]) {
        const { body } = await integrations.requestListSlackChannels(
          actor,
          [200],
        );
        expect(body).toStrictEqual({
          channels: [{ id: "C001", name: "releases" }],
        });
      },
      async deny(actor: PublicSlackOrgFixture["actor"]) {
        const before = requests.length;
        const { body } = await integrations.requestListSlackChannels(
          actor,
          [404],
        );
        expect(body).toStrictEqual({
          error: {
            code: "NOT_FOUND",
            message: "No Slack account connected for this user",
          },
        });
        expect(requests).toHaveLength(before);
      },
      targets() {
        return requests.map(({ authorization, params }) => {
          return [authorization, params.user];
        });
      },
    };
  }

  it("slack-channels-001 (1/2) scopes sequential reads to each linked member of the same workspace", async () => {
    const slack = createPublicSlackOrgApi(context);
    const primary = await trackWorkspace(
      slack.installOrg({ withConnection: true }),
    );
    const scope = channelScope();
    const peer = scope.integrations.user({
      orgId: primary.orgId,
      orgRole: "org:member",
    });
    await scope.list(primary.actor);
    await scope.deny(peer);
    const linked = await slack.connectMember({
      orgId: primary.orgId,
      userId: peer.userId,
      slackWorkspaceId: primary.slackWorkspaceId,
    });
    await scope.list(peer);
    await scope.list(primary.actor);
    expect(scope.targets()).toStrictEqual([
      [`Bearer ${primary.botToken}`, primary.slackUserId],
      [`Bearer ${primary.botToken}`, linked.slackUserId],
      [`Bearer ${primary.botToken}`, primary.slackUserId],
    ]);
  });

  it("slack-channels-001 (2/2) alternates installed workspaces without borrowing a bot token for an uninstalled workspace", async () => {
    const slack = createPublicSlackOrgApi(context);
    const first = await trackWorkspace(
      slack.installOrg({ withConnection: true }),
    );
    const second = await trackWorkspace(
      slack.installOrg({ withConnection: true }),
    );
    const scope = channelScope();
    await scope.list(first.actor);
    await scope.list(second.actor);
    await scope.deny(scope.integrations.user());
    await scope.list(first.actor);
    expect(scope.targets()).toStrictEqual([
      [`Bearer ${first.botToken}`, first.slackUserId],
      [`Bearer ${second.botToken}`, second.slackUserId],
      [`Bearer ${first.botToken}`, first.slackUserId],
    ]);
  });
});
