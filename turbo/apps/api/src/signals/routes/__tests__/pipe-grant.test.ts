import { createHmac, hkdfSync } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { computerUseRoutes } from "../computer-use";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { createRouteMocks } from "./helpers/route-test";

const PIPE_GRANT_TTL_SECONDS = 3 * 60 * 60;

function orgActor(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  return {
    userId: actor.userId,
    orgId: actor.orgId,
    orgRole: actor.orgRole,
  };
}

describe("Desktop Shell pipe relay grant route", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chatFixture = createChatEventsFixture(context);
  const webhooks = createWebhookCallbackApi(context);
  const authOrg = createAuthOrgBddApi(context);

  it("mints an HKDF-signed 3-hour pipe grant for an authorized agent Run and rejects non-agent or missing-capability callers", async () => {
    const member = bdd.user();
    let restoreExternal = captureConnectorExternalState(context);
    let acceptedTime = now();
    const activeRuns = new Map<string, string>();

    onTestFinished(async () => {
      const previous = captureConnectorExternalState(context);
      restoreExternal();
      const errors: unknown[] = [];
      const cleaned = await settleIncludingAbort(() => {
        return withMockNowForTest(acceptedTime, async () => {
          for (const [runId, sandboxToken] of activeRuns) {
            const cancelled = await settleIncludingAbort(async () => {
              const cancelResponse = await runs.requestCancelRun(
                member,
                runId,
                [200, 400],
              );
              if (cancelResponse.status === 200) {
                await webhooks.requestAgentComplete(
                  { runId, exitCode: 1, error: "Run cancelled" },
                  { authorization: `Bearer ${sandboxToken}` },
                  [200],
                );
              }
            });
            if (!cancelled.ok) {
              errors.push(cancelled.error);
            }
          }
          activeRuns.clear();
        });
      });
      previous();
      if (!cleaned.ok) {
        errors.push(cleaned.error);
      }
      if (errors.length === 1) {
        throw errors[0];
      }
      if (errors.length > 1) {
        throw new AggregateError(errors, "Pipe grant test cleanup failed");
      }
    });

    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: member.orgId
        ? [
            {
              role: member.orgRole ?? "org:admin",
              organization: { id: member.orgId },
            },
          ]
        : [],
    });
    chatFixture.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-pipe-grant-key");

    await Promise.all([
      runs.configureRunnerGroup({ maxConcurrent: 4 }),
      deliverOrganizationCreated(context, member),
    ]);
    restoreExternal = captureConnectorExternalState(context);

    const client = setupApp({ context, routes: computerUseRoutes })(
      desktopShellContract,
    );

    // 1. Unauthenticated caller -> 401
    await accept(client.createPipe({ headers: {}, body: {} }), [401]);

    // 2. Human Clerk session -> 403 (accept: ["agent"])
    const memberIdentity = orgActor(member);
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      client.createPipe({
        headers: { authorization: "Bearer clerk-session" },
        body: {},
      }),
      [403],
    );

    // 3. CLI PAT token -> 403 (accept: ["agent"])
    const cliToken = await authOrg.createCliToken(member, (fn) => {
      return fn();
    });
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${cliToken.token}` },
        body: {},
      }),
      [403],
    );

    // 4. Agent Run without computer-use:shell:write capability -> 403
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: false,
    });
    const unprivilegedLaunch = await chatFixture.sendChatRun(member, {
      prompt: "No computer selected",
      model: null,
      computerUseHostId: null,
    });
    const unprivilegedExec = await runs.executionInput(
      unprivilegedLaunch.runId,
    );
    activeRuns.set(unprivilegedLaunch.runId, unprivilegedExec.sandboxToken);
    const unprivilegedOkouToken =
      unprivilegedExec.platformEnvironment.OKOU_TOKEN;
    if (!unprivilegedOkouToken) {
      throw new Error("Expected unprivileged execution OKOU_TOKEN");
    }
    const missingCapability = await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${unprivilegedOkouToken}` },
        body: {},
      }),
      [403],
    );
    expect(missingCapability.body.error.code).toBe("FORBIDDEN");
    expect(missingCapability.body.error.message).toBe(
      "Missing required capability: computer-use:shell:write",
    );
    // Runner sandbox callback token (not agent OKOU_TOKEN) -> 403
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
        body: {},
      }),
      [403],
    );

    await runs.requestCancelRun(member, unprivilegedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: unprivilegedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(unprivilegedLaunch.runId);

    // 5. Authorized agent Run with RemoteDevices (grants computer-use:shell:write) -> 200
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    const authorizedLaunch = await chatFixture.sendChatRun(member, {
      prompt: "Forward a Desktop port",
      model: null,
      computerUseHostId: null,
    });
    const authorizedExec = await runs.executionInput(authorizedLaunch.runId);
    activeRuns.set(authorizedLaunch.runId, authorizedExec.sandboxToken);
    // Even on an authorized Run, the Runner sandbox callback token is rejected.
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${authorizedExec.sandboxToken}` },
        body: {},
      }),
      [403],
    );
    const authorizedToken = authorizedExec.platformEnvironment.OKOU_TOKEN;
    if (!authorizedToken) {
      throw new Error("Expected authorized execution OKOU_TOKEN");
    }

    const grantTimeMs = now();
    acceptedTime = grantTimeMs;
    const request = {
      headers: { authorization: `Bearer ${authorizedToken}` },
      body: {},
    };
    const first = await withMockNowForTest(grantTimeMs, () => {
      return accept(client.createPipe(request), [200]);
    });
    const second = await accept(client.createPipe(request), [200]);

    expect(first.headers.get("cache-control")).toBe("private, no-store");
    expect(first.body.pipeId).toMatch(/^[A-Za-z0-9_-]{43}$/u);
    expect(second.body.pipeId).not.toBe(first.body.pipeId);
    expect(first.body.sub).toBe(
      `${memberIdentity.orgId}:${memberIdentity.userId}`,
    );
    expect(first.body.exp).toBe(
      Math.floor(grantTimeMs / 1000) + PIPE_GRANT_TTL_SECONDS,
    );

    const expectedKey = Buffer.from(
      hkdfSync(
        "sha256",
        Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"),
        "",
        "okou-pipe-signing-v1",
        32,
      ),
    );
    const expectedSig = createHmac("sha256", expectedKey)
      .update(`v2:${first.body.pipeId}:${first.body.sub}:${first.body.exp}`)
      .digest("base64url");
    expect(first.body.sig).toBe(expectedSig);
  });
});
