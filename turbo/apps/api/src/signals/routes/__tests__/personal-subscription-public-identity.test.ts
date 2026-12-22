import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { randomUUID } from "node:crypto";
import { HttpResponse, http } from "msw";
import { Webhook } from "svix";
import { expect, test, vi } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { meThirdPartySubscriptionsListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const firewall = createFirewallApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const devices = createAuthDeviceApiActions(context);
const app = setupApp({
  context,
  routes: [
    ...meModelProviderAccountRoutes,
    ...meModelProvidersDeleteRoutes,
    ...meThirdPartySubscriptionsListRoutes,
    ...meModelProvidersUpsertRoutes,
  ],
});
const accounts = app(personalModelProviderAccountsByIdContract);
const claudeType = "claude-code-oauth-token";
const claudeModel = "claude-fable-5-1";
const codexModel = "gpt-6-astra";
const initialEmail = "claude.user@example.com";
const initialToken = "bdd-personal-claude-token";
const alternateToken = "synthetic-secondary-claude-subscription";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function authorize(
  input: RunnerExecutionInput,
  mapping = input,
  status: 200 | 424 = 200,
) {
  const authHeaders: Record<string, string> =
    input.cliAgentType === "codex"
      ? {
          Authorization: `Bearer ${secretTemplate("CHATGPT_ACCESS_TOKEN")}`,
          "ChatGPT-Account-ID": secretTemplate("CHATGPT_ACCOUNT_ID"),
        }
      : {
          Authorization: `Bearer ${secretTemplate("CLAUDE_CODE_OAUTH_TOKEN")}`,
        };
  return firewall.requestFirewallAuth(
    { authorization: `Bearer ${input.firewallToken}` },
    {
      authHeaders,
      secretConnectorMap: mapping.secretConnectorMap ?? undefined,
      secretConnectorMetadataMap:
        mapping.secretConnectorMetadataMap ?? undefined,
    },
    [status],
  );
}

async function end(actor: ApiTestUser, input: RunnerExecutionInput) {
  await runs.requestCancelRun(actor, input.runId, [200]);
  await callbacks.requestAgentComplete(
    { runId: input.runId, exitCode: 137, error: "Run cancelled" },
    { authorization: `Bearer ${input.sandboxToken}` },
    [200],
  );
  await flushApiTasksForTest();
}

async function original(model = claudeModel) {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  async function launch(prompt: string) {
    const sent = await owner.sendChatRun(owner.actor, { model, prompt });
    return owner.executionInput(sent.runId);
  }
  async function list() {
    const result = await accept(
      app(thirdPartySubscriptionsMainContract).list({
        headers: session(owner.actor),
      }),
      [200],
    );
    return result.body.subscriptions.filter((account) => {
      return account.type === claudeType;
    });
  }
  return { owner, actor: owner.actor, launch, list };
}

async function replaceClaude(actor: ApiTestUser) {
  mockClaudeCodeTokenEndpoint({
    accountEmail: "claude-alternate@example.test",
  });
  const response = await accept(
    app(personalModelProvidersMainContract).upsert({
      headers: session(actor),
      body: { type: claudeType, secret: alternateToken },
    }),
    [200, 201],
  );
  return response.body.provider.id;
}

async function signInSameClaude(actor: ApiTestUser) {
  mockClaudeCodeTokenEndpoint({ accountEmail: initialEmail });
  const started = await devices.requestClaudeCodeStart(
    actor,
    "personal",
    [200],
  );
  if (started.status !== 200) {
    throw new Error("Expected Claude Code authorization to start");
  }
  const result = await devices.requestClaudeCodeComplete(
    actor,
    started.body.sessionToken,
    "synthetic-authorization-code",
    [200],
  );
  if (
    result.status !== 200 ||
    !("status" in result.body) ||
    result.body.status !== "complete"
  ) {
    throw new Error("Expected Claude Code authorization to complete");
  }
  return result.body.provider.id;
}

async function signInCodex(actor: ApiTestUser, accountId: string) {
  mockCodexDeviceAuthProvider({ accountId });
  const started = await devices.requestCodexStart(actor, "personal", [200]);
  if (started.status !== 200) {
    throw new Error("Expected a Codex device sign-in");
  }
  const result = await devices.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (
    result.status !== 200 ||
    !("status" in result.body) ||
    result.body.status !== "complete"
  ) {
    throw new Error("Expected the Codex device sign-in to complete");
  }
  return result.body.provider.id;
}

test(
  "personal-subscription-run-identity-013 declines reactivation of a retained account and preserves the original Run credential",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await original();
    const input = await scene.launch("Use the existing Claude subscription");
    const prior = (await scene.list())[0];
    if (!prior) {
      throw new Error(
        "Expected the original account from the subscription list",
      );
    }
    const replacement = await replaceClaude(scene.actor);
    const rejected = await accept(
      accounts.activate({
        headers: session(scene.actor),
        params: { id: prior.id },
        body: {},
      }),
      [404],
    );
    expect(rejected.body.error.code).toBe("NOT_FOUND");
    await expect(scene.list()).resolves.toMatchObject([
      { id: replacement, isActive: true },
    ]);
    expect((await authorize(input)).body).toMatchObject({
      headers: { Authorization: `Bearer ${initialToken}` },
    });
    await end(scene.actor, input);
  },
);

test(
  "personal-subscription-run-identity-015 reuses the bound Claude account when the same identity reconnects",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await original();
    const input = await scene.launch(
      "Keep this Claude Run open during reconnection",
    );
    const prior = (await scene.list())[0];
    if (!prior) {
      throw new Error("Expected a user-visible Claude subscription account");
    }
    await expect(signInSameClaude(scene.actor)).resolves.toBe(prior.id);
    await accept(
      accounts.delete({
        headers: session(scene.actor),
        params: { id: prior.id },
      }),
      [204],
    );
    await expect(signInSameClaude(scene.actor)).resolves.toBe(prior.id);
    const resolved = await authorize(input);
    expect(resolved.body).toMatchObject({
      headers: { Authorization: "Bearer claude-code-access-token" },
    });
    await end(scene.actor, input);
    await expect(scene.list()).resolves.toMatchObject([{ id: prior.id }]);
  },
);

test(
  "personal-subscription-run-identity-020 binds the replacement Claude Run to its own credential",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await original();
    const first = await scene.launch("Continue the first report");
    await accept(
      app(personalModelProvidersByTypeContract).delete({
        headers: session(scene.actor),
        params: { type: claudeType },
      }),
      [204],
    );
    await expect(scene.list()).resolves.toStrictEqual([]);
    const originalCredential = await authorize(first);
    expect(originalCredential.body).toMatchObject({
      headers: { Authorization: `Bearer ${initialToken}` },
    });

    await replaceClaude(scene.actor);
    const second = await scene.launch("Write the replacement report");
    expect((await authorize(second)).body).toMatchObject({
      headers: { Authorization: `Bearer ${alternateToken}` },
    });
    await expect(authorize(first)).resolves.toMatchObject({
      body: originalCredential.body,
    });
    expect((await authorize(second, first, 424)).body).toMatchObject({
      error: { code: "CONNECTOR_NOT_CONFIGURED" },
    });
    await end(scene.actor, first);
    await end(scene.actor, second);
  },
);

test(
  "personal-subscription-run-identity-019 revokes a retained Codex account after verified workspace departure",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await original(codexModel);
    const accountId = await signInCodex(scene.actor, "departing-subscription");
    const input = await scene.launch(
      "Continue with the departing member's subscription",
    );
    await accept(
      accounts.delete({
        headers: session(scene.actor),
        params: { id: accountId },
      }),
      [204],
    );
    server.use(
      http.get("https://api.stripe.com/v1/subscriptions", () => {
        return HttpResponse.json({
          object: "list",
          has_more: false,
          data: [],
          url: "/v1/subscriptions",
        });
      }),
    );

    const { verifyWebhook } = await vi.importActual<
      typeof import("@clerk/backend/webhooks")
    >("@clerk/backend/webhooks");
    const secret = "whsec_" + Buffer.from(randomUUID()).toString("base64");
    mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", secret);
    context.mocks.clerk.verifyWebhook.mockImplementationOnce((request) => {
      if (!(request instanceof Request)) {
        throw new Error("Expected the provider's HTTP request");
      }
      return verifyWebhook(request, { signingSecret: secret });
    });
    const webhookId = randomUUID();
    const deliveredAt = nowDate();
    const body = JSON.stringify({
      object: "event",
      type: "organizationMembership.deleted",
      data: {
        organization: { id: scene.actor.orgId },
        public_user_data: { user_id: scene.actor.userId },
      },
    });
    const answer = await callbacks.requestClerkWebhook(
      body,
      {
        "svix-id": webhookId,
        "svix-timestamp": String(Math.floor(deliveredAt.getTime() / 1000)),
        "svix-signature": new Webhook(secret).sign(
          webhookId,
          deliveredAt,
          body,
        ),
      },
      [200],
    );
    expect(answer.status).toBe(200);
    await flushApiTasksForTest();
    const denied = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${input.firewallToken}` },
      {
        authHeaders: {
          Authorization: `Bearer ${secretTemplate("CHATGPT_ACCESS_TOKEN")}`,
          "ChatGPT-Account-ID": secretTemplate("CHATGPT_ACCOUNT_ID"),
        },
        secretConnectorMap: input.secretConnectorMap ?? undefined,
        secretConnectorMetadataMap:
          input.secretConnectorMetadataMap ?? undefined,
      },
      [400, 401, 403, 424],
    );
    expect(denied.body).toHaveProperty("error");
  },
);
