import { randomUUID } from "node:crypto";
import { personalModelProviderAccountsByIdContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { cronProcessSubscriptionUsageQueriesRoutes } from "../cron-process-subscription-usage-queries";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  createCodexExpiryFixture,
  credentials,
  headers,
} from "./helpers/codex-reset-credit-expiry";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import {
  mockSubscriptionProbeWorker,
  runSubscriptionUsageProbeCron,
} from "./helpers/subscription-probe-worker";

const context = testContext();
const codexOwner = createCodexExpiryFixture(context);

/** Probe worker reports each account's usage snapshot by accountId. */
function mockCodexProbeByAccount(
  byAccount: Record<string, Record<string, unknown>>,
) {
  return mockSubscriptionProbeWorker({
    onUsage(body) {
      const accountId =
        typeof body.accountId === "string" ? body.accountId : "";
      return HttpResponse.json({
        status: "ok",
        snapshot: byAccount[accountId] ?? { subscriptionUsage: null },
      });
    },
  });
}

/** An owner connects one Codex subscription, then adds a second account through device sign-in. */
async function twoCodexAccounts() {
  const first = credentials(randomUUID());
  const secondAccountId = `codex-${randomUUID()}`;
  const owner = await codexOwner({ auth: first });
  mockCodexDeviceAuthProvider({ accountId: secondAccountId });
  const device = createAuthDeviceApiActions(context);
  const actor = {
    userId: owner.userId,
    orgId: owner.orgId,
    orgRole: "org:admin" as const,
    email: "codex-owner@example.com",
  };
  const started = await device.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected Codex sign-in to start");
  }
  const completed = await device.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected the second Codex account to connect");
  }
  return {
    owner,
    firstAccountId: first.accountId,
    secondAccountId,
    firstId: owner.id,
    secondId: completed.body.provider.id,
  };
}

describe("personal subscription live credits", () => {
  it("subscription-credit-balances-003 keeps reset credits and quota for unlimited credit accounts", async () => {
    const probeCronApp = await setupApp({
      context,
      routes: cronProcessSubscriptionUsageQueriesRoutes,
      isolatePg: true,
    });
    const { owner, firstAccountId, secondAccountId } = await twoCodexAccounts();
    const unlimited = {
      subscriptionCredits: { unlimited: true, balance: null },
      subscriptionResetCredits: 2,
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 25,
          remainingPercent: 75,
          resetAt: null,
          windowSeconds: 18_000,
        },
        weekly: null,
      },
    };
    mockCodexProbeByAccount({
      [firstAccountId]: unlimited,
      [secondAccountId]: unlimited,
    });

    await owner.list();
    await runSubscriptionUsageProbeCron(probeCronApp);
    const providers = await owner.list();

    const codex = providers.filter((provider) => {
      return provider.type === "codex-oauth-token";
    });
    expect(codex).toHaveLength(2);
    for (const provider of codex) {
      expect(provider.subscriptionCredits).toStrictEqual({
        balance: null,
        unlimited: true,
      });
      expect(provider.subscriptionResetCredits).toBe(2);
      expect(provider.subscriptionUsage?.fiveHour?.remainingPercent).toBe(75);
    }
  });

  it("subscription-credit-balances-001 lists each account's own live credits before and after activation", async () => {
    const probeCronApp = await setupApp({
      context,
      routes: cronProcessSubscriptionUsageQueriesRoutes,
      isolatePg: true,
    });
    const { owner, firstAccountId, secondAccountId, firstId, secondId } =
      await twoCodexAccounts();
    mockCodexProbeByAccount({
      [firstAccountId]: {
        subscriptionCredits: { unlimited: false, balance: 1250.5 },
      },
      [secondAccountId]: {
        subscriptionCredits: { unlimited: false, balance: 0 },
      },
    });
    const creditsById = (
      providers: Awaited<ReturnType<typeof owner.list>>,
    ): Record<string, unknown> => {
      return Object.fromEntries(
        providers.map((provider) => {
          return [provider.id, provider.subscriptionCredits];
        }),
      );
    };

    await owner.list();
    await runSubscriptionUsageProbeCron(probeCronApp);
    const before = await owner.list();
    expect(creditsById(before)).toMatchObject({
      [firstId]: { balance: 1250.5, unlimited: false },
      [secondId]: { balance: 0, unlimited: false },
    });

    owner.session();
    await accept(
      setupApp({ context, routes: meModelProviderAccountRoutes })(
        personalModelProviderAccountsByIdContract,
      ).activate({ headers, params: { id: secondId }, body: {} }),
      [200],
    );
    const after = await owner.list();

    expect(after[0]).toMatchObject({
      id: secondId,
      isActive: true,
      subscriptionCredits: { balance: 0, unlimited: false },
    });
    expect(creditsById(after)).toMatchObject({
      [firstId]: { balance: 1250.5, unlimited: false },
      [secondId]: { balance: 0, unlimited: false },
    });
  });
});
