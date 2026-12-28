import { http, HttpResponse } from "msw";
import { expect, onTestFinished, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createPublicFirewallConnections } from "./helpers/public-firewall-connections";

const context = testContext();
const GOOGLE_OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token";

function settleRetryDelaysImmediately() {
  context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
    options?.signal?.throwIfAborted();
    return Promise.resolve();
  });
}

function oauthFirewallAuthRequest(
  slug: "google-ads" | "gmail" | "mercury",
  accountId: string,
) {
  const secretName = {
    "google-ads": "GOOGLE_ADS_TOKEN",
    gmail: "GMAIL_TOKEN",
    mercury: "MERCURY_TOKEN",
  }[slug];
  return {
    authHeaders: {
      Authorization: `Bearer ${secretTemplate(secretName)}`,
    },
    secretConnectorMap: { [secretName]: slug },
    secretConnectorMetadataMap: {
      [secretName]: {
        sourceType: "connector" as const,
        sourceId: accountId,
      },
    },
  };
}

function mockGoogleRefreshResponses(
  respond: (refreshToken: string | null) => Response,
) {
  let attempts = 0;
  server.use(
    http.post(GOOGLE_OAUTH_TOKEN_URL, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") !== "refresh_token") {
        return HttpResponse.json(
          { error: "unsupported_grant_type" },
          { status: 400 },
        );
      }
      attempts += 1;
      return respond(form.get("refresh_token"));
    }),
  );
  return () => {
    return attempts;
  };
}

function googleTokenResponse(accessToken: string) {
  return HttpResponse.json({
    access_token: accessToken,
    token_type: "Bearer",
    expires_in: 3600,
  });
}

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

async function expiredMercuryConnection() {
  const connections = createPublicFirewallConnections(context);
  onTestFinished(() => {
    return connections.cleanup();
  });
  const { actor, headers } = await connections.run();
  const connectors = createConnectorBddApi(context);
  const firewall = createFirewallApi(context);
  server.use(
    http.post(
      "https://oauth2-sandbox.mercury.com/oauth2/token",
      async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        if (form.get("grant_type") === "authorization_code") {
          return firewall.oauthTokenResponse({
            accessToken: "expired",
            refreshToken: "sandbox-refresh",
            expiresIn: -60,
          });
        }
        expect(form.get("grant_type")).toBe("refresh_token");
        expect(form.get("refresh_token")).toBe("sandbox-refresh");
        return firewall.oauthTokenResponse({
          accessToken: "sandbox-access",
          refreshToken: "rotated",
          expiresIn: 3600,
        });
      },
    ),
    http.get("https://api-sandbox.mercury.com/api/v1/organization", () => {
      return HttpResponse.json({ organization: { id: "sandbox-org" } });
    }),
  );
  await connections.completeOAuth(actor, "mercury");
  const account = await connectors.readDefaultBuiltinAccount(actor, "mercury");
  const request = oauthFirewallAuthRequest("mercury", account.id);
  return { connectors, actor, account, firewall, headers, request };
}

test("keeps expired Mercury credentials on the configured sandbox during refresh", async () => {
  const { firewall, headers, request } = await expiredMercuryConnection();
  const result = await firewall.requestFirewallAuth(headers, request, [200]);
  expect(result.body).toMatchObject({
    headers: { Authorization: "Bearer sandbox-access" },
    refreshedConnectors: ["mercury"],
  });
});

test("keeps a Mercury connection usable after correcting a mistyped sandbox setting", async () => {
  const { connectors, actor, account, firewall, headers, request } =
    await expiredMercuryConnection();
  mockOptionalEnv("MERCURY_OAUTH_ENVIRONMENT", "sandbx");
  const failed = await firewall.requestFirewallAuth(headers, request, [424]);
  expect(failed.body).toMatchObject({
    error: { code: "CONNECTOR_NOT_CONFIGURED" },
  });
  await expect(
    connectors.readBuiltinConnectorAccount(actor, "mercury", account.id),
  ).resolves.toMatchObject({
    connectionStatus: "connected",
    reconnectReason: null,
  });

  mockOptionalEnv("MERCURY_OAUTH_ENVIRONMENT", "sandbox");
  const result = await firewall.requestFirewallAuth(headers, request, [200]);
  expect(result.body).toMatchObject({
    headers: { Authorization: "Bearer sandbox-access" },
  });
});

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

test("a Run refreshes a Gmail grant with its user client after rollout reversal", async () => {
  const connections = createPublicFirewallConnections(context);
  onTestFinished(() => {
    return connections.cleanup();
  });
  const { actor, headers } = await connections.run();
  const connectors = createConnectorBddApi(context);
  mockOptionalEnv("GOOGLE_USER_OAUTH_CLIENT_ID", "user-client");
  mockOptionalEnv("GOOGLE_USER_OAUTH_CLIENT_SECRET", "user-secret");
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  await connections.googleOAuth(actor, "gmail", {
    accessToken: "expired-gmail-access",
    refreshToken: "user-refresh",
    expiresIn: -60,
  });
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
  });
  const account = await connectors.readDefaultBuiltinAccount(actor, "gmail");
  server.use(
    http.post(GOOGLE_OAUTH_TOKEN_URL, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (
        form.get("refresh_token") !== "user-refresh" ||
        form.get("client_id") !== "user-client" ||
        form.get("client_secret") !== "user-secret"
      ) {
        return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
      }
      return googleTokenResponse("user-refreshed-access");
    }),
  );
  const response = await createFirewallApi(context).requestFirewallAuth(
    headers,
    oauthFirewallAuthRequest("gmail", account.id),
    [200],
  );
  expect(response.body).toMatchObject({
    headers: { Authorization: "Bearer user-refreshed-access" },
    refreshedConnectors: ["gmail"],
  });
});

test(
  "retries transient HTTP 5xx and fetch network failures across Google OAuth connectors",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const connections = createPublicFirewallConnections(context);
    onTestFinished(() => {
      return connections.cleanup();
    });
    const { actor, headers } = await connections.run();
    await connections.googleOAuth(actor, "google-ads", {
      accessToken: "expired-ads-access",
      refreshToken: "ads-refresh",
      expiresIn: -60,
    });
    await connections.googleOAuth(actor, "gmail", {
      accessToken: "expired-gmail-access",
      refreshToken: "gmail-refresh",
      expiresIn: -60,
    });
    const connectorsApi = createConnectorBddApi(context);
    const [adsAccount, gmailAccount] = await Promise.all([
      connectorsApi.readDefaultBuiltinAccount(actor, "google-ads"),
      connectorsApi.readDefaultBuiltinAccount(actor, "gmail"),
    ]);

    settleRetryDelaysImmediately();

    let adsAttempts = 0;
    let gmailAttempts = 0;
    const getTotalAttempts = mockGoogleRefreshResponses((refreshToken) => {
      if (refreshToken === "ads-refresh") {
        adsAttempts += 1;
        return adsAttempts === 1
          ? HttpResponse.json(
              { error: "temporarily_unavailable" },
              { status: 503 },
            )
          : googleTokenResponse("ads-recovered-access");
      }
      if (refreshToken === "gmail-refresh") {
        gmailAttempts += 1;
        if (gmailAttempts === 1) {
          return HttpResponse.error();
        }
        if (gmailAttempts === 2) {
          return HttpResponse.json({ error: "server_error" }, { status: 500 });
        }
        return googleTokenResponse("gmail-recovered-access");
      }
      return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
    });

    const firewall = createFirewallApi(context);
    const adsResponse = await firewall.requestFirewallAuth(
      headers,
      oauthFirewallAuthRequest("google-ads", adsAccount.id),
      [200],
    );
    expect(adsResponse.body).toMatchObject({
      headers: { Authorization: "Bearer ads-recovered-access" },
      refreshedConnectors: ["google-ads"],
    });

    const gmailResponse = await firewall.requestFirewallAuth(
      headers,
      oauthFirewallAuthRequest("gmail", gmailAccount.id),
      [200],
    );
    expect(gmailResponse.body).toMatchObject({
      headers: { Authorization: "Bearer gmail-recovered-access" },
      refreshedConnectors: ["gmail"],
    });
    expect(adsAttempts).toBe(2);
    expect(gmailAttempts).toBe(3);
    expect(getTotalAttempts()).toBe(5);
  },
);

test(
  "exhausts bounded Google Ads refresh retries without marking credentials reconnect-required",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const connections = createPublicFirewallConnections(context);
    onTestFinished(() => {
      return connections.cleanup();
    });
    const { actor, headers } = await connections.run();
    await connections.googleOAuth(actor, "google-ads", {
      accessToken: "expired-ads-access",
      refreshToken: "ads-outage-refresh",
      expiresIn: -60,
    });
    const connectorsApi = createConnectorBddApi(context);
    const account = await connectorsApi.readDefaultBuiltinAccount(
      actor,
      "google-ads",
    );
    const request = oauthFirewallAuthRequest("google-ads", account.id);

    settleRetryDelaysImmediately();

    let unavailable = true;
    const getAttempts = mockGoogleRefreshResponses((refreshToken) => {
      expect(refreshToken).toBe("ads-outage-refresh");
      return unavailable
        ? HttpResponse.json(
            { error: "temporarily_unavailable" },
            { status: 503 },
          )
        : googleTokenResponse("ads-after-outage");
    });

    const firewall = createFirewallApi(context);
    const exhausted = await firewall.requestFirewallAuth(
      headers,
      request,
      [502],
    );
    expect(exhausted.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "upstream_provider",
        connectors: ["google-ads"],
      },
    });
    expect(getAttempts()).toBe(3);
    await expect(
      connectorsApi.readBuiltinConnectorAccount(
        actor,
        "google-ads",
        account.id,
      ),
    ).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });

    unavailable = false;
    const recovered = await firewall.requestFirewallAuth(
      headers,
      request,
      [200],
    );
    expect(recovered.body).toMatchObject({
      headers: { Authorization: "Bearer ads-after-outage" },
      refreshedConnectors: ["google-ads"],
    });
    expect(getAttempts()).toBe(4);
  },
);

test(
  "stops Google Ads refresh without exhausting retries on 429, invalid_grant, or malformed output",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const connections = createPublicFirewallConnections(context);
    onTestFinished(() => {
      return connections.cleanup();
    });
    const { actor, headers } = await connections.run();
    await connections.googleOAuth(actor, "google-ads", {
      accessToken: "expired-ads-access",
      refreshToken: "ads-nonretry-refresh",
      expiresIn: -60,
    });
    const connectorsApi = createConnectorBddApi(context);
    const account = await connectorsApi.readDefaultBuiltinAccount(
      actor,
      "google-ads",
    );
    const request = oauthFirewallAuthRequest("google-ads", account.id);
    const firewall = createFirewallApi(context);

    settleRetryDelaysImmediately();

    let phase: "rate-limit" | "transient-then-invalid-grant" | "malformed" =
      "rate-limit";
    let phaseAttempts = 0;
    const getTotalAttempts = mockGoogleRefreshResponses(() => {
      phaseAttempts += 1;
      if (phase === "rate-limit") {
        return HttpResponse.json(
          { error: "temporarily_unavailable" },
          { status: 429 },
        );
      }
      if (phase === "transient-then-invalid-grant") {
        return phaseAttempts === 1
          ? HttpResponse.json({ error: "server_error" }, { status: 503 })
          : HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
      }
      return HttpResponse.json({});
    });

    const rateLimited = await firewall.requestFirewallAuth(
      headers,
      request,
      [502],
    );
    expect(rateLimited.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "upstream_provider",
        connectors: ["google-ads"],
      },
    });
    expect(phaseAttempts).toBe(1);
    await expect(
      connectorsApi.readBuiltinConnectorAccount(
        actor,
        "google-ads",
        account.id,
      ),
    ).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });

    phase = "transient-then-invalid-grant";
    phaseAttempts = 0;
    const revoked = await firewall.requestFirewallAuth(headers, request, [502]);
    expect(revoked.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
        connectors: ["google-ads"],
      },
    });
    expect(phaseAttempts).toBe(2);
    await expect(
      connectorsApi.readBuiltinConnectorAccount(
        actor,
        "google-ads",
        account.id,
      ),
    ).resolves.toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });

    phase = "malformed";
    phaseAttempts = 0;
    const malformed = await firewall.requestFirewallAuth(
      headers,
      request,
      [502],
    );
    expect(malformed.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        connectors: ["google-ads"],
      },
    });
    expect(phaseAttempts).toBe(1);
    expect(getTotalAttempts()).toBe(4);
  },
);

test(
  "stops retrying Google Ads refresh when a timeout interrupts backoff without marking credentials reconnect-required",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const connections = createPublicFirewallConnections(context);
    onTestFinished(() => {
      return connections.cleanup();
    });
    const { actor, headers } = await connections.run();
    await connections.googleOAuth(actor, "google-ads", {
      accessToken: "expired-ads-access",
      refreshToken: "ads-timeout-refresh",
      expiresIn: -60,
    });
    const connectorsApi = createConnectorBddApi(context);
    const account = await connectorsApi.readDefaultBuiltinAccount(
      actor,
      "google-ads",
    );
    const request = oauthFirewallAuthRequest("google-ads", account.id);
    const getAttempts = mockGoogleRefreshResponses(() => {
      return HttpResponse.json({ error: "server_error" }, { status: 503 });
    });

    context.mocks.signalTimers.delay.mockRejectedValue(
      new DOMException("Timed out", "TimeoutError"),
    );
    const firewall = createFirewallApi(context);
    const timedOut = await firewall.requestFirewallAuth(
      headers,
      request,
      [502],
    );
    expect(timedOut.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "upstream_provider",
        connectors: ["google-ads"],
      },
    });
    expect(getAttempts()).toBe(1);
    await expect(
      connectorsApi.readBuiltinConnectorAccount(
        actor,
        "google-ads",
        account.id,
      ),
    ).resolves.toMatchObject({
      connectionStatus: "connected",
      reconnectReason: null,
    });
  },
);
