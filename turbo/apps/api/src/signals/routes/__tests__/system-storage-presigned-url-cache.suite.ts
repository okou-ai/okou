import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";
import { readonlyConnectorSkills } from "./helpers/readonly-connector-skills";
import { readPublishedArchive } from "./helpers/published-archive";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { cronPruneStoragePresignedUrlsContract } from "@okouai/api-contracts/contracts/cron";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";

import { getCustomConnectorSkillName } from "@okouai/core/storage-names";
import { randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import { beforeEach, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { closeS3Clients } from "../../../lib/s3-client";
import { mockNow, nowDate } from "../../../lib/time";
import { cronPruneStoragePresignedUrlsRoutes } from "../cron-prune-storage-presigned-urls";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webFileUrlRoutes } from "../web-file-url";

import { flushWaitUntilForTest } from "../../context/wait-until";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";

describe("system storage presigned URL cache", () => {
  const context = testContext();
  const BUCKET = "test-user-storages";
  const CACHE_TTL_SECONDS = 2 * 24 * 60 * 60;

  async function entitledDirectRunActor(): Promise<{
    readonly actor: ApiTestUser;
    readonly runnerGroup: string;
  }> {
    const bdd = createBddApi(context);
    const api = createRunsApi(context);
    const actor = bdd.user();
    bdd.acceptStorageWrites();
    api.acceptStorageDownloads();
    api.acceptTelemetryIngest();
    const runnerGroup = await api.configureRunnerGroup();
    await api.grantProEntitlement(actor);
    // The Claude Code route mounts skills under /home/user/.claude/skills.
    await api.ensurePersonalSubscriptionModel(actor, {
      model: "claude-fable-5-1",
    });

    return { actor, runnerGroup };
  }

  async function readonlyCacheScenario() {
    // Content Bundle signatures have whole-second issue times.
    let clockTime = Math.floor(nowDate().getTime() / 1000) * 1000;
    const owned = await publicChatActor(context, {
      clockTime: () => {
        return clockTime;
      },
    });
    const fixture = createChatEventsFixture(context);
    const connectors = createConnectorBddApi(context);
    const api = createRunsApi(context);
    await owned.run(() => {
      return api.updateUserModelPreference(owned.actor, "claude-fable-5-1");
    });
    const publicationStart = context.mocks.s3.send.mock.calls.length;
    const connector = await owned.run(() => {
      installWorkflowVolumeS3Fixture(context, new Map(), { bundlesOnly: true });
      return connectors.createCustomConnector(owned.actor, {
        displayName: "Readonly lifetime cache connector",
        prefixTemplates: [`https://cache-${randomUUID()}.example.test/`],
        fields: [
          { key: "secret", label: "Token", kind: "secret", required: true },
        ],
        headerInjections: [
          { name: "Authorization", valueTemplate: "Bearer {{secrets.secret}}" },
        ],
        queryInjections: [],
        authMode: "manual",
        skillMarkdown: "Use this readonly skill archive.",
      });
    });
    const published = readPublishedArchive(context, publicationStart);
    const account = await owned.run(() => {
      return connectors.setCustomConnectorValues(owned.actor, connector.id, [
        { key: "secret", kind: "secret", value: "readonly-cache-test-token" },
      ]);
    });
    const skillName = getCustomConnectorSkillName(connector.slug, connector.id);
    const signedCount = mockUniquePresignedUrls();
    return {
      async advance(milliseconds: number) {
        clockTime += milliseconds;
        await owned.run(() => {
          return api.registerDirectRunner(owned.runnerGroup);
        });
      },
      signedCount,
      async executionInput(prompt: string) {
        const run = await owned.sendChatRun(owned.actor, {
          prompt,
        });
        const execution = await owned.runExecution(run.runId);
        const matchingMounts =
          execution.execution.startupInputs.contentBundles.skills.filter(
            (entry) => {
              return entry.name === skillName;
            },
          );
        expect(matchingMounts).toHaveLength(1);
        const mount = matchingMounts?.[0];
        if (
          !mount?.bundle.downloadUrl ||
          mount.bundle.archiveBytes === undefined
        ) {
          throw new Error("Expected a complete Connector Skill bundle");
        }
        expect(mount.bundle.archiveBytes).toBe(published.archiveBytes);
        expect(mount.bundle.sha256).toBe(published.sha256);
        expect(mount.name).toBe(
          `custom-${connector.slug.slice(1, 49)}-${connector.id.replaceAll("-", "").slice(0, 8)}`,
        );
        expect(execution.execution.connectorRuntimeTargets).toContainEqual(
          expect.objectContaining({
            kind: "custom",
            customConnectorId: connector.id,
            sourceId: account.connectionId,
          }),
        );
        // Settle the real dispatched Run before advancing application time. A failed
        // Runner completion has no unfinished output upload or expired live token.
        await owned.run(() => {
          return fixture.failChatRun(
            run.runId,
            execution.sandboxHeaders,
            "Cache inspection finished",
          );
        });
        await owned.run(flushWaitUntilForTest);
        await expect(
          owned.run(() => {
            return api.readRun(owned.actor, run.runId);
          }),
        ).resolves.toMatchObject({ status: "failed" });
        return {
          name: mount.name,
          sha256: mount.bundle.sha256,
          archiveBytes: mount.bundle.archiveBytes,
          downloadUrl: mount.bundle.downloadUrl,
        };
      },
    };
  }

  function expectedPresignedUrl(objectKey: string, count: number): string {
    return `https://r2.example.com/${encodeURIComponent(objectKey)}?sig=${count}`;
  }

  function mockUniquePresignedUrls(): (objectKey: string) => number {
    const counts = new Map<string, number>();
    context.mocks.s3.getSignedUrl.mockImplementation(
      (_client: unknown, command: unknown) => {
        const input = (
          command as { readonly input?: { readonly Key?: string } }
        ).input;
        const objectKey = input?.Key ?? "unknown";
        const count = (counts.get(objectKey) ?? 0) + 1;
        counts.set(objectKey, count);
        return Promise.resolve(expectedPresignedUrl(objectKey, count));
      },
    );
    return (objectKey: string) => {
      return counts.get(objectKey) ?? 0;
    };
  }

  beforeEach(() => {
    mockEnv("R2_USER_STORAGES_BUCKET_NAME", BUCKET);
    closeS3Clients();
    mockEnv("R2_SECRET_ACCESS_KEY", `storage-cache-${randomUUID()}`);
  });

  it.each([undefined, "Bearer wrong"])(
    "rejects cache pruning with invalid authorization %s",
    async (authorization) => {
      mockEnv("CRON_SECRET", "test-storage-cache-cron-secret");
      const client = setupApp({
        context,
        routes: cronPruneStoragePresignedUrlsRoutes,
      })(cronPruneStoragePresignedUrlsContract);
      const response = await accept(
        client.prune({ headers: authorization ? { authorization } : {} }),
        [401],
      );
      expect(response.body.error.code).toBe("UNAUTHORIZED");
    },
  );

  it("prunes expired cache entries while preserving unexpired entries", async () => {
    const cronSecret = "test-storage-cache-cron-secret";
    mockEnv("CRON_SECRET", cronSecret);
    const mocks = createRouteMocks(context);
    const actor = createBddApi(context).user();
    mocks.clerk.session(actor.userId, actor.orgId);

    const references = new Map<string, string>();
    const uploadedIds = new Set<string>();
    const defaultSend = context.mocks.s3.send.getMockImplementation();
    context.mocks.s3.send.mockImplementation((command: unknown) => {
      if (
        command instanceof GetObjectCommand &&
        command.input.Key?.startsWith("artifact-references/")
      ) {
        return Promise.resolve({
          Body: Readable.from([
            Buffer.from(references.get(command.input.Key) ?? ""),
          ]),
          ETag: '"reference"',
        });
      }
      if (
        command instanceof PutObjectCommand &&
        command.input.Key?.startsWith("artifact-references/")
      ) {
        references.set(command.input.Key, String(command.input.Body));
        return Promise.resolve({});
      }
      if (
        (command instanceof HeadObjectCommand ||
          command instanceof GetObjectCommand) &&
        command.input.Bucket === "test-private-artifacts"
      ) {
        const artifactId = [...uploadedIds].find((id) => {
          return command.input.Key === `private-artifacts/${id}/report.html`;
        });
        if (artifactId) {
          return Promise.resolve({
            ContentLength: 13,
            ContentType: "text/html",
            Metadata: { "artifact-id": artifactId },
            Body: Readable.from([Buffer.from("private bytes")]),
          });
        }
      }
      return defaultSend ? defaultSend(command) : Promise.resolve({});
    });
    mockUniquePresignedUrls();

    const app = setupApp({
      context,
      routes: [
        ...uploadsPrepareRoutes,
        ...uploadsCompleteRoutes,
        ...webFileUrlRoutes,
        ...cronPruneStoragePresignedUrlsRoutes,
      ],
    });
    const uploads = app(uploadsContract);
    const files = app(webFilesContract);
    const cron = app(cronPruneStoragePresignedUrlsContract);
    const userHeaders = { authorization: "Bearer clerk-session" };
    const cronHeaders = { authorization: `Bearer ${cronSecret}` };

    const uploadAndCachePrivateArtifact = async () => {
      const prepared = await accept(
        uploads.prepare({
          headers: userHeaders,
          body: {
            filename: "report.html",
            contentType: "text/html",
            size: 13,
            purpose: "artifact",
          },
        }),
        [200],
      );
      uploadedIds.add(prepared.body.id);
      await accept(
        uploads.complete({
          headers: userHeaders,
          body: { id: prepared.body.id },
        }),
        [200],
      );
      const resolved = await accept(
        files.fileUrl({
          headers: userHeaders,
          query: { file_id: prepared.body.id },
        }),
        [200],
      );
      return {
        id: prepared.body.id,
        key: `private-artifacts/${prepared.body.id}/report.html`,
        url: resolved.body.url,
        downloadUrl: resolved.body.downloadUrl,
      };
    };

    // Run in a past window so pruning never collides with parallel tests at now().
    const baseTime =
      Math.floor((nowDate().getTime() - 10 * 24 * 60 * 60 * 1000) / 1000) *
      1000;
    mockNow(baseTime);
    await uploadAndCachePrivateArtifact();

    mockNow(baseTime + 24 * 60 * 60 * 1000);
    const second = await uploadAndCachePrivateArtifact();

    mockNow(baseTime + CACHE_TTL_SECONDS * 1000 + 60_000);
    const firstPrune = await accept(
      cron.prune({ headers: cronHeaders }),
      [200],
    );
    expect(firstPrune.body).toStrictEqual({
      success: true,
      system: { pruned: 0 },
      workflowSkill: { pruned: 0 },
      readOnly: { pruned: 0 },
      presentationTemplatePreview: { pruned: 0 },
      privateArtifactPreview: { pruned: 1 },
    });

    const repeatPrune = await accept(
      cron.prune({ headers: cronHeaders }),
      [200],
    );
    expect(repeatPrune.body).toStrictEqual({
      success: true,
      system: { pruned: 0 },
      workflowSkill: { pruned: 0 },
      readOnly: { pruned: 0 },
      presentationTemplatePreview: { pruned: 0 },
      privateArtifactPreview: { pruned: 0 },
    });

    // The unexpired preview entry survives pruning and is reused without re-signing.
    const reused = await accept(
      files.fileUrl({ headers: userHeaders, query: { file_id: second.id } }),
      [200],
    );
    expect(reused.body.url).toBe(second.url);

    mockNow(baseTime + (CACHE_TTL_SECONDS + 24 * 60 * 60) * 1000 + 60_000);
    const secondPrune = await accept(
      cron.prune({ headers: cronHeaders }),
      [200],
    );
    expect(secondPrune.body).toStrictEqual({
      success: true,
      system: { pruned: 0 },
      workflowSkill: { pruned: 0 },
      readOnly: { pruned: 0 },
      presentationTemplatePreview: { pruned: 0 },
      privateArtifactPreview: { pruned: 1 },
    });
  });

  it("reuses one exact cached URL for a Connector Skill bundle", async () => {
    const scenario = await readonlyCacheScenario();
    const first = await scenario.executionInput(
      "issue the readonly storage URL",
    );
    const second = await scenario.executionInput(
      "reuse the readonly storage URL",
    );
    expect(second).toStrictEqual(first);
    const objectKey = decodeURIComponent(
      new URL(first.downloadUrl).pathname.slice(1),
    );
    expect(scenario.signedCount(objectKey)).toBe(1);
  });

  it.each([
    { remainingMs: 4 * 60 * 60 * 1000 - 1, refresh: true },
    { remainingMs: 4 * 60 * 60 * 1000, refresh: false },
    { remainingMs: 4 * 60 * 60 * 1000 + 1, refresh: false },
  ])(
    "enforces the four-hour readonly archive margin at $remainingMs ms remaining",
    async ({ remainingMs, refresh }) => {
      const scenario = await readonlyCacheScenario();
      const first = await scenario.executionInput(
        "issue the readonly archive URL",
      );
      const objectKey = decodeURIComponent(
        new URL(first.downloadUrl).pathname.slice(1),
      );
      await scenario.advance(CACHE_TTL_SECONDS * 1000 - remainingMs);
      const second = await scenario.executionInput(
        "select the archive near its lifetime boundary",
      );
      expect(second).toStrictEqual({
        ...first,
        downloadUrl: refresh
          ? expectedPresignedUrl(objectKey, 2)
          : first.downloadUrl,
      });
      expect(scenario.signedCount(objectKey)).toBe(refresh ? 2 : 1);
      if (refresh) {
        expect(context.mocks.s3.getSignedUrl).toHaveBeenCalledWith(
          expect.anything(),
          expect.objectContaining({
            input: expect.objectContaining({ Key: objectKey }),
          }),
          expect.objectContaining({ expiresIn: CACHE_TTL_SECONDS }),
        );
      }
      const third = await scenario.executionInput(
        "reuse the selected readonly archive URL",
      );
      expect(third).toStrictEqual(second);
    },
  );

  it("delivers and caches 51 Connector Skill bundles across Runner executions", async () => {
    const runFixture = await entitledDirectRunActor();
    const { actor } = runFixture;
    context.mocks.s3.send.mockResolvedValue({ ContentLength: 2048 });
    const fixtures = await readonlyConnectorSkills(
      context,
      actor,
      Array.from({ length: 51 }, (_, index) => {
        return `cache batch ${String(index)}`;
      }),
    );
    const expectedMounts = fixtures
      .map(({ name, sha256, archiveBytes }) => {
        return { name, bundle: { sha256, archiveBytes } };
      })
      .sort((left, right) => {
        return left.name.localeCompare(right.name);
      });
    const signedCount = mockUniquePresignedUrls();
    const api = createRunsApi(context);
    const createExecution = async (prompt: string) => {
      const run = await api.createThreadRun(actor, {
        prompt,
      });
      onTestFinished(async () => {
        await api.requestCancelRun(actor, run.runId, [200, 404]);
      });
      await api.heartbeatRunner(runFixture.runnerGroup);
      const execution = await api.executionInput(run.runId);
      // The post-commit cache write completes before the run is cancelled.
      await flushWaitUntilForTest();
      const mounts = execution.startupInputs.contentBundles.skills.filter(
        (mount) => {
          return expectedMounts.some((expected) => {
            return expected.name === mount.name;
          });
        },
      );
      await api.requestCancelRun(actor, run.runId, [200]);
      return [...mounts].sort((left, right) => {
        return left.name.localeCompare(right.name);
      });
    };

    const expected = await createExecution(
      "request all connector skill bundles",
    );
    expect(
      expected.map(({ name, bundle: { downloadUrl: _url, ...bundle } }) => {
        return { name, bundle };
      }),
    ).toStrictEqual(expectedMounts);
    // Object identities are observed in the URLs delivered to the Runner.
    const objectKeys = expected.map((mount) => {
      if (!mount.bundle.downloadUrl) {
        throw new Error("Expected a Runner archive URL");
      }
      const url = new URL(mount.bundle.downloadUrl);
      expect(url.origin).toBe("https://r2.example.com");
      expect(url.searchParams.get("sig")).toBe("1");
      const objectKey = decodeURIComponent(url.pathname.slice(1));
      expect(
        objectKey === `bundles/v1/${mount.bundle.sha256}.tar.gz`,
      ).toBeTruthy();
      return objectKey;
    });
    // Each authorized Connector contributes one distinct Skill name.
    expect(
      new Set(
        expected.map((mount) => {
          return mount.name;
        }),
      ).size,
    ).toBe(51);
    expect(
      objectKeys.map((objectKey) => {
        return signedCount(objectKey);
      }),
    ).toStrictEqual(
      objectKeys.map(() => {
        return 1;
      }),
    );

    // Later Runner executions return the complete same manifest and signed URLs.
    for (const prompt of [
      "use the mixed-scope storage URL cache",
      "reuse the mixed-scope storage URL cache",
    ]) {
      await expect(createExecution(prompt)).resolves.toStrictEqual(expected);
    }
    expect(
      objectKeys.map((objectKey) => {
        return signedCount(objectKey);
      }),
    ).toStrictEqual(
      objectKeys.map(() => {
        return 1;
      }),
    );
  });

  it("refreshes a hard-expired readonly archive with a new exact URL", async () => {
    const scenario = await readonlyCacheScenario();
    const first = await scenario.executionInput(
      "issue the readonly archive URL",
    );
    const objectKey = decodeURIComponent(
      new URL(first.downloadUrl).pathname.slice(1),
    );
    await scenario.advance(CACHE_TTL_SECONDS * 1000 + 60_000);
    const refreshed = await scenario.executionInput(
      "refresh the hard-expired readonly URL",
    );
    expect(refreshed).toStrictEqual({
      ...first,
      downloadUrl: expectedPresignedUrl(objectKey, 2),
    });
    expect(scenario.signedCount(objectKey)).toBe(2);
  });
});
