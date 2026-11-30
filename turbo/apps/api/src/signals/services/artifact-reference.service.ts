import { command } from "ccstate";
import {
  discriminatedUnion,
  literal,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import { linkLayoutSegmentSchema } from "@okouai/api-contracts/contracts/link-layout";
import {
  artifactShareTargetSchema,
  type ArtifactShareTarget,
} from "@okouai/api-contracts/contracts/artifact-shares";
import { env } from "../../lib/env";
import { artifactHash } from "../../lib/file-url";
import {
  artifactStorageReadError,
  readArtifactSharePolicyObject,
  writeArtifactSharePolicyObject,
} from "../external/s3";
import { settle } from "../utils";

const sharedThreadReferenceSchema = object({
  version: literal(3),
  threadId: uuid(),
  // Persisted link-layout segment of the shared conversation.
  publicBrand: linkLayoutSegmentSchema,
  publicToken: string().regex(/^(?:[a-z0-9]{10}|[a-f0-9]{24})$/u),
  target: artifactShareTargetSchema,
  previewPath: string()
    .refine((value) => {
      return (
        value.startsWith("/") &&
        !value.startsWith("//") &&
        !value.includes("\\") &&
        !value.includes("#") &&
        URL.canParse(value, "https://preview.invalid") &&
        new URL(value, "https://preview.invalid").origin ===
          "https://preview.invalid"
      );
    }, "Expected an isolated preview path")
    .optional(),
});

export type SharedThreadArtifactReference = zInfer<
  typeof sharedThreadReferenceSchema
>;

const referenceRecordSchema = discriminatedUnion("version", [
  // Previously copied organization links keep following their share policy.
  object({ version: literal(1), shareId: uuid() }),
  object({ version: literal(2), target: artifactShareTargetSchema }),
  sharedThreadReferenceSchema,
]);

export type ArtifactReferenceRecord = zInfer<typeof referenceRecordSchema>;

function referenceBucket(): string {
  const bucket = env("R2_HOSTED_SITES_BUCKET_NAME");
  if (!bucket) {
    throw new Error("Artifact reference storage is not configured");
  }
  return bucket;
}

function referenceKey(reference: string): string {
  return `artifact-references/${reference}.json`;
}

/** Immutable identity only; callers must authorize the recorded target. */
export const artifactReferenceRecord$ = command(
  async ({ get }, reference: string, signal: AbortSignal) => {
    const stored = await settle(
      get(
        readArtifactSharePolicyObject(
          referenceBucket(),
          referenceKey(reference),
          signal,
        ),
      ),
      signal,
    );
    if (!stored.ok) {
      if (stored.error instanceof Error && stored.error.name === "NoSuchKey") {
        return null;
      }
      throw artifactStorageReadError(stored.error, "read_artifact_reference");
    }
    return referenceRecordSchema.parse(
      JSON.parse(stored.value.buffer.toString("utf8")),
    );
  },
);

/** Deterministic candidates and conditional creation make retries stable. */
export const allocateArtifactReference$ = command(
  async ({ get, set }, target: ArtifactShareTarget, signal: AbortSignal) => {
    for (let attempt = 0; attempt < 10; attempt += 1) {
      const reference = artifactHash(target.id, `${target.kind}:${attempt}`);
      const written = await settle(
        get(
          writeArtifactSharePolicyObject(
            referenceBucket(),
            referenceKey(reference),
            JSON.stringify({ version: 2, target }),
            null,
            signal,
          ),
        ),
        signal,
      );
      if (written.ok) {
        return reference;
      }
      if (
        !(written.error instanceof Error) ||
        written.error.name !== "PreconditionFailed"
      ) {
        throw written.error;
      }
      const existing = await set(artifactReferenceRecord$, reference, signal);
      signal.throwIfAborted();
      if (
        existing?.version === 2 &&
        existing.target.kind === target.kind &&
        existing.target.id === target.id
      ) {
        return reference;
      }
    }
    throw new Error("Unable to allocate a unique artifact reference");
  },
);

/** A snapshot reference is independent of the original artifact's grant. */
export const allocateSharedThreadArtifactReference$ = command(
  async (
    { get, set },
    snapshot: Omit<SharedThreadArtifactReference, "version">,
    signal: AbortSignal,
  ) => {
    const record = sharedThreadReferenceSchema.parse({
      version: 3,
      ...snapshot,
    });
    for (let attempt = 0; attempt < 10; attempt += 1) {
      const reference = artifactHash(
        snapshot.threadId,
        `snapshot:${snapshot.publicBrand}:${snapshot.publicToken}:${snapshot.target.kind}:${snapshot.target.id}:${snapshot.previewPath ?? ""}:${attempt}`,
      );
      const written = await settle(
        get(
          writeArtifactSharePolicyObject(
            referenceBucket(),
            referenceKey(reference),
            JSON.stringify(record),
            null,
            signal,
          ),
        ),
        signal,
      );
      if (written.ok) {
        return reference;
      }
      if (
        !(written.error instanceof Error) ||
        written.error.name !== "PreconditionFailed"
      ) {
        throw written.error;
      }
      const existing = await set(artifactReferenceRecord$, reference, signal);
      signal.throwIfAborted();
      if (
        existing?.version === 3 &&
        existing.threadId === snapshot.threadId &&
        existing.publicBrand === snapshot.publicBrand &&
        existing.publicToken === snapshot.publicToken &&
        existing.target.kind === snapshot.target.kind &&
        existing.target.id === snapshot.target.id &&
        existing.previewPath === snapshot.previewPath
      ) {
        return reference;
      }
    }
    throw new Error("Unable to allocate a unique snapshot artifact reference");
  },
);
