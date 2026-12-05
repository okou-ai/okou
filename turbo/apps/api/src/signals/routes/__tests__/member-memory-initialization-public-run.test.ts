import { randomUUID } from "node:crypto";
import { computeContentHashFromHashes } from "@okouai/api-contracts/contracts/storage-content-hash";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { Webhook } from "svix";
import { expect, test, vi } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { userPreferencesRoutes } from "../user-preferences";
import type { ApiTestUser, ApiTestUserOptions } from "./helpers/api-bdd";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const preferences = setupApp({ context, routes: userPreferencesRoutes })(
  userPreferencesContract,
);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function member(
  options: ApiTestUserOptions,
  fundWorkspace = true,
  configureRunner = true,
) {
  const owner = createPublicRunnerMemory(context, options);
  const { actor, api, bdd } = owner;
  await owner.run(async () => {
    bdd.acceptStorageWrites();
    api.acceptStorageDownloads();
    api.acceptTelemetryIngest();
    if (configureRunner) {
      await api.configureRunnerGroup();
    }
    if (fundWorkspace) {
      await owner.fund(bdd.user({ orgId: actor.orgId, orgRole: "org:admin" }));
    }
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    createFirewallApi(context).seedClerkDirectory(actor);
    await api.ensurePersonalSubscriptionModel(actor, {
      model: "claude-fable-5-1",
    });
    const saved = await accept(
      preferences.update({
        headers: session(actor),
        body: { timezone: "UTC", locale: "en-US" },
      }),
      [200],
    );
    expect(saved.body.memoryInitialized).toBeFalsy();
  });
  return owner;
}

type Owner = Awaited<ReturnType<typeof member>>;

async function readPreferences(actor: ApiTestUser) {
  return (await accept(preferences.get({ headers: session(actor) }), [200]))
    .body;
}

async function emptyMemory(owner: Owner, prompt: string) {
  createFirewallApi(context).seedClerkDirectory(owner.actor);
  const started = await owner.startExecution(prompt);
  expect(started.memory).toMatchObject({
    empty: true,
    versionId: computeContentHashFromHashes(started.memory.storageId, []),
  });
  expect(started.memory.archiveUrl).toBeUndefined();
  await owner.webhooks.requestAgentComplete(
    {
      runId: started.run.runId,
      exitCode: 0,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: "memory-reader-" + started.run.runId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    started.headers,
    [200],
  );
  await flushWaitUntilForTest();
  return {
    storageId: started.memory.storageId,
    versionId: started.memory.versionId,
  };
}

test(
  "member-memory-initialization-003 keeps saved preferences and reuses the initialized empty Memory",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await member({ orgRole: "org:member" });
    const { actor } = owner;
    await owner.run(async () => {
      const first = await accept(
        preferences.initialize({
          headers: session(actor),
          body: { timezone: "Asia/Tokyo", locale: "ja-JP" },
        }),
        [200],
      );
      expect(first.body).toMatchObject({
        timezone: "UTC",
        locale: "en-US",
        memoryInitialized: true,
      });
      const repeated = await accept(
        preferences.initialize({
          headers: session(actor),
          body: { timezone: "Europe/Paris", locale: "fr-FR" },
        }),
        [200],
      );
      expect(repeated.body).toStrictEqual(first.body);
      await expect(readPreferences(actor)).resolves.toMatchObject({
        memoryInitialized: true,
      });
      const initial = await emptyMemory(owner, "Read my new Memory");
      await accept(
        preferences.initialize({
          headers: session(actor),
          body: { locale: "ja-JP" },
        }),
        [200],
      );
      await expect(
        emptyMemory(owner, "Reopen my Memory"),
      ).resolves.toStrictEqual(initial);
    });
  },
);

test(
  "member-memory-initialization-005 creates one empty Memory across repeated onboarding",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await member({ orgRole: "org:admin" });
    await owner.run(async () => {
      const completions = await Promise.all([
        owner.bdd.completeOnboarding(owner.actor),
        owner.bdd.completeOnboarding(owner.actor),
      ]);
      expect(
        completions.map((completion) => {
          return completion.status;
        }),
      ).toStrictEqual([200, 200]);
      await expect(readPreferences(owner.actor)).resolves.toMatchObject({
        memoryInitialized: true,
      });
      const initial = await emptyMemory(owner, "Read my onboarding Memory");
      await owner.bdd.completeOnboarding(owner.actor);
      await expect(
        emptyMemory(owner, "Reopen my onboarding Memory"),
      ).resolves.toStrictEqual(initial);
    });
  },
);

test(
  "member-memory-initialization-007 initializes one Memory through signed membership delivery",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await member({ orgRole: "org:member" });
    const { actor, webhooks } = owner;
    await owner.run(async () => {
      const { verifyWebhook } = await vi.importActual<
        typeof import("@clerk/backend/webhooks")
      >("@clerk/backend/webhooks");
      const secret = "whsec_" + Buffer.from(randomUUID()).toString("base64");
      mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", secret);
      const signer = new Webhook(secret);
      const body = JSON.stringify({
        object: "event",
        type: "organizationMembership.created",
        data: {
          organization: { id: actor.orgId },
          public_user_data: { user_id: actor.userId },
        },
      });
      async function deliverMembership() {
        context.mocks.clerk.verifyWebhook.mockImplementationOnce((request) => {
          if (!(request instanceof Request)) {
            throw new Error("Expected the signed Clerk membership request");
          }
          return verifyWebhook(request, { signingSecret: secret });
        });
        const id = randomUUID();
        const time = nowDate();
        await webhooks.requestClerkWebhook(
          body,
          {
            "svix-id": id,
            "svix-timestamp": String(Math.floor(time.getTime() / 1000)),
            "svix-signature": signer.sign(id, time, body),
          },
          [200],
        );
        await flushWaitUntilForTest();
      }
      await deliverMembership();
      await expect(readPreferences(actor)).resolves.toMatchObject({
        memoryInitialized: true,
      });
      await deliverMembership();
      await expect(readPreferences(actor)).resolves.toMatchObject({
        memoryInitialized: true,
      });
      const initial = await emptyMemory(owner, "Read my workspace Memory");
      await deliverMembership();
      await expect(
        emptyMemory(owner, "Reopen my workspace Memory"),
      ).resolves.toStrictEqual(initial);
    });
  },
);
