import { createHash, randomUUID } from "node:crypto";
import { runnersBuiltinFirewallCatalogContract } from "@okouai/api-contracts/contracts/runners";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  builtinConnectorManualGrantContract,
  builtinConnectorsSearchContract,
} from "@okouai/api-contracts/contracts/connectors";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";
import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { runnersRoutes } from "../runners";
import { connectorCatalogRoutes } from "../connector-catalog";
import { builtinConnectorsRoutes } from "../connectors";
import { cronConnectorCatalogRoutes } from "../cron-connector-catalog";
import { customConnectorsRoutes } from "../custom-connectors";
import { createBddApi } from "./helpers/api-bdd";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import { createCatalogPublicationFixture } from "./helpers/catalog-publication-fixture";

const context = testContext();
const { headers, useCatalogR2Http } = createCatalogPublicationFixture(context);

function signInAdmin() {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
  );
}

describe("connector catalog preparation", () => {
  it("connector-catalog-preparation-011 serves the active catalog through discovery, detail and Runner firewall lookup", async () => {
    signInAdmin();
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const firewalls = setupApp({ context, routes: runnersRoutes })(
      runnersBuiltinFirewallCatalogContract,
    );

    const list = await accept(catalog.list({ headers }), [200]);
    const detail = await accept(
      catalog.get({ headers, params: { connectorSlug: "gitlab" } }),
      [200],
    );
    const discovery = await accept(
      catalog.discovery({ headers, query: { keyword: "gitlab" } }),
      [200],
    );
    const resolved = await accept(
      firewalls.get({
        headers: {
          authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
        },
      }),
      [200],
    );

    const listedSlugs = list.body.connectors.map((connector) => {
      return connector.slug;
    });
    expect(listedSlugs).toStrictEqual(
      expect.arrayContaining(["github", "gitlab"]),
    );
    expect(detail.body.connector).toMatchObject({
      slug: "gitlab",
      label: "GitLab",
    });
    expect(
      discovery.body.connectors.map((connector) => {
        return connector.slug;
      }),
    ).toContain("gitlab");
    expect(Object.keys(resolved.body.firewalls)).toStrictEqual(
      expect.arrayContaining(["github", "gitlab"]),
    );
  });

  it("connector-catalog-preparation-009 finds the current Monday MCP connector by name and slug", async () => {
    signInAdmin();
    const search = setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorsSearchContract,
    );
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );

    for (const keyword of ["Monday.com", "monday-mcp"]) {
      const searched = await accept(
        search.search({ headers, query: { keyword } }),
        [200],
      );
      const discovered = await accept(
        catalog.discovery({ headers, query: { keyword } }),
        [200],
      );

      expect(searched.body.connectors[0]?.slug).toBe("monday-mcp");
      expect(discovered.body.connectors[0]?.slug).toBe("monday-mcp");
    }
  });

  it("connector-catalog-preparation-006 keeps serving the catalog when its source is unavailable", async () => {
    signInAdmin();
    const catalogStorage = useCatalogR2Http();
    catalogStorage.registerMissing(CONNECTOR_CATALOG_ACTIVE_KEY);
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const cron = setupApp({ context, routes: cronConnectorCatalogRoutes })(
      cronConnectorCatalogContract,
    );

    const before = await accept(catalog.list({ headers }), [200]);
    const synced = await accept(
      cron.sync({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    const after = await accept(catalog.list({ headers }), [200]);

    expect(synced.body).toStrictEqual({
      outcome: "rejected",
      failureCode: "source-unavailable",
    });
    expect(after.body).toStrictEqual(before.body);
    expect(catalogStorage.snapshotUploads).toStrictEqual([]);
    expect(catalogStorage.snapshotReads).toStrictEqual([]);
  });

  it("connector-catalog-preparation-010 does not expose an MCP transport as an executable HTTP permission bundle", async () => {
    signInAdmin();
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const customConnectors = setupApp({
      context,
      routes: customConnectorsRoutes,
    })(customConnectorsContract);

    const detail = await accept(
      catalog.get({ headers, params: { connectorSlug: "plaud-mcp" } }),
      [200],
    );
    const created = await accept(
      customConnectors.create({
        headers,
        body: {
          displayName: "Plaud over HTTP",
          prefixTemplates: [`https://api-${randomUUID()}.example.test/v1/`],
          fields: [],
          headerInjections: [],
          queryInjections: [],
          authMode: "none",
          permissionBundleRef: "builtin:plaud-mcp@1",
        },
      }),
      [400],
    );

    expect(
      detail.body.connector.authMethods.map((method) => {
        return method.grantKind;
      }),
    ).toContain("automatic");
    expect(created.body.error.message).toBe(
      "Unknown custom connector permission bundle: builtin:plaud-mcp@1",
    );
  });

  it(
    "connector-catalog-preparation-007 dispatches and completes a healthy Run after rejecting malformed catalog auth",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const bdd = createBddApi(context);
      const actor = bdd.user();
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();
      const catalogStorage = useCatalogR2Http();

      const catalogVersion = `20261128-${randomUUID().slice(0, 8)}`;
      const catalogKey = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/releases/${catalogVersion}/catalog.json`;
      const malformedCatalogBytes = Buffer.from(
        JSON.stringify({
          artifactSchemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
          catalogVersion,
          categoryMetadata: {
            categories: [{ id: "design", label: "Design" }],
            groups: [],
          },
          connectors: [
            {
              slug: "malformed-service",
              firewall: { headers: { Authorization: 12_345 } },
            },
          ],
        }),
        "utf8",
      );
      const catalogDigest = `sha256:${createHash("sha256").update(malformedCatalogBytes).digest("hex")}`;
      const pointerBytes = Buffer.from(
        JSON.stringify({ catalogVersion, catalogKey, catalogDigest }),
        "utf8",
      );

      catalogStorage.registerObject(CONNECTOR_CATALOG_ACTIVE_KEY, pointerBytes);
      catalogStorage.registerObject(catalogKey, malformedCatalogBytes);

      const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
        connectorCatalogContract,
      );
      const cron = setupApp({ context, routes: cronConnectorCatalogRoutes })(
        cronConnectorCatalogContract,
      );
      const manualGrant = setupApp({
        context,
        routes: builtinConnectorsRoutes,
      })(builtinConnectorManualGrantContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const [beforeCatalog] = await Promise.all([
        accept(catalog.list({ headers }), [200]),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "figma" },
            body: {
              authMethod: "api-token",
              values: { accessToken: "accepted-catalog-figma-token" },
              account: { intent: "add" },
            },
          }),
          [200],
        ),
        fixture.api.configureRunnerGroup(),
        owner.run(() => {
          return bdd.bootstrapLimitedFreeOnboarding(actor);
        }),
      ]);

      const firstSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(firstSync.body).toStrictEqual({
        outcome: "rejected",
        failureCode: "invalid-artifact",
      });

      const launched = await owner.run(() => {
        return fixture.sendChatRun(actor, {
          prompt: "Use Figma connector after rejected catalog sync",
          model: null,
        });
      });
      const execution = await owner.executionInput(launched.runId);
      const resolved = await createFirewallApi(context).requestFirewallAuth(
        { authorization: `Bearer ${execution.firewallToken}` },
        {
          authHeaders: {
            "X-Figma-Token": secretTemplate("FIGMA_TOKEN"),
          },
          secretConnectorMap: execution.secretConnectorMap ?? undefined,
          secretConnectorMetadataMap:
            execution.secretConnectorMetadataMap ?? undefined,
        },
        [200],
      );
      if (!("headers" in resolved.body)) {
        throw new Error("Expected resolved firewall headers");
      }
      expect(resolved.body.headers).toStrictEqual({
        "X-Figma-Token": "accepted-catalog-figma-token",
      });

      await createWebhookCallbackApi(context).requestAgentComplete(
        {
          runId: launched.runId,
          exitCode: 0,
          completion: {
            storageOutputs: [],
          },
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      const completedRun = await owner.run(() => {
        return fixture.api.readThreadRunOutcome(
          actor,
          launched.threadId,
          launched.runId,
        );
      });
      expect(completedRun.status).toBe("completed");

      const secondSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(secondSync.body).toStrictEqual({
        outcome: "rejected",
        failureCode: "invalid-artifact",
      });
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const afterCatalog = await accept(catalog.list({ headers }), [200]);
      expect(afterCatalog.body).toStrictEqual(beforeCatalog.body);
      expect(catalogStorage.snapshotUploads).toStrictEqual([]);
      expect(catalogStorage.snapshotReads).toStrictEqual([]);
    },
  );
});
