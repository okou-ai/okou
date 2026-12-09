import { command, computed, type Computed } from "ccstate";
import { sql } from "drizzle-orm";
import { array, object } from "zod";
import { normalizeBuildCommitSha } from "../../lib/build-info";
import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { monotonicNow, nowDate } from "../../lib/time";
import { rawSqlReadDb$ } from "../external/db";
import { recordSandboxOperations } from "../external/sandbox-op-log";
import { joinAll } from "../utils";
import type { AdmittedExecutionFacts } from "./admitted-execution-facts";
import {
  type selectExecutionContentBundles,
  signExecutionContentBundles$,
} from "./execution-content-bundle";
import {
  prepareExecutionRuntimeContext$,
  type ExecutionRuntimeResources,
} from "./execution-runtime-context";
import {
  cachedContentBundleUrlSchema,
  contentBundleUrlCacheContext$,
  contentBundleUrlCacheSnapshotSql,
  readRememberedContentBundleUrls,
  rememberContentBundleUrls,
  type ContentBundleUrlCacheSnapshot,
} from "./content-bundle-presigned-url-cache";
import {
  buildExecutionContext,
  type ExecutionPublicationRun,
} from "./run-execution-publication.service";
import {
  persistStoragePresignedUrls$,
  type StoragePresignedUrlCacheWrite,
} from "./system-storage-presigned-url-cache.service";

/** Inputs captured by the picker before durable Run admission. */
export interface DirectRunInput {
  readonly run: Omit<ExecutionPublicationRun, "isFirstRun">;
  readonly facts: AdmittedExecutionFacts;
  readonly chatThreadId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly reuseKey: string;
  readonly predecessorRunId: string | null;
}

/** Receipt from durable Thread Run admission. */
export interface AdmittedRunLaunch extends DirectRunInput {
  readonly run: ExecutionPublicationRun;
  readonly createdAt: Date;
}

export interface ExecutionBundleCacheObservation {
  readonly bundles: ReturnType<typeof selectExecutionContentBundles>;
  readonly bundleUrlCache: ContentBundleUrlCacheSnapshot;
  readonly timing: {
    readonly timestamp: string;
    readonly startedAt: number;
    readonly readyAt: number;
    readonly localMissCount: number;
  };
}

interface PreparedExecutionBundleUrls {
  readonly signed: Awaited<
    ReturnType<(typeof signExecutionContentBundles$)["write"]>
  >;
  readonly timing: ExecutionBundleCacheObservation["timing"];
  readonly readyAt: number;
}

export type ExecutionBundleUrlsRead =
  Promise<PreparedExecutionBundleUrls | null>;

export interface DirectRunCachePublication {
  readonly runId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly cacheWrites: readonly StoragePresignedUrlCacheWrite[];
  readonly bundleCacheRead: {
    readonly startedAt: string;
    readonly durationMs: number;
    readonly consumerWaitMs: number;
    readonly localMissCount: number;
    readonly signedCount: number;
    readonly signingMs: number | undefined;
    readonly urlConsumerWaitMs: number;
  };
  readonly networkPolicyPreparation: {
    readonly startedAt: string;
    readonly durationMs: number;
    readonly consumerWaitMs: number;
    readonly builtinConnectorCount: number;
  };
}

const bundleCacheRowSchema = object({
  cachedBundleUrls: array(cachedContentBundleUrlSchema),
});

export function createExecutionBundleCache(
  bundles$: Computed<
    Promise<ExecutionBundleCacheObservation["bundles"] | null>
  >,
) {
  return computed(
    async (get): Promise<ExecutionBundleCacheObservation | null> => {
      const bundles = await get(bundles$);
      if (bundles === null) {
        return null;
      }
      const cache = get(contentBundleUrlCacheContext$);
      const { rows, remaining } = readRememberedContentBundleUrls(
        cache,
        bundles.hashes,
      );
      const timestamp = nowDate().toISOString();
      const startedAt = monotonicNow();
      // The signer can handle one missing immutable URL locally. Keep the
      // shared lookup when it can amortize signing across multiple misses.
      if (remaining.length <= 1) {
        return {
          bundles,
          bundleUrlCache: { context: cache, rows },
          timing: {
            timestamp,
            startedAt,
            readyAt: startedAt,
            localMissCount: remaining.length,
          },
        };
      }
      const db = get(rawSqlReadDb$);
      const result = await db.execute(sql`SELECT
        ${contentBundleUrlCacheSnapshotSql(cache, remaining)} AS "cachedBundleUrls"`);
      const [row] = parseRawRows(bundleCacheRowSchema, result);
      if (!row) {
        throw new Error("Execution bundle cache query returned no row");
      }
      const readyAt = monotonicNow();
      rememberContentBundleUrls(cache, row.cachedBundleUrls);
      return {
        bundles,
        bundleUrlCache: {
          context: cache,
          rows: [...rows, ...row.cachedBundleUrls],
        },
        timing: {
          timestamp,
          startedAt,
          readyAt,
          localMissCount: remaining.length,
        },
      };
    },
  );
}

export const prepareExecutionBundleUrls$ = command(
  async (
    { set },
    source: Promise<ExecutionBundleCacheObservation | null>,
    signal: AbortSignal,
  ): ExecutionBundleUrlsRead => {
    const snapshot = await source;
    signal.throwIfAborted();
    if (snapshot === null) {
      return null;
    }
    const signed = await set(
      signExecutionContentBundles$,
      snapshot.bundles,
      snapshot.bundleUrlCache,
      signal,
    );
    signal.throwIfAborted();
    return { signed, timing: snapshot.timing, readyAt: monotonicNow() };
  },
);

export interface PreparedDirectRunContext {
  readonly prepared: Awaited<
    ReturnType<(typeof prepareExecutionRuntimeContext$)["write"]>
  >;
  readonly publication: PreparedExecutionBundleUrls;
}

export const prepareDirectRunContext$ = command(
  async (
    { set },
    input: DirectRunInput,
    bundleUrls: ExecutionBundleUrlsRead,
    resources: ExecutionRuntimeResources,
    signal: AbortSignal,
  ): Promise<PreparedDirectRunContext> => {
    signal.throwIfAborted();
    const [prepared, publication] = await joinAll([
      set(prepareExecutionRuntimeContext$, input, resources, signal),
      bundleUrls,
    ]);
    signal.throwIfAborted();
    if (publication === null) {
      throw new Error("Run is missing its prepared Bundle URLs");
    }
    return { prepared, publication };
  },
);

export function completeDirectRunPreparation(
  input: AdmittedRunLaunch,
  {
    prepared,
    publication,
  }: Awaited<ReturnType<(typeof prepareDirectRunContext$)["write"]>>,
) {
  const bundleCacheWaitMs = Math.max(
    0,
    publication.timing.readyAt - prepared.readyAt,
  );
  const networkPolicyWaitMs = Math.max(
    0,
    prepared.networkPolicyTiming.readyAt - prepared.readyAt,
  );
  const { run, facts } = input;
  const context = prepared.context;
  const executionContext = buildExecutionContext({
    run,
    reuseKey: input.reuseKey,
    preparedContext: context,
    networkPolicyInputs: prepared.networkPolicyInputs,
    contentBundles: publication.signed.contentBundles,
    subscriptionAccount:
      facts.modelProvider.credentialOwner === "member" &&
      facts.modelProvider.subscriptionAccountId
        ? {
            providerType: facts.modelProvider.type,
            accountId: facts.modelProvider.subscriptionAccountId,
          }
        : undefined,
  });
  return {
    cachePublication: {
      runId: run.id,
      runnerGroup: input.runnerGroup,
      profile: input.profile,
      cacheWrites: [
        ...prepared.storageCacheWrites,
        ...publication.signed.cacheWrites,
      ],
      bundleCacheRead: {
        startedAt: publication.timing.timestamp,
        durationMs: publication.timing.readyAt - publication.timing.startedAt,
        consumerWaitMs: bundleCacheWaitMs,
        localMissCount: publication.timing.localMissCount,
        signedCount: publication.signed.cacheWrites.length,
        signingMs: publication.signed.signingMs,
        urlConsumerWaitMs: Math.max(0, publication.readyAt - prepared.readyAt),
      },
      networkPolicyPreparation: {
        startedAt: prepared.networkPolicyTiming.timestamp,
        durationMs:
          prepared.networkPolicyTiming.readyAt -
          prepared.networkPolicyTiming.startedAt,
        consumerWaitMs: networkPolicyWaitMs,
        builtinConnectorCount:
          prepared.networkPolicyTiming.builtinConnectorCount,
      },
    } satisfies DirectRunCachePublication,
    executionContext,
    contextSnapshot: {
      runId: run.id,
      userId: run.userId,
      orgId: run.orgId,
      chatThreadId: run.chatThreadId,
      triggerSource: run.triggerSource,
      framework: run.framework,
      modelProvider: run.modelProvider,
      selectedModel: run.selectedModel,
      prompt: run.prompt,
      appendSystemPrompt: run.appendSystemPrompt,
      vars: run.vars,
      context: {
        ...context,
        networkPolicies: executionContext.networkPolicies,
      },
    },
  };
}

/** The pick entry owns this optional publication independently of delivery. */
export const publishDirectRunCache$ = command(
  async ({ set }, args: DirectRunCachePublication, signal: AbortSignal) => {
    const publication = await set(
      persistStoragePresignedUrls$,
      args.cacheWrites,
      signal,
    );
    const apiCommitSha = normalizeBuildCommitSha(env("GIT_COMMIT_SHA"));
    const dimensions = {
      runner_group: args.runnerGroup,
      profile: args.profile,
      ...(apiCommitSha ? { api_commit_sha: apiCommitSha } : {}),
    };
    recordSandboxOperations([
      {
        sandboxType: "runner",
        actionType: "api_dispatch_bundle_url_cache_read",
        runId: args.runId,
        durationMs: args.bundleCacheRead.durationMs,
        success: true,
        timestamp: args.bundleCacheRead.startedAt,
        dimensions: {
          ...dimensions,
          span_kind: "nested",
          bundle_cache_consumer_wait_ms: args.bundleCacheRead.consumerWaitMs,
          bundle_url_local_miss_count: args.bundleCacheRead.localMissCount,
          bundle_url_signed_count: args.bundleCacheRead.signedCount,
          bundle_url_signing_ms: args.bundleCacheRead.signingMs,
          bundle_url_consumer_wait_ms: args.bundleCacheRead.urlConsumerWaitMs,
          ...(args.bundleCacheRead.localMissCount === 1
            ? { outcome: "single_miss_local_sign" }
            : {}),
        },
      },
      {
        sandboxType: "runner",
        actionType: "api_dispatch_prepare_execution_network_policy",
        runId: args.runId,
        durationMs: args.networkPolicyPreparation.durationMs,
        success: true,
        timestamp: args.networkPolicyPreparation.startedAt,
        dimensions: {
          ...dimensions,
          span_kind: "nested",
          network_policy_consumer_wait_ms:
            args.networkPolicyPreparation.consumerWaitMs,
          network_policy_builtin_connector_count:
            args.networkPolicyPreparation.builtinConnectorCount,
        },
      },
      {
        sandboxType: "runner",
        actionType: "api_dispatch_presigned_url_cache_write",
        runId: args.runId,
        durationMs: publication.durationMs,
        success: publication.status !== "error",
        timestamp: nowDate().toISOString(),
        dimensions: {
          ...dimensions,
          span_kind: "background",
          cache_write_status: publication.status,
          cache_entry_count: new Set(
            args.cacheWrites.map((value) => {
              return value.cacheKey;
            }),
          ).size,
        },
      },
    ]);
    return publication;
  },
);
