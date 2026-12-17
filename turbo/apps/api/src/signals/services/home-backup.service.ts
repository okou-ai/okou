import { createHash } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import {
  homeBackupScopeSchema,
  type HomeBackupRequest,
  type HomeBackupScope,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { number, object, string } from "zod";
import { env } from "../../lib/env";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { signJsonToken, verifyJsonToken } from "../../lib/signed-token";
import { db$ } from "../external/db";
import {
  abortMultipartS3Upload,
  completeMultipartS3Upload,
  createMultipartS3Upload,
  deleteS3Objects,
  generatePresignedUploadPartUrl,
  isS3NotFoundError,
  isS3PreconditionFailedError,
  s3ObjectHead,
  signPresignedGetUrl$,
  type S3ObjectHead,
} from "../external/s3";
import { settle } from "../utils";
import { resolveHomeBackupScope$ } from "./home-backup-access.service";
import { sharedThreadMember$ } from "./shared-thread-access.service";

const GRANT_SECONDS = 60;
const uploadDomain = Object.freeze({ domainPrefix: "home-backup-upload-v1:" });
const unavailable = notFound("Home backup unavailable");
const changed = conflict("Home backup has changed");

type Owner = Pick<HomeBackupScope, "userId" | "orgId" | "threadId">;
function homeKey(owner: Owner) {
  return `home-backups/${owner.orgId}/${owner.userId}/${owner.threadId.toLowerCase()}.tar.zst`;
}

export const deleteThreadHomeBackup$ = command(
  async ({ get }, owner: Owner, signal: AbortSignal) => {
    await get(
      deleteS3Objects(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        [homeKey(owner)],
        signal,
      ),
    );
  },
);

// R2 only exposes the metadata of an upload after completion. Carry its
// binding through the Runner so an old upload ID cannot be relabelled.
const uploadSchema = object({
  uploadId: string().min(1),
  partCount: number().int().positive(),
  scope: homeBackupScopeSchema,
});

function homeEtag(head: S3ObjectHead, sourceRunId: string) {
  return head.kind === "found" && head.metadata["source-run-id"] === sourceRunId
    ? head.etag
    : undefined;
}

// R2 hashes the binary part digests, even for a one-part multipart upload.
// https://developers.cloudflare.com/r2/objects/upload-objects/#etags
function multipartEtag(partEtags: readonly string[]) {
  const hash = createHash("md5");
  for (const etag of partEtags) {
    hash.update(etag.slice(1, -1), "hex");
  }
  return `"${hash.digest("hex")}-${partEtags.length}"`;
}

// The initial assignment scopes private metadata reads. Check membership
// after storage I/O, then re-read the assignment in case the Thread changed
// during the Clerk request. Only then complete an upload or release a URL.
const stillAuthorized$ = command(
  async (
    { set },
    input: HomeBackupRequest,
    scope: HomeBackupScope,
    signal: AbortSignal,
  ) => {
    const member = await set(
      sharedThreadMember$,
      scope.orgId,
      scope.userId,
      signal,
    );
    return (
      member?.organization.id === scope.orgId &&
      isDeepStrictEqual(
        scope,
        await set(resolveHomeBackupScope$, input, signal),
      )
    );
  },
);

type Prepare = Extract<HomeBackupRequest, { action: "prepare" }>;

function validParts({ parts }: Prepare) {
  const first = parts[0];
  const last = parts.at(-1);
  if (!first || !last) {
    return false;
  }
  if (parts.length === 1) {
    return true;
  }
  const size = first.bytes;
  return (
    size >= 5 * 1024 * 1024 &&
    last.bytes <= size &&
    parts.slice(0, -1).every((part) => {
      return part.bytes === size;
    })
  );
}

const prepare$ = command(
  async (
    { get, set },
    input: Prepare,
    scope: HomeBackupScope,
    signal: AbortSignal,
  ) => {
    if (!validParts(input)) {
      return badRequestMessage("Invalid Home backup parts");
    }
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(scope);
    const uploadId = await get(
      createMultipartS3Upload(
        bucket,
        key,
        "application/zstd",
        { "source-run-id": scope.sourceRunId },
        signal,
      ),
    );
    signal.throwIfAborted();
    const parts: { url: string; headers: Record<string, string> }[] = [];
    for (const part of input.parts) {
      const checksumSha256 = Buffer.from(part.sha256, "hex").toString("base64");
      const url = await get(
        generatePresignedUploadPartUrl(
          bucket,
          key,
          uploadId,
          parts.length + 1,
          {
            expiresInSeconds: GRANT_SECONDS,
            contentLength: part.bytes,
            checksumSha256,
          },
        ),
      );
      signal.throwIfAborted();
      parts.push({
        url,
        headers: {
          "content-length": String(part.bytes),
          "x-amz-checksum-sha256": checksumSha256,
        },
      });
    }
    if (!(await set(stillAuthorized$, input, scope, signal))) {
      await get(abortMultipartS3Upload(bucket, key, uploadId, signal));
      signal.throwIfAborted();
      return unavailable;
    }
    return {
      status: 200 as const,
      body: {
        action: input.action,
        uploadToken: signJsonToken(
          { uploadId, partCount: parts.length, scope },
          uploadDomain,
        ),
        parts,
      },
    };
  },
);

function verifyUpload(
  input: Extract<HomeBackupRequest, { action: "commit" }>,
  scope: HomeBackupScope,
) {
  const upload = verifyJsonToken(input.uploadToken, uploadSchema, uploadDomain);
  return upload &&
    upload.partCount === input.partEtags.length &&
    isDeepStrictEqual(upload.scope, scope)
    ? upload
    : null;
}

const commit$ = command(
  async (
    { get, set },
    input: Extract<HomeBackupRequest, { action: "commit" }>,
    scope: HomeBackupScope,
    signal: AbortSignal,
  ) => {
    const upload = verifyUpload(input, scope);
    if (!upload) {
      return unavailable;
    }
    const { uploadId } = upload;
    const receipt = { status: 200 as const, body: { action: input.action } };
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(scope);

    // Snapshot the destination BEFORE the last assignment check. Otherwise
    // an old producer could observe and then replace its successor's ETag.
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    if (!(await set(stillAuthorized$, input, scope, signal))) {
      return unavailable;
    }
    const current = homeEtag(head, scope.sourceRunId);
    if (current) {
      return current === multipartEtag(input.partEtags) ? receipt : changed;
    }
    const etag = head.kind === "missing" ? null : head.etag;
    if (etag === undefined || etag === "") {
      return unavailable;
    }
    const parts = input.partEtags.map((etag, index) => {
      return { etag, partNumber: index + 1 };
    });
    const publication = await settle(
      get(
        completeMultipartS3Upload(
          { bucket, key, uploadId, parts, expectedEtag: etag },
          signal,
        ),
      ),
      signal,
    );
    if (!publication.ok) {
      const error = publication.error;
      if (error instanceof Error && error.name === "InvalidPart") {
        return unavailable;
      }
      const raced = isS3PreconditionFailedError(error);
      if (!raced && !isS3NotFoundError(error)) {
        throw error;
      }
      // A concurrent commit can consume this upload ID or publish an
      // equivalent archive from a different upload of the same Home.
      const winner = await get(s3ObjectHead(bucket, key, undefined, signal));
      signal.throwIfAborted();
      const published = homeEtag(winner, scope.sourceRunId);
      if (!published) {
        return raced ? changed : unavailable;
      }
      if (published !== multipartEtag(input.partEtags)) {
        return changed;
      }
    }
    if (await set(stillAuthorized$, input, scope, signal)) {
      return receipt;
    }
    if (publication.ok) {
      // A delete may have purged the key while completion was in flight.
      // A newer Run uses this same key, so never purge on generation change.
      const [thread] = await get(db$)
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .where(eq(chatThreads.id, scope.threadId));
      signal.throwIfAborted();
      if (!thread) {
        await set(deleteThreadHomeBackup$, scope, signal);
      }
    }
    return unavailable;
  },
);

export const accessHomeBackup$ = command(
  async ({ get, set }, input: HomeBackupRequest, signal: AbortSignal) => {
    const scope = await set(resolveHomeBackupScope$, input, signal);
    if (!scope) {
      return unavailable;
    }
    if (input.action === "prepare") {
      return set(prepare$, input, scope, signal);
    }
    if (input.action === "commit") {
      return set(commit$, input, scope, signal);
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(scope);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    const etag = homeEtag(head, scope.sourceRunId);
    if (!etag) {
      return unavailable;
    }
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
    if (!(await set(stillAuthorized$, input, scope, signal))) {
      return unavailable;
    }
    return {
      status: 200 as const,
      body: {
        action: input.action,
        metadata: { sourceRunId: scope.sourceRunId },
        url,
        headers: { "if-match": etag },
      },
    };
  },
);
