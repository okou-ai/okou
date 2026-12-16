import { command } from "ccstate";

import { env } from "../../lib/env";
import { generateArtifactPreviewUrl$ } from "../external/s3";
import {
  privateArtifactPreviewPresignedUrlCacheKey,
  resolvePrivateArtifactPreviewPresignedUrls$,
  type PrivateArtifactPreviewPresignedUrlRequest,
} from "./system-storage-presigned-url-cache.service";

export interface ArtifactPreviewUrlTarget {
  readonly bucket: string;
  readonly key: string;
}

export function artifactPreviewUrlKey(
  target: ArtifactPreviewUrlTarget,
): string {
  return privateArtifactPreviewPresignedUrlCacheKey({
    bucket: target.bucket,
    objectKey: target.key,
  });
}

/** Call only after resolving the viewer's current access to every object. */
export const resolveArtifactPreviewUrls$ = command(
  async (
    { set },
    args: {
      readonly targets: readonly ArtifactPreviewUrlTarget[];
      readonly signingDate: Date;
    },
    signal: AbortSignal,
  ): Promise<
    ReadonlyMap<string, { readonly url: string; readonly expiresAt: string }>
  > => {
    const resolved = new Map<
      string,
      { readonly url: string; readonly expiresAt: string }
    >();
    if (args.targets.length === 0) {
      return resolved;
    }
    const privateBucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
    const privateRequests: PrivateArtifactPreviewPresignedUrlRequest[] = [];
    const directTargets: ArtifactPreviewUrlTarget[] = [];
    const seenDirect = new Set<string>();
    for (const target of args.targets) {
      if (target.bucket === privateBucket) {
        privateRequests.push({ bucket: target.bucket, objectKey: target.key });
      } else {
        const cacheKey = artifactPreviewUrlKey(target);
        if (!seenDirect.has(cacheKey)) {
          seenDirect.add(cacheKey);
          directTargets.push(target);
        }
      }
    }
    if (privateRequests.length > 0) {
      const cached = await set(
        resolvePrivateArtifactPreviewPresignedUrls$,
        { requests: privateRequests, issuedAt: args.signingDate },
        signal,
      );
      signal.throwIfAborted();
      for (const [cacheKey, value] of cached) {
        resolved.set(cacheKey, {
          url: value.url,
          expiresAt: value.expiresAt.toISOString(),
        });
      }
    }
    if (directTargets.length > 0) {
      const generated = await Promise.all(
        directTargets.map(async (target) => {
          const preview = await set(
            generateArtifactPreviewUrl$,
            target.bucket,
            target.key,
            { signingDate: args.signingDate },
            signal,
          );
          return [artifactPreviewUrlKey(target), preview] as const;
        }),
      );
      signal.throwIfAborted();
      for (const [cacheKey, preview] of generated) {
        resolved.set(cacheKey, preview);
      }
    }
    return resolved;
  },
);

/** Call only after resolving the viewer's current access to this object. */
export const resolveArtifactPreviewUrl$ = command(
  async (
    { set },
    args: {
      readonly bucket: string;
      readonly key: string;
      readonly signingDate: Date;
    },
    signal: AbortSignal,
  ): Promise<{ readonly url: string; readonly expiresAt: string }> => {
    if (args.bucket !== env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")) {
      const preview = await set(
        generateArtifactPreviewUrl$,
        args.bucket,
        args.key,
        { signingDate: args.signingDate },
        signal,
      );
      signal.throwIfAborted();
      return preview;
    }

    const request: PrivateArtifactPreviewPresignedUrlRequest = {
      bucket: args.bucket,
      objectKey: args.key,
    };
    const results = await set(
      resolvePrivateArtifactPreviewPresignedUrls$,
      {
        requests: [request],
        issuedAt: args.signingDate,
      },
      signal,
    );
    signal.throwIfAborted();
    const result = results.get(
      privateArtifactPreviewPresignedUrlCacheKey(request),
    );
    if (!result) {
      throw new Error("Private artifact preview URL was not resolved");
    }
    return { url: result.url, expiresAt: result.expiresAt.toISOString() };
  },
);
