import type { SessionBackupRequest } from "@okouai/api-contracts/contracts/runner-session-backups";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { notFound } from "../../lib/error";
import {
  generatePresignedPutUrl,
  s3MetadataHeaders,
  s3ObjectHead,
  signPresignedGetUrl$,
} from "../external/s3";
import {
  resolveSessionBackupTarget$,
  type SessionBackupTarget,
} from "./session-backup-access.service";

const GRANT_SECONDS = 60;
const CONTENT_TYPE = "application/zstd";
const unavailable = notFound("Session backup unavailable");
const exists = { status: 200, body: { action: "exists" } } as const;

// DB cascade revokes new grants on Thread deletion; R2 lifecycle expires
// orphaned objects and recreated Threads overwrite them via If-Match.
function sessionBackupKey(target: SessionBackupTarget) {
  return `session-backups/${target.orgId}/${target.userId}/${target.threadId.toLowerCase()}.tar.zst`;
}

type Upload = Extract<SessionBackupRequest, { action: "upload" }>;

const upload$ = command(
  async (
    { get },
    input: Upload,
    target: SessionBackupTarget,
    signal: AbortSignal,
  ) => {
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = sessionBackupKey(target);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    const expectedEtag =
      head.kind === "missing" ? null : head.etag || undefined;
    if (expectedEtag === undefined) {
      return unavailable;
    }
    if (
      head.kind === "found" &&
      head.metadata["source-run-id"] === target.sourceRunId
    ) {
      return exists;
    }
    const checksumSha256 = Buffer.from(input.sha256, "hex").toString("base64");
    const metadata = {
      "source-run-id": target.sourceRunId,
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

export const accessSessionBackup$ = command(
  async ({ get, set }, input: SessionBackupRequest, signal: AbortSignal) => {
    const target = await set(resolveSessionBackupTarget$, input, signal);
    if (!target) {
      return unavailable;
    }
    if (input.action === "upload") {
      return set(upload$, input, target, signal);
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = sessionBackupKey(target);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    if (
      head.kind === "missing" ||
      !head.etag ||
      head.metadata["source-run-id"] !== target.sourceRunId
    ) {
      return unavailable;
    }
    const etag = head.etag;
    // Bind If-Match into the signature. A grant cannot follow the fixed
    // key to a different Session backup if the object changes before download.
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
