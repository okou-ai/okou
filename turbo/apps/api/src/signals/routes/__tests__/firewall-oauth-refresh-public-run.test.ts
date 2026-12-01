import { HttpResponse } from "msw";
import { expect, onTestFinished, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createPublicFirewallConnections } from "./helpers/public-firewall-connections";

const context = testContext();

async function verifyRefreshWinner(lateOutcome: "success" | "invalid_grant") {
  const connections = createPublicFirewallConnections(context);
  onTestFinished(() => {
    return connections.cleanup();
  });
  const { actor, headers } = await connections.run();
  await connections.testOAuth(actor, {
    accessToken: "initial-access",
    refreshToken: "initial-refresh",
    expiresIn: -60,
  });
  const account = await createConnectorBddApi(
    context,
  ).readDefaultBuiltinAccount(actor, "test-oauth");
  const request = {
    authHeaders: {
      Authorization: `Bearer ${secretTemplate("TEST_OAUTH_TOKEN")}`,
    },
    secretConnectorMap: { TEST_OAUTH_TOKEN: "test-oauth" },
    secretConnectorMetadataMap: {
      TEST_OAUTH_TOKEN: {
        sourceType: "connector" as const,
        sourceId: account.id,
      },
    },
  };

  const provider = createFirewallApi(context);
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  let refreshes = 0;
  provider.mockTestOauthTokenRefresh(async () => {
    refreshes += 1;
    if (refreshes === 1) {
      started.resolve(undefined);
      await release.promise;
      return lateOutcome === "success"
        ? provider.oauthTokenResponse({
            accessToken: "late-access",
            refreshToken: "late-refresh",
            expiresIn: 3600,
          })
        : HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
    }
    return provider.oauthTokenResponse({
      accessToken: "current-access",
      refreshToken: "current-refresh",
      expiresIn: 3600,
    });
  });

  const pending = provider.requestFirewallAuth(headers, request, [200]);
  const outcome = await settleIncludingAbort(async () => {
    await Promise.race([
      started.promise,
      pending.then(() => {
        throw new Error("The first refresh did not reach the provider");
      }),
    ]);
    const published = await provider.requestFirewallAuth(
      headers,
      request,
      [200],
    );
    expect(published.body).toMatchObject({
      headers: { Authorization: "Bearer current-access" },
      refreshedConnectors: ["test-oauth"],
    });
    release.resolve(undefined);
    expect((await pending).body).toMatchObject({
      headers: { Authorization: "Bearer current-access" },
      refreshedConnectors: [],
    });
    const next = await provider.requestFirewallAuth(headers, request, [200]);
    expect(refreshes).toBe(2);
    return next.body;
  });
  if (!release.settled()) {
    release.resolve(undefined);
  }
  await Promise.allSettled([pending]);
  if (!outcome.ok) {
    throw outcome.error;
  }
  return outcome.value;
}

test(
  "pf-289 keeps the current Run credential when an earlier OAuth refresh succeeds late",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyRefreshWinner("success")).resolves.toMatchObject({
      headers: { Authorization: "Bearer current-access" },
    });
  },
);

test(
  "pf-290 keeps the current Run credential when an earlier OAuth refresh is rejected late",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyRefreshWinner("invalid_grant")).resolves.toMatchObject({
      headers: { Authorization: "Bearer current-access" },
    });
  },
);
