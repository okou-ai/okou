import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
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
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG } from "../../../test-fixtures/connector-catalog";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { connectorCatalogRoutes } from "../connector-catalog";
import { builtinConnectorsRoutes } from "../connectors";
import { cronConnectorCatalogRoutes } from "../cron-connector-catalog";
import { customConnectorsRoutes } from "../custom-connectors";
import { createBddApi } from "./helpers/api-bdd";
import { manualHttpCustomConnectorCreateBody } from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const RUN_SNAPSHOT_PREFIX = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/run-snapshots/v1/`;
const RUN_SNAPSHOT_SUFFIX = ".json.gz";

interface StoredRunSnapshot {
  readonly bytes: Buffer;
  readonly contentType: string | null;
  readonly etag: string;
}

interface ObservedSnapshotUpload {
  readonly hash: string;
  readonly contentType: string | null;
  readonly ifNoneMatch: string | null;
}

/** Route connector catalog S3 HEAD, PUT, and GET requests through the real SDK to MSW. */
function useCatalogR2Http() {
  // Each release sequence has its own catalog source and warmup lifetime.
  const endpoint = `https://${randomUUID()}.r2.example.com`;
  mockEnv("S3_ENDPOINT", endpoint);
  mockEnv("S3_FORCE_PATH_STYLE", "true");
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const bucketPathPrefix = `/${encodeURIComponent(bucket)}/`;
  const snapshots = new Map<string, StoredRunSnapshot>();
  const snapshotUploads: ObservedSnapshotUpload[] = [];
  const snapshotReads: string[] = [];
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  function objectUrl(key: string): string {
    const encodedKey = key
      .split("/")
      .map((segment) => {
        return encodeURIComponent(segment);
      })
      .join("/");
    return `${endpoint}/${encodeURIComponent(bucket)}/${encodedKey}`;
  }
  function snapshotKey(hash: string): string {
    return `${RUN_SNAPSHOT_PREFIX}${hash}${RUN_SNAPSHOT_SUFFIX}`;
  }
  function snapshotIdentity(requestUrl: string): {
    readonly key: string;
    readonly hash: string;
  } {
    const pathname = new URL(requestUrl).pathname;
    if (!pathname.startsWith(bucketPathPrefix)) {
      throw new Error(`Unexpected R2 bucket path: ${pathname}`);
    }
    const key = pathname
      .slice(bucketPathPrefix.length)
      .split("/")
      .map((segment) => {
        return decodeURIComponent(segment);
      })
      .join("/");
    if (
      !key.startsWith(RUN_SNAPSHOT_PREFIX) ||
      !key.endsWith(RUN_SNAPSHOT_SUFFIX)
    ) {
      throw new Error(`Unexpected R2 snapshot key: ${key}`);
    }
    return {
      key,
      hash: key.slice(RUN_SNAPSHOT_PREFIX.length, -RUN_SNAPSHOT_SUFFIX.length),
    };
  }
  function missingObject() {
    return HttpResponse.xml(
      "<Error><Code>NoSuchKey</Code><Message>The specified key does not exist.</Message></Error>",
      { status: 404 },
    );
  }
  const snapshotUrlPattern = `${objectUrl(RUN_SNAPSHOT_PREFIX)}:snapshot`;
  server.use(
    http.get(objectUrl(CONNECTOR_CATALOG_ACTIVE_KEY), missingObject),
    http.head(snapshotUrlPattern, ({ request }) => {
      const { key } = snapshotIdentity(request.url);
      const snapshot = snapshots.get(key);
      if (snapshot === undefined) {
        return new HttpResponse(null, { status: 404 });
      }
      return new HttpResponse(null, {
        headers: {
          "Content-Length": String(snapshot.bytes.byteLength),
          ...(snapshot.contentType === null
            ? {}
            : { "Content-Type": snapshot.contentType }),
          ETag: snapshot.etag,
        },
      });
    }),
    http.put(snapshotUrlPattern, async ({ request }) => {
      const { key, hash } = snapshotIdentity(request.url);
      const ifNoneMatch = request.headers.get("if-none-match");
      if (ifNoneMatch === "*" && snapshots.has(key)) {
        return HttpResponse.xml(
          "<Error><Code>PreconditionFailed</Code><Message>At least one of the pre-conditions you specified did not hold</Message></Error>",
          { status: 412 },
        );
      }
      const bytes = Buffer.from(await request.arrayBuffer());
      const contentType = request.headers.get("content-type");
      const etag = `"${createHash("md5").update(bytes).digest("hex")}"`;
      snapshots.set(key, { bytes, contentType, etag });
      snapshotUploads.push({ hash, contentType, ifNoneMatch });
      return new HttpResponse(null, {
        headers: { ETag: etag },
      });
    }),
    http.get(snapshotUrlPattern, ({ request }) => {
      const { key, hash } = snapshotIdentity(request.url);
      const snapshot = snapshots.get(key);
      if (snapshot === undefined) {
        return missingObject();
      }
      snapshotReads.push(hash);
      return new HttpResponse(new Uint8Array(snapshot.bytes), {
        headers: {
          "Content-Length": String(snapshot.bytes.byteLength),
          ...(snapshot.contentType === null
            ? {}
            : { "Content-Type": snapshot.contentType }),
          ETag: snapshot.etag,
        },
      });
    }),
  );
  function registerObject(key: string, bytes: Buffer): void {
    server.use(
      http.get(objectUrl(key), () => {
        return new HttpResponse(new Uint8Array(bytes), {
          headers: {
            "Content-Length": String(bytes.byteLength),
            "Content-Type": "application/json",
          },
        });
      }),
    );
  }
  return {
    snapshotUploads,
    snapshotReads,
    registerObject,
    registerMissing(key: string): void {
      server.use(http.get(objectUrl(key), missingObject));
    },
    registerRelease(artifact: typeof API_TEST_CONNECTOR_CATALOG): string {
      const { catalogVersion } = artifact;
      const bytes = Buffer.from(JSON.stringify(artifact));
      const catalogDigest = `sha256:${createHash("sha256").update(bytes).digest("hex")}`;
      const catalogKey = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/releases/${catalogVersion}/catalog.json`;
      registerObject(
        CONNECTOR_CATALOG_ACTIVE_KEY,
        Buffer.from(
          JSON.stringify({ catalogVersion, catalogKey, catalogDigest }),
        ),
      );
      registerObject(catalogKey, bytes);
      const skills = artifact.connectors.flatMap(({ slug, skill }) => {
        if (skill.kind !== "bundled") {
          return [];
        }
        return [
          {
            slug,
            sourceVersionId: skill.versionId,
            bundle: {
              sha256: createHash("sha256")
                .update(`bundle-${slug}-${catalogVersion}`)
                .digest("hex"),
              archiveBytes: skill.archiveSize,
            },
          },
        ];
      });
      registerObject(
        connectorSkillBundleReceiptKey(catalogDigest),
        Buffer.from(JSON.stringify({ version: 1, catalogDigest, skills })),
      );
      return catalogDigest;
    },
    readUploadedSnapshot(hash: string): unknown {
      const snapshot = snapshots.get(snapshotKey(hash));
      if (snapshot === undefined) {
        throw new Error(
          "Catalog sync did not upload its runtime snapshot over R2 HTTP",
        );
      }
      return JSON.parse(gunzipSync(snapshot.bytes).toString("utf8"));
    },
  };
}

function signInAdmin() {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
  );
}

describe("connector catalog v4 preparation", () => {
  it("cron-connector-catalog-v4-009 finds the current Monday MCP connector by name and slug", async () => {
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

  it("cron-connector-catalog-v4-006 keeps serving the catalog when its source is unavailable", async () => {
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

  it("cron-connector-catalog-v4-010 does not expose an MCP transport as an executable HTTP permission bundle", async () => {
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
    "cron-connector-catalog-v4-007 dispatches and completes a healthy Run after rejecting malformed catalog auth",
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
            cliAgentType:
              execution.cliAgentType === "pi"
                ? "pi"
                : execution.cliAgentType === "codex"
                  ? "codex"
                  : "claude-code",
            cliAgentSessionId: execution.piSessionId ?? launched.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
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

  it(
    "cron-connector-catalog-v4-011 preserves connector policies and skills across warm reuse, partial expansion, and catalog rotation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const manualGrant = (
        await setupApp({
          context,
          routes: builtinConnectorsRoutes,
          isolatePg: true,
        })
      )(builtinConnectorManualGrantContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };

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

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      await Promise.all([
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "figma" },
            body: {
              authMethod: "api-token",
              values: { accessToken: "catalog-reuse-figma-token" },
              account: { intent: "add" },
            },
          }),
          [200],
        ),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "runtime" },
            body: {
              authMethod: "api-token",
              values: { apiKey: "catalog-reuse-runtime-token" },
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

      async function launchAndComplete(prompt: string) {
        const launched = await owner.run(() => {
          return fixture.sendChatRun(actor, { prompt, model: null });
        });
        const execution = await owner.executionInput(launched.runId);
        await createWebhookCallbackApi(context).requestAgentComplete(
          {
            runId: launched.runId,
            exitCode: 0,
            completion: {
              cliAgentType:
                execution.cliAgentType === "pi"
                  ? "pi"
                  : execution.cliAgentType === "codex"
                    ? "codex"
                    : "claude-code",
              cliAgentSessionId: execution.piSessionId ?? launched.threadId,
              cliAgentSessionHistoryDisposition: "native_only",
              storageOutputs: [],
            },
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        return execution;
      }

      const initialDigest = catalogStorage.registerRelease({
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261205-${randomUUID().slice(0, 8)}`,
        connectors: API_TEST_CONNECTOR_CATALOG.connectors.filter(({ slug }) => {
          return slug !== "runtime";
        }),
      });
      mockOptionalEnv("VERCEL_REGION", "iad1");
      const cron = setupApp({
        context,
        routes: cronConnectorCatalogRoutes,
      })(cronConnectorCatalogContract);
      const initialSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(initialSync.body.outcome).toBe("accepted");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(initialDigest)).toMatchObject({
        hash: initialDigest,
        absentSlugs: ["runtime"],
        entries: [
          {
            entry: { slug: "figma", skillSourceVersionId: null },
            skillPublication: { bundle: null, sourceVersionId: null },
          },
        ],
      });
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const firstExecution = await launchAndComplete(
        "Run 1 with Figma and a delisted Runtime connector",
      );
      expect(firstExecution.connectorRuntimeTargets).toStrictEqual([
        expect.objectContaining({ kind: "builtin", connectorSlug: "figma" }),
      ]);
      expect(firstExecution.environment?.RUNTIME_API_KEY).toBeUndefined();
      expect(firstExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      await accept(
        manualGrant.connect({
          headers,
          params: { connectorSlug: "reap" },
          body: {
            authMethod: "api-token",
            values: {
              apiKey: "catalog-reuse-reap-token",
              apiBaseUrl: "https://reap-cache-test.example.org",
            },
            account: { intent: "add" },
          },
        }),
        [200],
      );

      const secondExecution = await launchAndComplete(
        "Run 2 adding Reap on the same generation",
      );
      expect(secondExecution.connectorRuntimeTargets).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({ kind: "builtin", connectorSlug: "figma" }),
          expect.objectContaining({ kind: "builtin", connectorSlug: "reap" }),
        ]),
      );
      expect(secondExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });
      expect(secondExecution.networkPolicies?.reap).toStrictEqual({
        allow: ["read", "write"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });

      const thirdExecution = await launchAndComplete(
        "Run 3 warm reuse on the same generation",
      );
      expect(thirdExecution.networkPolicies?.figma).toStrictEqual(
        secondExecution.networkPolicies?.figma,
      );
      expect(thirdExecution.networkPolicies?.reap).toStrictEqual(
        secondExecution.networkPolicies?.reap,
      );
      expect(
        thirdExecution.startupInputs.contentBundles.skills.map((skill) => {
          return skill.name;
        }),
      ).not.toContain("figma");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const rotatedVersion = `20261206-${randomUUID().slice(0, 8)}`;
      const rotatedFigmaSkillVersionId = createHash("sha256")
        .update(`figma-skill-${rotatedVersion}`)
        .digest("hex");
      const rotatedFigmaBundleSha = createHash("sha256")
        .update(`bundle-figma-${rotatedVersion}`)
        .digest("hex");
      const rotatedArtifact = {
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: rotatedVersion,
        connectors: API_TEST_CONNECTOR_CATALOG.connectors.map((connector) => {
          if (connector.slug !== "figma") {
            return connector;
          }
          if (connector.firewall.kind !== "generated") {
            throw new Error("Expected generated Figma firewall in fixture");
          }
          const [primaryApi, ...otherApis] = connector.firewall.config.apis;
          if (!primaryApi) {
            throw new Error("Expected primary Figma API in fixture");
          }
          return {
            ...connector,
            skill: {
              kind: "bundled" as const,
              storageName: "connector-skill@figma",
              versionId: rotatedFigmaSkillVersionId,
              storageVersionPrefix: `__system__/volume/connector-skill@figma/${rotatedFigmaSkillVersionId}`,
              size: 128,
              archiveSize: 256,
              fileCount: 1,
            },
            firewall: {
              ...connector.firewall,
              defaultAllowed: ["file_content:read"],
              defaultUnknownPolicy: "deny" as const,
              config: {
                ...connector.firewall.config,
                apis: [
                  {
                    ...primaryApi,
                    permissions: [
                      ...(primaryApi.permissions ?? []),
                      {
                        name: "file_content:write",
                        rules: ["POST /v1/files/{file_key}/comments"],
                      },
                    ],
                  },
                  ...otherApis,
                ],
              },
            },
          };
        }),
      };
      const rotatedDigest = catalogStorage.registerRelease(rotatedArtifact);
      const rotatedSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
        {
          hash: rotatedDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(rotatedDigest)).toMatchObject({
        schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
        hash: rotatedDigest,
        entries: expect.arrayContaining([
          {
            entry: expect.objectContaining({
              slug: "figma",
              skillSourceVersionId: rotatedFigmaSkillVersionId,
            }),
            skillPublication: {
              sourceVersionId: rotatedFigmaSkillVersionId,
              bundle: { sha256: rotatedFigmaBundleSha, archiveBytes: 256 },
            },
          },
          expect.objectContaining({
            entry: expect.objectContaining({ slug: "reap" }),
          }),
        ]),
      });

      const fourthExecution = await launchAndComplete(
        "Run 4 immediately after catalog generation rotation",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(fourthExecution.secretConnectorMap?.RUNTIME_API_KEY).toBe(
        "runtime",
      );
      expect(fourthExecution.networkPolicies?.figma).toStrictEqual({
        allow: ["file_content:read"],
        deny: ["file_content:write"],
        ask: [],
        unknownPolicy: "deny",
      });
      expect(fourthExecution.networkPolicies?.reap).toStrictEqual({
        allow: ["read", "write"],
        deny: [],
        ask: [],
        unknownPolicy: "allow",
      });
      expect(fourthExecution.startupInputs.contentBundles.skills).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            name: "figma",
            bundle: expect.objectContaining({
              sha256: rotatedFigmaBundleSha,
              archiveBytes: 256,
            }),
          }),
        ]),
      );
    },
  );

  it(
    "cron-connector-catalog-v4-012 resolves custom permission-bundle metadata dependencies and delisted connectors across folded bootstrap reads",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const manualGrant = (
        await setupApp({
          context,
          routes: builtinConnectorsRoutes,
          isolatePg: true,
        })
      )(builtinConnectorManualGrantContract);
      const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };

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

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const [customConnector] = await Promise.all([
        owner.run(() => {
          return fixture.connectors.createCustomConnector(
            actor,
            manualHttpCustomConnectorCreateBody({
              displayName: "Folded Slack Metadata Overlay",
              prefixTemplates: ["https://folded-slack.example.test/api"],
              permissionBundleRef: "builtin:slack@1",
            }),
          );
        }),
        accept(
          manualGrant.connect({
            headers,
            params: { connectorSlug: "reap" },
            body: {
              authMethod: "api-token",
              values: {
                apiKey: "folded-reap-token",
                apiBaseUrl: "https://folded-reap.example.org",
              },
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
      await owner.run(() => {
        return fixture.connectors.setCustomConnectorSecret(
          actor,
          customConnector.id,
          "folded-custom-slack-secret",
        );
      });

      async function launchAndComplete(prompt: string) {
        const launched = await owner.run(() => {
          return fixture.sendChatRun(actor, { prompt, model: null });
        });
        const execution = await owner.executionInput(launched.runId);
        await createWebhookCallbackApi(context).requestAgentComplete(
          {
            runId: launched.runId,
            exitCode: 0,
            completion: {
              cliAgentType:
                execution.cliAgentType === "pi"
                  ? "pi"
                  : execution.cliAgentType === "codex"
                    ? "codex"
                    : "claude-code",
              cliAgentSessionId: execution.piSessionId ?? launched.threadId,
              cliAgentSessionHistoryDisposition: "native_only",
              storageOutputs: [],
            },
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        return execution;
      }

      // A positive-only v1 snapshot covers Reap. Slack is a metadata-only
      // dependency and has no connected builtin account at publication.
      const initialDigest = catalogStorage.registerRelease({
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: `20261206-${randomUUID().slice(0, 8)}`,
      });
      mockOptionalEnv("VERCEL_REGION", "iad1");
      const cron = setupApp({
        context,
        routes: cronConnectorCatalogRoutes,
      })(cronConnectorCatalogContract);
      const initialSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(initialSync.body.outcome).toBe("accepted");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(initialDigest)).toStrictEqual({
        schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
        hash: initialDigest,
        entries: [
          expect.objectContaining({
            entry: expect.objectContaining({ slug: "reap" }),
          }),
        ],
      });
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      const firstExecution = await launchAndComplete(
        "Run 1 with custom Slack bundle dependency and builtin Reap",
      );
      expect(firstExecution.connectorRuntimeTargets).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({ kind: "builtin", connectorSlug: "reap" }),
          expect.objectContaining({
            kind: "custom",
            customConnectorId: customConnector.id,
          }),
        ]),
      );
      expect(firstExecution.connectorRuntimeTargets).not.toContainEqual(
        expect.objectContaining({ kind: "builtin", connectorSlug: "slack" }),
      );
      const firstCustomFirewall = firstExecution.firewalls?.find((entry) => {
        return (
          entry.kind === "inline" &&
          entry.customConnectorId === customConnector.id
        );
      });
      if (!firstCustomFirewall || firstCustomFirewall.kind !== "inline") {
        throw new Error("Expected inline custom firewall on Run 1");
      }
      expect(
        firstExecution.networkPolicies?.[firstCustomFirewall.firewall.name]
          ?.deny,
      ).toContain("chat:write");
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([initialDigest]);

      // Rotate catalog to delist Reap while retaining Slack metadata dependency.
      const rotatedVersion = `20261207-${randomUUID().slice(0, 8)}`;
      const rotatedArtifact = {
        ...API_TEST_CONNECTOR_CATALOG,
        catalogVersion: rotatedVersion,
        connectors: API_TEST_CONNECTOR_CATALOG.connectors.filter(
          (connector) => {
            return connector.slug !== "reap";
          },
        ),
      };
      const rotatedDigest = catalogStorage.registerRelease(rotatedArtifact);
      const rotatedSync = await accept(
        cron.sync({ headers: cronHeaders }),
        [200],
      );
      expect(rotatedSync.body).toStrictEqual({
        outcome: "accepted",
        failureCode: null,
      });

      expect(catalogStorage.snapshotUploads).toStrictEqual([
        {
          hash: initialDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
        {
          hash: rotatedDigest,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
      ]);
      expect(catalogStorage.readUploadedSnapshot(rotatedDigest)).toMatchObject({
        hash: rotatedDigest,
        entries: [],
        absentSlugs: ["reap"],
      });

      const secondExecution = await launchAndComplete(
        "Run 2 after delisting Reap on rotated generation",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(secondExecution.connectorRuntimeTargets).toStrictEqual([
        expect.objectContaining({
          kind: "custom",
          customConnectorId: customConnector.id,
        }),
      ]);
      expect(
        secondExecution.networkPolicies?.[firstCustomFirewall.firewall.name]
          ?.deny,
      ).toContain("chat:write");

      const thirdExecution = await launchAndComplete(
        "Run 3 warm reuse with delisted Reap cached as absent",
      );
      await flushWaitUntilForTest();
      expect(catalogStorage.snapshotReads).toStrictEqual([
        initialDigest,
        rotatedDigest,
      ]);
      expect(thirdExecution.connectorRuntimeTargets).toStrictEqual(
        secondExecution.connectorRuntimeTargets,
      );
      expect(
        thirdExecution.networkPolicies?.[firstCustomFirewall.firewall.name],
      ).toStrictEqual(
        secondExecution.networkPolicies?.[firstCustomFirewall.firewall.name],
      );
    },
  );
});
