import type { ExecutionContext } from "@okouai/api-contracts/contracts/runners";
import { command } from "ccstate";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { contentBundleKey } from "@okouai/core/content-bundle";
import { monotonicNow, nowDate } from "../../lib/time";
import { signContentBundleGetUrls$ } from "../external/s3";
import type { CapturedExecutionPackages } from "./execution-workflow-selection";

const SIGNING_BUCKET_MS = 24 * 60 * 60 * 1000;

export function selectExecutionContentBundles(
  packages: CapturedExecutionPackages,
) {
  const instructions = packages.instructionsBundle;
  const skills = packages.workflows;
  const hashes = [
    ...new Set([
      instructions.sha256,
      ...skills.map(({ contentBundle }) => {
        return contentBundle.sha256;
      }),
    ]),
  ];
  return {
    instructions,
    skills,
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
      readonly signedCount: number;
    };
    readonly signingMs: number;
  }> => {
    signal.throwIfAborted();
    const clock = nowDate();
    const startedAt = monotonicNow();
    // The 48-hour lifetime leaves at least 24 hours in every UTC bucket.
    const signingAt =
      Math.floor(clock.getTime() / SIGNING_BUCKET_MS) * SIGNING_BUCKET_MS;
    const readyAt = monotonicNow();
    const signed = await set(
      signContentBundleGetUrls$,
      bundles.hashes.map(contentBundleKey),
      new Date(signingAt),
      signal,
    );
    signal.throwIfAborted();
    const signingMs = monotonicNow() - readyAt;
    const urls = new Map(
      bundles.hashes.map((hash, index) => {
        return [hash, signed[index]] as const;
      }),
    );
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
      },
      timing: {
        timestamp: clock.toISOString(),
        startedAt,
        readyAt,
        signedCount: bundles.hashes.length,
      },
      signingMs,
    };
  },
);
