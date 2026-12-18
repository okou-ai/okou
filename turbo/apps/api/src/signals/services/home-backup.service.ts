import { isDeepStrictEqual } from "node:util";
import {
  homeBackupKindSchema,
  homeBackupScopeSchema,
  type HomeBackupRequest,
  type HomeBackupScope,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { number, object, string, type infer as zInfer } from "zod";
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
import { onRejection, settle, settleIncludingAbort } from "../utils";
import { resolveHomeBackupScope$ } from "./home-backup-access.service";
import { sharedThreadMember$ } from "./shared-thread-access.service";

const GRANT_SECONDS = 60;
const CLEANUP_TIMEOUT_MS = 30_000;
const uploadDomain = Object.freeze({ domainPrefix: "home-backup-upload-v1:" });
const unavailable = notFound("Home backup unavailable");
const changed = conflict("Home backup has changed");
const committed = { status: 200, body: { action: "commit" } } as const;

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
  kind: homeBackupKindSchema,
  expectedEtag: string().min(1).nullable(),
  scope: homeBackupScopeSchema,
});

type Prepare = Extract<HomeBackupRequest, { action: "prepare" }>;

// A new Runner build may encode the same immutable Home differently.
// Use the validator only to pin an individual R2 object for replacement or GET.
function existingBackup(
  head: S3ObjectHead,
  sourceRunId: string,
  kind: Prepare["kind"],
) {
  if (head.kind === "missing") {
    return undefined;
  }
  if (!head.etag) {
    return unavailable;
  }
  if (head.metadata["source-run-id"] !== sourceRunId) {
    return undefined;
  }
  return head.metadata["backup-kind"] === kind ? committed : changed;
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
    // Pin the destination before granting the upload. A later commit must
    // never adopt a newer writer's ETag, even after a retry.
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    const existing = existingBackup(head, scope.sourceRunId, input.kind);
    if (existing) {
      return (await set(stillAuthorized$, input, scope, signal))
        ? existing
        : unavailable;
    }
    const uploadId = await get(
      createMultipartS3Upload(
        bucket,
        key,
        "application/zstd",
        { "source-run-id": scope.sourceRunId, "backup-kind": input.kind },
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
      await set(
        retireUpload$,
        bucket,
        key,
        uploadId,
        AbortSignal.timeout(CLEANUP_TIMEOUT_MS),
      );
      signal.throwIfAborted();
      return unavailable;
    }
    return {
      status: 200 as const,
      body: {
        action: input.action,
        uploadToken: signJsonToken(
          {
            uploadId,
            partCount: parts.length,
            kind: input.kind,
            expectedEtag: head.kind === "missing" ? null : head.etag,
            scope,
          },
          uploadDomain,
        ),
        parts,
      },
    };
  },
);

const purgeIfDeleted$ = command(
  async ({ get, set }, scope: HomeBackupScope, signal: AbortSignal) => {
    // A create retry can reuse a deleted Thread ID. Deletion cascades to the
    // terminal Run row required for every backup. A successor updates that row
    // in place, so keep the owner's key regardless of which Run is latest.
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .innerJoin(
        lastThreadRunMeta,
        eq(lastThreadRunMeta.chatThreadId, chatThreads.id),
      )
      .where(
        and(
          eq(chatThreads.id, scope.threadId),
          eq(chatThreads.orgId, scope.orgId),
          eq(chatThreads.userId, scope.userId),
        ),
      );
    signal.throwIfAborted();
    if (!thread) {
      await set(deleteThreadHomeBackup$, scope, signal);
    }
  },
);

type Commit = Extract<HomeBackupRequest, { action: "commit" }>;
type Upload = zInfer<typeof uploadSchema>;

// R2 can finish after a disconnect. Close the upload before relying on HEAD
// or purging a deleted Thread, using a deadline independent of the caller.
const retireUpload$ = command(
  async (
    { get },
    bucket: string,
    key: string,
    uploadId: string,
    signal: AbortSignal,
  ) => {
    const result = await settle(
      get(abortMultipartS3Upload(bucket, key, uploadId, signal)),
      signal,
    );
    if (!result.ok && !isS3NotFoundError(result.error)) {
      throw result.error;
    }
  },
);

const publish$ = command(
  async ({ get, set }, input: Commit, upload: Upload, signal: AbortSignal) => {
    const { scope, uploadId, expectedEtag, kind } = upload;
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(scope);
    const parts = input.partEtags.map((etag, index) => {
      return { etag, partNumber: index + 1 };
    });
    const completion = get(
      completeMultipartS3Upload(
        { bucket, key, uploadId, parts, expectedEtag },
        signal,
      ),
    );
    const retire = () => {
      return set(
        retireUpload$,
        bucket,
        key,
        uploadId,
        AbortSignal.timeout(CLEANUP_TIMEOUT_MS),
      );
    };
    const publication = await settleIncludingAbort(completion);
    if (signal.aborted) {
      if (!publication.ok) {
        await retire();
      }
      signal.throwIfAborted();
    }
    if (!publication.ok) {
      const error = publication.error;
      if (error instanceof Error && error.name === "InvalidPart") {
        return unavailable;
      }
      const raced = isS3PreconditionFailedError(error);
      const uncertain = !raced && !isS3NotFoundError(error);
      if (uncertain) {
        await retire();
        signal.throwIfAborted();
      }
      const winner = await get(s3ObjectHead(bucket, key, undefined, signal));
      signal.throwIfAborted();
      const existing = existingBackup(winner, scope.sourceRunId, kind);
      if (uncertain && !existing) {
        throw error;
      }
      if (existing?.status !== 200) {
        return existing ?? (raced ? changed : unavailable);
      }
    }
    return (await set(stillAuthorized$, input, scope, signal))
      ? committed
      : unavailable;
  },
);

const commit$ = command(async ({ set }, input: Commit, signal: AbortSignal) => {
  const upload = verifyJsonToken(input.uploadToken, uploadSchema, uploadDomain);
  if (!upload || upload.partCount !== input.partEtags.length) {
    return unavailable;
  }
  // Check the signed scope against the current collector after membership
  // lookup. No preliminary assignment query is needed for a signed commit.
  if (!(await set(stillAuthorized$, input, upload.scope, signal))) {
    return unavailable;
  }
  // Once completion has been issued, deletion can race every exit path,
  // including a cancelled request or a failed post-publication check.
  const purge = () => {
    return set(
      purgeIfDeleted$,
      upload.scope,
      AbortSignal.timeout(CLEANUP_TIMEOUT_MS),
    );
  };
  const result = await onRejection(set(publish$, input, upload, signal), purge);
  if (signal.aborted) {
    await purge();
    signal.throwIfAborted();
  }
  if (result.status !== 200) {
    await purge();
    signal.throwIfAborted();
  }
  return result;
});

export const accessHomeBackup$ = command(
  async ({ get, set }, input: HomeBackupRequest, signal: AbortSignal) => {
    if (input.action === "commit") {
      return set(commit$, input, signal);
    }
    const scope = await set(resolveHomeBackupScope$, input, signal);
    if (!scope) {
      return unavailable;
    }
    if (input.action === "prepare") {
      return set(prepare$, input, scope, signal);
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = homeKey(scope);
    const head = await get(s3ObjectHead(bucket, key, undefined, signal));
    signal.throwIfAborted();
    if (
      head.kind === "missing" ||
      !head.etag ||
      head.metadata["source-run-id"] !== scope.sourceRunId ||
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
