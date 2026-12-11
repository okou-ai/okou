import type { ExecutionContext } from "@okouai/api-contracts/contracts/runners";
import { command } from "ccstate";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { contentBundleKey } from "@okouai/core/content-bundle";
import { env, envSingleton } from "../../lib/env";
import { monotonicNow, nowDate } from "../../lib/time";
import { signContentBundleGetUrls$ } from "../external/s3";
import type {
  CapturedExecutionPackages,
  ExecutionPackageMounts,
} from "./execution-workflow-selection";

const RECENT_URL_LIMIT = 2048;
const SIGNING_BUCKET_MS = 24 * 60 * 60 * 1000;

// Only completed signatures for already selected immutable bundles are shared.
const contentBundleUrlCache = envSingleton(() => {
  return {
    bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
    recent: new Map<string, string>(),
  };
});

export function selectExecutionContentBundles(
  packages: CapturedExecutionPackages,
  context: ExecutionPackageMounts,
) {
  const workflowNames = new Set(
    packages.workflows.map(({ name }) => {
      return name;
    }),
  );
  const instructions = packages.instructionsBundle;
  const preparedSkills = context.seedSkillBundles.filter(({ name }) => {
    return !workflowNames.has(name);
  });
  const skills = [...packages.workflows, ...preparedSkills];
  const templates = context.templateGuidanceBundles;
  const hashes = [
    ...new Set([
      instructions.sha256,
      ...skills.map(({ contentBundle }) => {
        return contentBundle.sha256;
      }),
      ...templates.map(({ sha256 }) => {
        return sha256;
      }),
    ]),
  ];
  return {
    instructions,
    skills,
    templates,
    hashes,
  };
}

/** Share URLs across references to identical archives. */
export const signExecutionContentBundles$ = command(
  async (
    { set },
    bundles: ReturnType<typeof selectExecutionContentBundles>,
    signal: AbortSignal,
  ): Promise<{
    readonly contentBundles: ExecutionContext["startupInputs"]["contentBundles"];
    readonly timing: {
      readonly timestamp: string;
      readonly startedAt: number;
      readonly readyAt: number;
      readonly localMissCount: number;
    };
    readonly signingMs: number | undefined;
  }> => {
    signal.throwIfAborted();
    const { bucket, recent } = contentBundleUrlCache();
    const clock = nowDate();
    const startedAt = monotonicNow();
    // The SDK's 48-hour lifetime leaves at least 24 hours in every UTC bucket.
    const signingAt =
      Math.floor(clock.getTime() / SIGNING_BUCKET_MS) * SIGNING_BUCKET_MS;
    const prefix = `${signingAt}:`;
    const urls = new Map<string, string>();
    const missing: string[] = [];
    for (const hash of bundles.hashes) {
      const key = prefix + hash;
      const cached = recent.get(key);
      if (cached === undefined) {
        missing.push(hash);
      } else {
        recent.delete(key);
        recent.set(key, cached);
        urls.set(hash, cached);
      }
    }
    const readyAt = monotonicNow();
    let signingMs: number | undefined;
    if (missing.length > 0) {
      const signed = await set(
        signContentBundleGetUrls$,
        bucket,
        missing.map(contentBundleKey),
        new Date(signingAt),
        signal,
      );
      signal.throwIfAborted();
      signingMs = monotonicNow() - readyAt;
      for (const [index, hash] of missing.entries()) {
        const url = signed[index];
        if (url === undefined) {
          throw new Error("Execution Content Bundle URL is missing");
        }
        urls.set(hash, url);
        recent.set(prefix + hash, url);
      }
      for (const key of recent.keys()) {
        if (recent.size <= RECENT_URL_LIMIT) {
          break;
        }
        recent.delete(key);
      }
    }
    const withDownloadUrl = <T extends ContentBundle>(reference: T) => {
      const url = urls.get(reference.sha256);
      if (!url) {
        throw new Error("Execution Content Bundle URL is missing");
      }
      return { ...reference, downloadUrl: url };
    };
    return {
      contentBundles: {
        format: "tar-gzip-v1",
        instructions: withDownloadUrl(bundles.instructions),
        skills: bundles.skills.map(({ name, contentBundle }) => {
          return { name, bundle: withDownloadUrl(contentBundle) };
        }),
        ...(bundles.templates.length > 0
          ? { templates: bundles.templates.map(withDownloadUrl) }
          : {}),
      },
      timing: {
        timestamp: clock.toISOString(),
        startedAt,
        readyAt,
        localMissCount: missing.length,
      },
      signingMs,
    };
  },
);
