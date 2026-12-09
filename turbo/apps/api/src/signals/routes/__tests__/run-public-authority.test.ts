import { orgLogoContract } from "@okouai/api-contracts/contracts/org-logo";
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { runWssContract } from "@okouai/api-contracts/contracts/run-wss";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { orgLogoRoutes } from "../org-logo";
import { orgMembersRoutes } from "../org-members";
import { orgReadRoutes } from "../org-read";
import { runsRoutes } from "../runs";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthDeviceApiActions } from "./helpers/api-bdd-auth-device";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const bdd = createBddApi(context);
const auth = createAuthDeviceApiActions(context);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function finish(execution: RunnerExecutionInput, cancelled = false) {
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: cancelled ? 137 : 0,
      ...(cancelled
        ? { error: "Run cancelled" }
        : {
            completion: {
              cliAgentType: execution.cliAgentType,
              cliAgentSessionId: `authority-${execution.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          }),
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

test(
  "org-team.bdd-012 allows a Run to read its organization while keeping member reads and writes session-only",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Read current workspace information",
    });
    const execution = await owner.executionInput(run.runId);
    const headers = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const app = setupApp({
      context,
      routes: [...orgReadRoutes, ...orgMembersRoutes, ...orgLogoRoutes],
    });
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: owner.actor.orgId,
      name: "Runner test workspace",
      createdBy: owner.actor.userId,
    });
    const org = app(orgContract);
    const status = await accept(org.get({ headers }), [200]);
    expect(status.body).toMatchObject({ id: owner.actor.orgId, role: "admin" });
    const denied = [
      await accept(
        app(orgMembersContract).members({ headers, query: {} }),
        [403],
      ),
      await accept(
        org.update({ headers, body: { name: "Renamed workspace" } }),
        [403],
      ),
      await accept(
        app(orgLogoContract).post({ headers, body: new FormData() }),
        [403],
      ),
    ];
    for (const response of denied) {
      expect(response.body).toStrictEqual({
        error: {
          code: "FORBIDDEN",
          message: "This endpoint is not available for sandbox tokens",
        },
      });
    }
    await runs.requestCancelRun(owner.actor, run.runId, [200]);
    await finish(execution, true);
    expect(
      (await runs.readThreadRunOutcome(owner.actor, run.threadId, run.runId))
        .status,
    ).toBe("cancelled");
  },
);

test(
  "cli-auth.bdd-004 cannot approve a pending CLI device with a PAT or a Run token",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const pat = await runs.createCliToken(owner.actor);
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Inspect the CLI account connection",
    });
    const execution = await owner.executionInput(run.runId);
    const waiting = await auth.startCliDevice();
    const body = { device_code: waiting.device_code };
    const patDenied = await auth.requestCliApprovalWithBearer(
      pat.token,
      body,
      [403],
    );
    expect(patDenied.body).toMatchObject({ error: { code: "FORBIDDEN" } });
    const sandboxDenied = await auth.requestCliApprovalWithBearer(
      okouTokenFromExecution(execution),
      body,
      [403],
    );
    expect(sandboxDenied.body).toStrictEqual({
      error: {
        code: "FORBIDDEN",
        message: "This endpoint is not available for sandbox tokens",
      },
    });
    const polled = await auth.requestCliToken(waiting.device_code, [202]);
    expect(polled.body).toMatchObject({ error: "authorization_pending" });
    await finish(execution);
  },
);

test(
  "runners-direct-dispatch-002 gives only the Run owner a short-lived ticket from the assigned Runner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const hostname = "wss-fixture.okou.app";
    const assigned = await publicChatActor(context, {
      stripeTransport: "http",
      runner: { hostname },
    });
    const run = await assigned.sendChatRun(assigned.actor, {
      prompt: "Inspect the live Runner",
    });
    const execution = await assigned.executionInput(run.runId);
    const envelope = runs.dispatchedRun(run.runId);
    const peer = bdd.user({
      orgId: assigned.actor.orgId ?? undefined,
      orgRole: "org:member",
    });
    const ticket = "t".repeat(43);
    const expiresAt = new Date(now() + 30_000).toISOString();
    const runnerRequests: {
      authorization: string | null;
      generation: string | null;
    }[] = [];
    const runnerPath = `/runners/${envelope.runnerId}`;
    server.use(
      http.post(
        `https://${hostname}${runnerPath}/control/runs/${run.runId}/wss-ticket`,
        ({ request }) => {
          runnerRequests.push({
            authorization: request.headers.get("authorization"),
            generation: request.headers.get(
              "x-okou-runner-heartbeat-generation",
            ),
          });
          return HttpResponse.json({ ticket, expiresAt });
        },
      ),
    );
    const client = setupApp({ context, routes: runsRoutes })(runWssContract);
    await accept(
      client.bootstrap({ headers: session(peer), params: { id: run.runId } }),
      [404],
    );
    expect(runnerRequests).toStrictEqual([]);
    const grant = await accept(
      client.bootstrap({
        headers: session(assigned.actor),
        params: { id: run.runId },
      }),
      [200],
    );
    expect(grant.body).toStrictEqual({
      ticket,
      expiresAt,
      wssUrl: `wss://${hostname}${runnerPath}/sandbox/runs/${run.runId}`,
    });
    expect(grant.headers.get("cache-control")).toBe("no-store");
    expect(runnerRequests).toStrictEqual([
      {
        authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
        generation: String(envelope.heartbeatGeneration),
      },
    ]);
    await finish(execution);
  },
);

test(
  "connector-required-entries-001 captures the exact account connected for the Run's OpenAI tool",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const account = await createConnectorBddApi(context).connectManualGrant(
      owner.actor,
      "openai",
      "api-token",
      { apiKey: "test-openai-captured-account" },
    );
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Read available OpenAI resources",
    });
    const execution = await owner.executionInput(run.runId);
    expect(execution.cliAgentType).toBe("claude-code");
    expect(execution.secretConnectorMetadataMap?.OPENAI_TOKEN).toMatchObject({
      sourceType: "connector",
      sourceId: account.id,
    });
    await finish(execution);
  },
);
