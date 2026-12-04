import { GetObjectCommand } from "@aws-sdk/client-s3";
import { createHash, randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import {
  cronConnectorCatalogContract,
  cronVercelInstallationBackfillContract,
} from "@okouai/api-contracts/contracts/cron";
import { http, HttpResponse } from "msw";
import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  connectorCatalogArtifactSchema,
  type ConnectorCatalogArtifact,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG_ARTIFACT } from "../../../test-fixtures/connector-catalog-artifact";
import baselineSkillBundle from "../../../test-fixtures/connector-skill-bundle.json";
import { builtinConnectorsRoutes } from "../connectors";
import { cronConnectorCatalogRoutes } from "../cron-connector-catalog";
import { cronVercelInstallationBackfillRoutes } from "../cron-vercel-installation-backfill";
import { createBddApi } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const mocks = createRouteMocks(context);

function catalog(version: string, label: string) {
  const artifact = connectorCatalogArtifactSchema.parse(
    structuredClone(API_TEST_CONNECTOR_CATALOG_ARTIFACT),
  );
  artifact.catalogVersion = version;
  const openai = artifact.connectors.find((connector) => {
    return connector.slug === "openai";
  });
  if (!openai) {
    throw new Error("Missing fixed openai connector");
  }
  openai.label = label;
  return artifact;
}

function serve(artifact: ConnectorCatalogArtifact) {
  const raw = Buffer.from(JSON.stringify(artifact));
  const catalogDigest = `sha256:${createHash("sha256").update(raw).digest("hex")}`;
  const key = `connectors/v4/releases/${artifact.catalogVersion}/catalog.json`;
  const bundledConnector = artifact.connectors.find((connector) => {
    return connector.slug === "nintendo-store";
  });
  if (bundledConnector?.skill.kind !== "bundled") {
    throw new Error("Expected the baseline Nintendo Skill bundle");
  }
  const receiptKey = `connectors/skill-bundles/v1/${catalogDigest.slice(7)}.json`;
  const receipt = Buffer.from(
    JSON.stringify({
      version: 1,
      catalogDigest,
      skills: [
        {
          slug: bundledConnector.slug,
          sourceVersionId: bundledConnector.skill.versionId,
          bundle: {
            sha256: baselineSkillBundle.sha256,
            archiveBytes: baselineSkillBundle.archiveBytes,
          },
        },
      ],
    }),
  );
  const pointer = Buffer.from(
    JSON.stringify({
      catalogVersion: artifact.catalogVersion,
      catalogKey: key,
      catalogDigest,
    }),
  );
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    if (!(command instanceof GetObjectCommand)) {
      throw new Error("Unexpected catalog storage request");
    }
    const bytes =
      command.input.Key === CONNECTOR_CATALOG_ACTIVE_KEY
        ? pointer
        : command.input.Key === key
          ? raw
          : command.input.Key === receiptKey
            ? receipt
            : undefined;
    if (!bytes) {
      throw new Error("Unexpected catalog storage key");
    }
    return Promise.resolve({
      ContentLength: bytes.length,
      Body: {
        async *[Symbol.asyncIterator]() {
          yield bytes;
        },
      },
    });
  });
}

describe("single-connector current catalog status", () => {
  it("retries rate-limited Vercel backfills and preserves the account when reconnecting after a denial", async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    mockOptionalEnv("VERCEL_OAUTH_CLIENT_ID", "vercel-client");
    mockOptionalEnv("VERCEL_OAUTH_CLIENT_SECRET", "vercel-secret");
    const app = await setupApp({
      context,
      routes: [
        ...cronConnectorCatalogRoutes,
        ...cronVercelInstallationBackfillRoutes,
      ],
      isolatePg: true,
    });
    const cron = { authorization: "Bearer test-cron-secret" };
    const owner = bdd.user();
    let resolverStatus = 429;
    server.use(
      http.post(
        "https://api.vercel.com/v2/oauth/access_token",
        async ({ request }) => {
          const form = new URLSearchParams(await request.text());
          if (form.get("grant_type") === "client_credentials") {
            expect(form.get("installation_id")).toBe("icfg_reconnected");
            return HttpResponse.json({
              access_token: "short-token",
              installation_id: "icfg_reconnected",
              team_id: null,
              expires_in: 3600,
            });
          }
          return HttpResponse.json({
            access_token: "exchange-token",
            installation_id: "icfg_reconnected",
          });
        },
      ),
      http.get("https://api.vercel.com/v2/user", () => {
        return HttpResponse.json({ user: { id: "test-vercel-owner" } });
      }),
      http.post(
        "https://api.vercel.com/v1/integrations/configuration/resolve",
        () => {
          return HttpResponse.json(
            {
              error: {
                code: resolverStatus === 429 ? "rate_limited" : "forbidden",
              },
            },
            { status: resolverStatus },
          );
        },
      ),
    );
    const start = await connectors.startOauth(owner, "vercel", "oauth");
    const state = new URL(start.authorizationUrl).searchParams.get("state");
    if (!state || !start.connectionId) {
      throw new Error("Expected Vercel OAuth state and connection ID");
    }
    const callback = await connectors.completeOauthCallback("vercel", {
      code: "legacy-code",
      state,
    });
    expect(callback.headers.get("location")).toContain("/callback/success");
    const id = start.connectionId;
    await expect(
      connectors.readBuiltinConnectorAccount(owner, "vercel", id),
    ).resolves.toMatchObject({ connectionStatus: "connected" });

    const artifact = catalog(`2099-03-04.${randomUUID()}`, "Vercel cutover");
    const method = artifact.connectors.find(({ slug }) => {
      return slug === "vercel";
    })?.authMethods[0];
    if (method?.grant.kind !== "auth-code") {
      throw new Error("Expected Vercel auth-code grant");
    }
    method.storage.version = 2;
    method.storage.variables.push("VERCEL_INSTALLATION_ID");
    method.grant.outputs.installationId = "$vars.VERCEL_INSTALLATION_ID";
    method.access = {
      kind: "refresh-token",
      envBindings: { VERCEL_TOKEN: "$secrets.VERCEL_ACCESS_TOKEN" },
      inputs: { installationId: "$vars.VERCEL_INSTALLATION_ID" },
      outputs: { accessToken: "$secrets.VERCEL_ACCESS_TOKEN" },
      refreshableSecrets: ["VERCEL_ACCESS_TOKEN"],
    };
    serve(artifact);
    await accept(
      app(cronConnectorCatalogContract).sync({ headers: cron }),
      [200],
    );

    const backfill = app(cronVercelInstallationBackfillContract).backfill;
    const limited = await accept(backfill({ headers: cron, query: {} }), [200]);
    expect(limited.body).toMatchObject({ migrated: 0, retryable: 1 });
    await expect(
      connectors.readBuiltinConnectorAccount(owner, "vercel", id),
    ).resolves.toMatchObject({ connectionStatus: "connected" });

    resolverStatus = 403;
    const first = await accept(backfill({ headers: cron, query: {} }), [200]);
    expect(first.body).toMatchObject({ migrated: 0, unresolved: 1 });
    await expect(
      connectors.readBuiltinConnectorAccount(owner, "vercel", id),
    ).resolves.toMatchObject({
      id,
      connectionStatus: "reconnect-required",
      reconnectReason: null,
    });
    const next = await accept(backfill({ headers: cron, query: {} }), [200]);
    expect(next.body).toMatchObject({ migrated: 0, unresolved: 0 });

    const reconnect = await connectors.startOauth(owner, "vercel", "oauth", {
      intent: "reconnect",
      connectionId: id,
    });
    const reconnectState = new URL(reconnect.authorizationUrl).searchParams.get(
      "state",
    );
    if (!reconnectState) {
      throw new Error("Expected Vercel OAuth reconnect state");
    }
    const reconnected = await connectors.completeOauthCallback("vercel", {
      code: "reconnect-code",
      state: reconnectState,
    });
    expect(reconnected.headers.get("location")).toContain("/callback/success");
    await expect(
      connectors.readBuiltinConnectorAccount(owner, "vercel", id),
    ).resolves.toMatchObject({
      id,
      connectionStatus: "connected",
      reconnectReason: null,
      tokenExpiresAt: expect.any(String),
    });
  });

  it("projects missing required configuration consistently and reconnects the exact default", async () => {
    const generation = `2099-03-04.${randomUUID()}`;
    const app = await setupApp({
      context,
      routes: [...cronConnectorCatalogRoutes, ...builtinConnectorsRoutes],
      isolatePg: true,
    });
    const publisher = app(cronConnectorCatalogContract);
    const cronHeaders = { authorization: "Bearer test-cron-secret" };
    const headers = { authorization: "Bearer clerk-session" };
    serve(catalog(`${generation}.initial`, "Configuration status"));
    await accept(publisher.sync({ headers: cronHeaders }), [200]);
    const owner = bdd.user();
    const connection = await connectors.connectManualGrant(
      owner,
      "openai",
      "api-token",
      { apiKey: "configuration-status-key" },
    );
    const initial = await connectors.readBuiltinConnectorAccount(
      owner,
      "openai",
      connection.id,
    );
    const changed = catalog(
      `${generation}.required-region`,
      "Configuration status",
    );
    const method = changed.connectors
      .find((connector) => {
        return connector.slug === "openai";
      })
      ?.authMethods.find((candidate) => {
        return candidate.id === "api-token";
      });
    if (method?.grant.kind !== "manual") {
      throw new Error("Expected the manual OpenAI auth method");
    }
    method.storage.variables.push("OPENAI_REGION");
    method.grant.fields.push({
      privateName: "OPENAI_REGION",
      publicId: "region",
      label: "Region",
      required: true,
      placeholder: null,
      storage: "variable",
    });
    serve(changed);
    const published = await accept(
      publisher.sync({ headers: cronHeaders }),
      [200],
    );
    expect(published.body).toStrictEqual({
      outcome: "accepted",
      failureCode: null,
    });

    const attention = {
      id: connection.id,
      connectionStatus: "reconnect-required",
      reconnectReason: "configuration_incomplete",
    };
    const account = await connectors.readBuiltinConnectorAccount(
      owner,
      "openai",
      connection.id,
    );
    expect(account).toMatchObject({
      ...attention,
      isDefault: true,
      missingRequiredFields: ["region"],
      configuredFieldKeys: ["apiKey"],
      updatedAt: initial.updatedAt,
    });
    mocks.clerk.session(owner.userId, owner.orgId, owner.orgRole);
    const reconnected = await accept(
      app(builtinConnectorManualGrantContract).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          account: { intent: "reconnect", connectionId: connection.id },
          values: {
            apiKey: "reconnected-configuration-key",
            region: "us-test",
          },
        },
      }),
      [200],
    );
    expect(reconnected.body.connectionId).toBe(connection.id);
    await expect(
      connectors.readBuiltinConnectorAccount(owner, "openai", connection.id),
    ).resolves.toMatchObject({
      id: connection.id,
      isDefault: true,
      connectionStatus: "connected",
      reconnectReason: null,
      missingRequiredFields: [],
      configuredFieldKeys: ["apiKey", "region"],
    });
  });
});
