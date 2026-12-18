import {
  homeBackupKindSchema,
  type HomeBackupRequest,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { notFound } from "../../lib/error";
import {
  deleteS3Objects,
  generatePresignedPutUrl,
  s3MetadataHeaders,
  s3ObjectHead,
  signPresignedGetUrl$,
  type S3ObjectHead,
} from "../external/s3";
import {
  resolveHomeBackupTarget$,
  type HomeBackupTarget,
} from "./home-backup-access.service";

const GRANT_SECONDS = 60;
const CONTENT_TYPE = "application/zstd";
const unavailable = notFound("Home backup unavailable");
const exists = { status: 200, body: { action: "exists" } } as const;

type BackupOwner = Pick<HomeBackupTarget, "userId" | "orgId" | "threadId">;

function homeKey(owner: BackupOwner) {
  return `home-backups/${owner.orgId}/${owner.userId}/${owner.threadId.toLowerCase()}.tar.zst`;
}

// Only Thread deletion removes the shared key. R2 lifecycle expires leftovers.
export const deleteThreadHomeBackup$ = command(
  async ({ get }, owner: BackupOwner, signal: AbortSignal) => {
    await get(
      deleteS3Objects(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        [homeKey(owner)],
        signal,
      ),
    );
  },
);

type Upload = Extract<HomeBackupRequest, { action: "upload" }>;

// A full backup strictly satisfies a session-only fallback for the same Run.
// Upgrading an existing session-only backup to full is allowed via If-Match.
function backupSatisfied(
  head: S3ObjectHead,
  sourceRunId: string,
  kind: Upload["kind"],
): boolean {
  if (head.kind !== "found" || head.metadata["source-run-id"] !== sourceRunId) {
    return false;
  }
  const stored = head.metadata["backup-kind"];
  return stored === kind || stored === "full";
}

const upload$ = command(
  async (
    { get },
    input: Upload,
    target: HomeBackupTarget,
    signal: AbortSignal,
  ) => {
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(target);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    const expectedEtag =
      head.kind === "missing" ? null : head.etag || undefined;
    if (expectedEtag === undefined) {
      return unavailable;
    }
    if (backupSatisfied(head, target.sourceRunId, input.kind)) {
      return exists;
    }
    const checksumSha256 = Buffer.from(input.sha256, "hex").toString("base64");
    const metadata = {
      "source-run-id": target.sourceRunId,
      "backup-kind": input.kind,
    };
    // Pin the observed ETag (or absence) into the presigned PutObject URL.
    // R2 evaluates If-Match / If-None-Match atomically on write.
    const url = await get(
      generatePresignedPutUrl(
        bucket,
        key,
        CONTENT_TYPE,
        {
          metadata,
          contentLength: input.bytes,
          expiresInSeconds: GRANT_SECONDS,
          checksumSha256,
          expectedEtag,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        action: input.action,
        url,
        headers: {
          "content-type": CONTENT_TYPE,
          "content-length": String(input.bytes),
          "x-amz-checksum-sha256": checksumSha256,
          ...(expectedEtag === null
            ? { "if-none-match": "*" }
            : { "if-match": expectedEtag }),
          ...s3MetadataHeaders(metadata),
        },
      },
    };
  },
);

export const accessHomeBackup$ = command(
  async ({ get, set }, input: HomeBackupRequest, signal: AbortSignal) => {
    const target = await set(resolveHomeBackupTarget$, input, signal);
    if (!target) {
      return unavailable;
    }
    if (input.action === "upload") {
      return set(upload$, input, target, signal);
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(target);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    if (
      head.kind === "missing" ||
      !head.etag ||
      head.metadata["source-run-id"] !== target.sourceRunId ||
      !homeBackupKindSchema.safeParse(head.metadata["backup-kind"]).success
    ) {
      return unavailable;
    }
    const etag = head.etag;
    // Bind If-Match into the signature. A grant cannot follow the fixed
    // key to a different Home if the object changes before download.
    const url = await set(signPresignedGetUrl$, {
      bucket,
      key,
      ifMatch: etag,
      publicEndpoint: true,
      expiresInSeconds: GRANT_SECONDS,
      responseCacheControl: "private, no-store",
    });
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        action: input.action,
        metadata: { sourceRunId: target.sourceRunId },
        url,
        headers: { "if-match": etag },
      },
    };
  },
);
