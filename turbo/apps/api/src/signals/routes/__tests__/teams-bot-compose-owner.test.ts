import { teamsBotIngressResponseSchema } from "@okouai/api-contracts/contracts/teams-bot";
import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { teamsConnectContract } from "@okouai/api-contracts/contracts/teams-connect";
import { HttpResponse, http } from "msw";
import { describe, expect, it, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { runsRoutes } from "../runs";
import { teamsConnectRoutes } from "../teams-connect";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createPublicTeamsDispatchFixture } from "./helpers/public-teams-dispatch-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { connectTeamsAccountForTest } from "./helpers/teams-account";
import {
  installTeamsForTest,
  postTeamsActivityForTest,
  setupTeamsConnectTestEnv,
  teamsConnectFixture,
  teamsMessageActivityForTest,
  type TeamsConnectFixture,
} from "./helpers/teams-connect";

const context = testContext();

const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });

interface TeamsDelivery {
  readonly type: unknown;
  readonly text: unknown;
}

/** Teams' Bot Framework connector for one conversation records what it receives. */
function recordTeamsConversation(
  fixture: TeamsConnectFixture,
  conversationId: string,
): TeamsDelivery[] {
  const received: TeamsDelivery[] = [];
  const record = async (
    request: Request,
    params: { conversationId?: unknown },
  ) => {
    if (params.conversationId !== conversationId) {
      return;
    }
    const body: unknown = await request.json();
    received.push({
      type:
        typeof body === "object" && body !== null && "type" in body
          ? body.type
          : undefined,
      text:
        typeof body === "object" && body !== null && "text" in body
          ? body.text
          : undefined,
    });
    return HttpResponse.json({ id: `reply-${received.length}` });
  };
  server.use(
    http.post(
      `${fixture.serviceUrl}v3/conversations/:conversationId/activities`,
      ({ request, params }) => {
        return record(request, params);
      },
    ),
    http.post(
      `${fixture.serviceUrl}v3/conversations/:conversationId/activities/:activityId`,
      ({ request, params }) => {
        return record(request, params);
      },
    ),
  );
  return received;
}

async function readMemberState(fixture: TeamsConnectFixture) {
  createRouteMocks(context).clerk.session(fixture.userId, fixture.orgId);
  const status = await accept(
    setupApp({ context, routes: teamsConnectRoutes })(
      teamsConnectContract,
    ).getStatus({ headers: SESSION }),
    [200],
  );
  const queue = await accept(
    setupApp({ context, routes: runsRoutes })(runsQueueContract).getQueue({
      headers: SESSION,
    }),
    [200],
  );
  return { status: status.body, queue: queue.body };
}

describe("Teams bot personal message owner", () => {
  it("teams-bot-compose-owner-003 asks an unidentified Teams sender to connect without starting a Run", async () => {
    const fixture = teamsConnectFixture();
    setupTeamsConnectTestEnv();
    await installTeamsForTest(context.signal, fixture);
    await connectTeamsAccountForTest(context, fixture, { learnSender: false });
    const before = await readMemberState(fixture);
    const personalConversationId = `a:personal-${fixture.fixtureId}`;
    const received = recordTeamsConversation(fixture, personalConversationId);

    const response = await postTeamsActivityForTest({
      signal: context.signal,
      activity: teamsMessageActivityForTest(fixture, {
        id: `activity-anonymous-${fixture.fixtureId}`,
        conversation: {
          id: personalConversationId,
          conversationType: "personal",
        },
        from: { id: "", name: "Unknown sender" },
        text: "summarize the open incidents",
        entities: [],
        replyToId: null,
      }),
    });
    expect(response.status).toBe(200);
    const body = teamsBotIngressResponseSchema.parse(await response.json());
    await flushApiTasksForTest();

    if (body.activity.kind !== "message") {
      throw new Error(`Expected a Teams message, got ${body.activity.kind}`);
    }
    expect(body.activity).toMatchObject({
      conversationId: personalConversationId,
      conversationType: "personal",
      text: "summarize the open incidents",
      sender: { id: "", aadObjectId: null },
    });
    expect(body.connectUrl ?? null).toBeNull();
    expect(received).toStrictEqual([
      {
        type: "message",
        text: "Please connect your account to use Okou in this Teams workspace.",
      },
    ]);
    const after = await readMemberState(fixture);
    expect(after.queue.runningTasks).toStrictEqual([]);
    expect(after.queue.concurrency.active).toBe(0);
    expect(after.status).toStrictEqual(before.status);
  });
});

test(
  "teams-bot-compose-owner-001 gives the connected Teams member the running and cancelled receipts for their personal message",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const teams = createPublicTeamsDispatchFixture(context);
    await teams.run(async () => {
      const fixture = await teams.create({ onboarded: true });
      const graphToken = "https://teams-personal-no-app.test/oauth/token";
      mockOptionalEnv("MICROSOFT_TEAMS_GRAPH_TOKEN_URL", graphToken);
      const graphRequests: string[] = [];
      server.use(
        http.post(graphToken, () => {
          return HttpResponse.json({
            access_token: "teams-fixture-graph-token",
            token_type: "Bearer",
            expires_in: 3600,
          });
        }),
        http.get(
          `https://graph.microsoft.com/v1.0/users/${fixture.installation.teamsAadObjectId}/teamwork/installedApps`,
          ({ request }) => {
            graphRequests.push(request.headers.get("authorization") ?? "");
            return HttpResponse.json({ value: [] });
          },
        ),
      );
      const prompt = "Summarize the release discussions";
      await teams.dispatch(fixture, prompt);
      const listed = await readMemberState(fixture.installation);
      expect(listed.queue.runningTasks).toHaveLength(1);
      const [task] = listed.queue.runningTasks;
      if (!task?.runId) {
        throw new Error("Expected the connected member's running Run");
      }
      const runs = createRunsApi(context);
      const execution = await runs.executionInput(task.runId);
      const threadId = execution.platformEnvironment.OKOU_CHAT_THREAD_ID;
      if (!threadId) {
        throw new Error("Expected the connected member's Teams thread");
      }
      expect(execution.prompt).toBe(prompt);
      if (!task.startedAt) {
        throw new Error("Expected the connected member's Run start time");
      }
      expect(fixture.sandboxTokens.has(task.runId)).toBeTruthy();
      expect(graphRequests).toStrictEqual(["Bearer teams-fixture-graph-token"]);
      await runs.requestCancelRun(fixture.actor, task.runId, [200]);
      await flushApiTasksForTest();
      const outcome = await runs.readThreadRunOutcome(
        fixture.actor,
        threadId,
        task.runId,
      );
      const final = await readMemberState(fixture.installation);
      expect(outcome).toMatchObject({
        status: "cancelled",
      });
      expect(final.queue.runningTasks).toStrictEqual([]);
    });
  },
);
