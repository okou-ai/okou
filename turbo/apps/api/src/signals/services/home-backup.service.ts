import { createHash, randomUUID } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { and, eq } from "drizzle-orm";
import {
  homeBackupManifestSchema,
  type HomeBackupManifest,
  type HomeBackupRequest,
  type HomeBackupScope,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { conflict, notFound } from "../../lib/error";
import { db$ } from "../external/db";
import {
  deleteS3Objects$,
  downloadS3BufferWithMaxBytes$,
  generatePresignedPutUrl,
  isS3NotFoundError,
  isS3PreconditionFailedError,
  listS3ObjectsPage,
  putS3Object$,
  s3MetadataHeaders,
  s3ObjectHead,
  S3ObjectSizeLimitError,
  signPresignedGetUrl$,
} from "../external/s3";
import { safeJsonParse, settle } from "../utils";
import { resolveHomeBackupScope$ } from "./home-backup-access.service";
import { sharedThreadMember$ } from "./shared-thread-access.service";

const GRANT_SECONDS = 60;
const CONTENT_TYPE = "application/zstd";
const unavailable = notFound("Home backup unavailable");

function threadPrefix(owner: {
  orgId: string;
  userId: string;
  threadId: string;
}) {
  return `home-backups/v1/${owner.orgId}/${owner.userId}/${owner.threadId.toLowerCase()}/`;
}

function generationPrefix(scope: HomeBackupScope) {
  return `${threadPrefix(scope)}${scope.sourceRunId}/`;
}

type Attempt = Omit<HomeBackupManifest, "etag">;

function archiveKey(attempt: Attempt) {
  return `${generationPrefix(attempt.scope)}${attempt.attemptId}.tar.zst`;
}

// Both inputs have passed through the strict, ordered v1 schemas. The signed
// metadata binds even the fields R2 cannot check (e.g. the unpacked digest).
function attemptMetadata({ version, scope, attemptId, archive }: Attempt) {
  const binding = JSON.stringify({ version, scope, attemptId, archive });
  return { "home-backup": createHash("sha256").update(binding).digest("hex") };
}

const verifyUpload$ = command(
  async ({ get }, attempt: Attempt, signal: AbortSignal) => {
    const head = await get(
      s3ObjectHead(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        archiveKey(attempt),
        undefined,
        signal,
      ),
    );
    signal.throwIfAborted();
    if (
      head.kind === "missing" ||
      !head.etag ||
      head.contentLength !== attempt.archive.compressedBytes ||
      head.metadata["home-backup"] !== attemptMetadata(attempt)["home-backup"]
    ) {
      return null;
    }
    return head.etag;
  },
);

const readManifest$ = command(
  async ({ set }, scope: HomeBackupScope, signal: AbortSignal) => {
    const result = await settle(
      set(
        downloadS3BufferWithMaxBytes$,
        {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: `${generationPrefix(scope)}manifest.json`,
          maxBytes: 8192,
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (
        isS3NotFoundError(result.error) ||
        result.error instanceof S3ObjectSizeLimitError
      ) {
        return null;
      }
      throw result.error;
    }
    const parsed = homeBackupManifestSchema.safeParse(
      safeJsonParse(result.value.toString("utf8")),
    );
    return parsed.success && isDeepStrictEqual(parsed.data.scope, scope)
      ? parsed.data
      : null;
  },
);

const currentMember$ = command(
  async ({ set }, scope: HomeBackupScope, signal: AbortSignal) => {
    const member = await set(
      sharedThreadMember$,
      scope.orgId,
      scope.userId,
      signal,
    );
    return member?.organization.id === scope.orgId;
  },
);

// Re-read the assignment after external I/O. A Thread can be deleted
// or gain a newer terminal Run while a grant is being prepared.
const stillAssigned$ = command(
  async (
    { set },
    input: HomeBackupRequest,
    scope: HomeBackupScope,
    signal: AbortSignal,
  ) => {
    return isDeepStrictEqual(
      scope,
      await set(resolveHomeBackupScope$, input, signal),
    );
  },
);

const commit$ = command(
  async (
    { get, set },
    input: Extract<HomeBackupRequest, { action: "commit" }>,
    scope: HomeBackupScope,
    signal: AbortSignal,
  ) => {
    const attempt: Attempt = {
      version: 1,
      scope,
      attemptId: input.attemptId,
      archive: input.archive,
    };
    const etag = await set(verifyUpload$, attempt, signal);
    if (!etag || !(await set(stillAssigned$, input, scope, signal))) {
      return unavailable;
    }
    const manifest: HomeBackupManifest = { ...attempt, etag };
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = `${generationPrefix(scope)}manifest.json`;
    const publication = await settle(
      set(
        putS3Object$,
        {
          bucket,
          key,
          body: JSON.stringify(manifest),
          contentType: "application/json",
          ifNoneMatch: "*",
        },
        signal,
      ),
      signal,
    );
    if (!publication.ok) {
      if (!isS3PreconditionFailedError(publication.error)) {
        throw publication.error;
      }
      const winner = await set(readManifest$, scope, signal);
      if (!isDeepStrictEqual(winner, manifest)) {
        return conflict("Different Home backup already committed");
      }
    }

    // Deletion can purge the prefix while the PUT is in flight. A lost
    // heartbeat alone cannot invalidate a winner acknowledged by a retry.
    const authorized = await set(currentMember$, scope, signal);
    if (!(await set(stillAssigned$, input, scope, signal))) {
      if (publication.ok) {
        const [current] = await get(db$)
          .select({ id: lastThreadRunMeta.lastRunId })
          .from(lastThreadRunMeta)
          .where(
            and(
              eq(lastThreadRunMeta.chatThreadId, scope.threadId),
              eq(lastThreadRunMeta.lastRunId, scope.sourceRunId),
            ),
          );
        signal.throwIfAborted();
        if (!current) {
          await set(deleteS3Objects$, bucket, [key], signal);
        }
      }
      return unavailable;
    }
    if (!authorized) {
      return unavailable;
    }
    return {
      status: 200 as const,
      body: { action: input.action, attemptId: input.attemptId },
    };
  },
);

export const accessHomeBackup$ = command(
  async ({ get, set }, input: HomeBackupRequest, signal: AbortSignal) => {
    const scope = await set(resolveHomeBackupScope$, input, signal);
    if (!scope || !(await set(currentMember$, scope, signal))) {
      return unavailable;
    }
    if (input.action === "commit") {
      return set(commit$, input, scope, signal);
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    if (input.action === "read") {
      const manifest = await set(readManifest$, scope, signal);
      if (
        !manifest ||
        manifest.archive.framework !== input.framework ||
        (await set(verifyUpload$, manifest, signal)) !== manifest.etag
      ) {
        return unavailable;
      }
      const url = await set(signPresignedGetUrl$, {
        bucket,
        key: archiveKey(manifest),
        publicEndpoint: true,
        expiresInSeconds: GRANT_SECONDS,
        responseCacheControl: "private, no-store",
      });
      signal.throwIfAborted();
      if (!(await set(stillAssigned$, input, scope, signal))) {
        return unavailable;
      }
      return {
        status: 200 as const,
        body: { action: input.action, manifest, url },
      };
    }

    const attemptId = randomUUID();
    const { archive } = input;
    const attempt: Attempt = { version: 1, scope, attemptId, archive };
    const immutableChecksum = Buffer.from(
      archive.compressedSha256,
      "hex",
    ).toString("base64");
    const metadata = attemptMetadata(attempt);
    const url = await get(
      generatePresignedPutUrl(
        bucket,
        archiveKey(attempt),
        CONTENT_TYPE,
        {
          contentLength: archive.compressedBytes,
          immutableChecksum,
          metadata,
          expiresInSeconds: GRANT_SECONDS,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (!(await set(stillAssigned$, input, scope, signal))) {
      return unavailable;
    }
    const headers = {
      ...s3MetadataHeaders(metadata),
      "content-type": CONTENT_TYPE,
      "content-length": String(archive.compressedBytes),
      "if-none-match": "*",
      "x-amz-checksum-sha256": immutableChecksum,
    };
    return {
      status: 200 as const,
      body: { action: input.action, attemptId, url, headers },
    };
  },
);

export const purgeThreadHomeBackups$ = command(
  async (
    { get, set },
    owner: Pick<HomeBackupScope, "userId" | "orgId" | "threadId">,
    signal: AbortSignal,
  ) => {
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const prefix = threadPrefix(owner);
    let cursor: string | undefined;
    do {
      const page = await get(
        listS3ObjectsPage(bucket, prefix, 1000, cursor, signal),
      );
      signal.throwIfAborted();
      await set(
        deleteS3Objects$,
        bucket,
        page.objects.map((item) => {
          return item.key;
        }),
        signal,
      );
      cursor = page.isTruncated ? page.objects.at(-1)?.key : undefined;
    } while (cursor);
  },
);
