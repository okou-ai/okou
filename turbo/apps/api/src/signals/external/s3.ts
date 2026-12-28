import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import {
  AbortMultipartUploadCommand,
  CompleteMultipartUploadCommand,
  CopyObjectCommand,
  CreateMultipartUploadCommand,
  DeleteObjectsCommand,
  GetObjectCommand,
  HeadObjectCommand,
  ListMultipartUploadsCommand,
  ListObjectsV2Command,
  ListPartsCommand,
  PutObjectCommand,
  S3Client,
  UploadPartCommand,
} from "@aws-sdk/client-s3";
import { FetchHttpHandler } from "@smithy/fetch-http-handler";
import { getSignedUrl } from "@aws-sdk/s3-request-presigner";
import type {
  R2Bucket,
  ReadableStream as R2ReadableStream,
  ReadableStreamBYOBReader as R2ByteReader,
} from "@cloudflare/workers-types";
import {
  CURRENT_LINK_LAYOUT,
  linkLayoutSegment,
} from "@okouai/api-contracts/contracts/link-layout";
import { command, computed, type Computed } from "ccstate";

import { PRIVATE_ARTIFACT_CACHE_CONTROL } from "@okouai/api-contracts/contracts/artifact-cache";
import {
  artifactDeliveryKey,
  artifactDeliveryRecordSchema,
} from "@okouai/api-contracts/contracts/artifact-delivery";
import { PRESIGNED_URL_TTL_SECONDS } from "../../lib/presigned-urls";
import {
  createContentBundleUrlSigner,
  matchContentBundleUrlSigner,
} from "../../lib/content-bundle-url-signing";
import {
  env,
  envSingleton,
  optionalEnv,
  sitePreviewScope,
} from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { createLazyS3Client } from "../../lib/s3-client";
import { detach, joinAll, Mechanism, onRejection, settle } from "../utils";
const S3_DELETE_OBJECTS_LIMIT = 1000;

export interface S3Object {
  readonly key: string;
  readonly size: number;
  readonly lastModified: Date;
}

interface LegacyArtifactWrite {
  readonly key: string;
  readonly contentType: string;
  readonly metadata?: Readonly<Record<string, string>>;
}

// Scope only the hosted-sites bucket. Stored pointers, manifests and grants
// keep their logical keys. Both native R2 calls and S3 signatures use this path.
function hostedKey(key: string): string {
  return sitePreviewScope().prefix + key;
}

/** Reserve public delivery before bytes or upload credentials can escape. */
async function registerLegacyArtifactWrite(
  client: S3Client,
  bucket: string,
  write: LegacyArtifactWrite,
  signal?: AbortSignal,
): Promise<void> {
  if (
    write.metadata?.storage === "private-artifact-v1" ||
    write.metadata?.access === "owner-private-v1"
  ) {
    throw new Error(
      "Private artifacts cannot use public delivery registration",
    );
  }
  // Historical public writers without layout/filename metadata stored legacy
  // links, matching migration 014; #32492 owns this persisted-data boundary.
  const record = artifactDeliveryRecordSchema.parse({
    version: 1,
    kind: "legacy-file",
    publicBrand:
      write.metadata?.["public-brand"] ?? linkLayoutSegment("legacy"),
    audience: "public",
    key: write.key,
    filename: decodeURIComponent(
      write.metadata?.filename ??
        write.key.slice(write.key.lastIndexOf("/") + 1),
    ),
    contentType: write.contentType,
  });
  const key = hostedKey(
    artifactDeliveryKey(null, "file", write.key.slice("artifacts/".length)),
  );
  const body = JSON.stringify(record);
  const written = await settle(
    client.send(
      new PutObjectCommand({
        Bucket: bucket,
        Key: key,
        Body: body,
        ContentType: "application/json",
        IfNoneMatch: "*",
      }),
      { abortSignal: signal },
    ),
  );
  signal?.throwIfAborted();
  if (written.ok) {
    return;
  }
  if (!isS3PreconditionFailedError(written.error)) {
    throw written.error;
  }
  const existing = await client.send(
    new GetObjectCommand({ Bucket: bucket, Key: key }),
    { abortSignal: signal },
  );
  if (!existing.Body) {
    throw new Error("Public artifact registration has no body");
  }
  const previous = artifactDeliveryRecordSchema.parse(
    JSON.parse(await existing.Body.transformToString()),
  );
  if (JSON.stringify(previous) !== body) {
    throw new Error("Artifact delivery alias is already allocated");
  }
  signal?.throwIfAborted();
}

function publicArtifactWriteRegistrationBucket(
  bucket: string,
  write: LegacyArtifactWrite,
): string | null {
  if (
    bucket !== env("R2_USER_ARTIFACTS_BUCKET_NAME") ||
    !write.key.startsWith("artifacts/")
  ) {
    return null;
  }
  const registryBucket = env("R2_HOSTED_SITES_BUCKET_NAME");
  if (!registryBucket) {
    throw new Error("Artifact delivery registry storage is not configured");
  }
  return registryBucket;
}

function publicArtifactWriteRegistration(
  bucket: string,
  write: LegacyArtifactWrite,
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get) => {
    const registryBucket = publicArtifactWriteRegistrationBucket(bucket, write);
    if (registryBucket === null) {
      return;
    }
    await registerLegacyArtifactWrite(
      get(hostedSitesS3Client$),
      registryBucket,
      write,
      signal,
    );
  });
}

interface S3ObjectPage {
  readonly objects: readonly S3Object[];
  readonly isTruncated: boolean;
}

export interface MultipartS3Part {
  readonly partNumber: number;
  readonly etag: string;
}

interface S3Credentials {
  readonly accessKeyId: string;
  readonly secretAccessKey: string;
}

interface DownloadS3BufferOptions {
  readonly maxBytes?: number;
  readonly onFailure?: (diagnostics: S3DownloadFailureDiagnostics) => void;
}

export interface S3DownloadFailureDiagnostics {
  readonly backend: "native_r2" | "s3_sdk";
  readonly stage: "get_object" | "read_body";
  readonly stageDurationMs: number;
  readonly receivedBytes: number;
  readonly expectedBytes?: number;
  readonly providerStatus?: number;
  readonly providerRequestId?: string;
  readonly providerAttempts?: number;
  readonly providerRetryDelayMs?: number;
  readonly signalAborted: boolean;
}

export class S3ObjectSizeLimitError extends Error {
  constructor(
    readonly key: string,
    readonly size: number,
    readonly maxBytes: number,
    readonly etag: string | null = null,
  ) {
    super(`S3 object is too large: ${size} bytes exceeds ${maxBytes} bytes`);
    this.name = "S3ObjectSizeLimitError";
  }
}

function createS3ClientGetter(
  credentials: () => S3Credentials,
  usePublicEndpoint = false,
): () => S3Client {
  const getClient = createLazyS3Client((requestHandler) => {
    return new S3Client({
      ...s3Settings(),
      endpoint: usePublicEndpoint
        ? env("S3_PUBLIC_ENDPOINT")
        : internalS3Endpoint(),
      credentials: credentials(),
      requestChecksumCalculation: "WHEN_REQUIRED",
      // Workers' node:http exposes the interim 100 as the final response,
      // so the SDK never receives the part ETag for uploads of 2 MiB or more.
      expectContinueHeader: currentRequestRuntime() ? false : undefined,
      requestHandler,
    });
  });
  return () => {
    // Keep required credential validation fail-closed on warm clients too.
    credentials();
    return getClient();
  };
}

function s3Settings() {
  return {
    region: env("S3_REGION") ?? "auto",
    forcePathStyle: env("S3_FORCE_PATH_STYLE") === "true",
  };
}

function internalS3Endpoint(): string {
  return (
    env("S3_ENDPOINT") ??
    `https://${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`
  );
}

function defaultS3Credentials(): S3Credentials {
  return {
    accessKeyId: env("R2_ACCESS_KEY_ID"),
    secretAccessKey: env("R2_SECRET_ACCESS_KEY"),
  };
}

function userArtifactsS3Credentials(): S3Credentials {
  return {
    accessKeyId: env("R2_USER_ARTIFACTS_ACCESS_KEY_ID"),
    secretAccessKey: env("R2_USER_ARTIFACTS_SECRET_ACCESS_KEY"),
  };
}

function hostedSitesS3Credentials(): S3Credentials {
  const accessKeyId = env("R2_HOSTED_SITES_ACCESS_KEY_ID");
  const secretAccessKey = env("R2_HOSTED_SITES_SECRET_ACCESS_KEY");
  if (!accessKeyId || !secretAccessKey) {
    throw new Error(
      "R2_HOSTED_SITES_ACCESS_KEY_ID and R2_HOSTED_SITES_SECRET_ACCESS_KEY must be configured",
    );
  }
  return { accessKeyId, secretAccessKey };
}

const s3Client = createS3ClientGetter(defaultS3Credentials);
const s3Client$ = computed(() => {
  return s3Client();
});
const staticS3Client = createS3ClientGetter(() => {
  const accessKeyId = env("R2_STATIC_ACCESS_KEY_ID");
  const secretAccessKey = env("R2_STATIC_SECRET_ACCESS_KEY");
  if (!accessKeyId || !secretAccessKey) {
    throw new Error("Static storage credentials are not configured");
  }
  return { accessKeyId, secretAccessKey };
});
const staticS3Client$ = computed(() => {
  return staticS3Client();
});
const publicS3Client = createS3ClientGetter(defaultS3Credentials, true);
const publicS3Client$ = computed((get): S3Client => {
  return env("S3_PUBLIC_ENDPOINT") ? publicS3Client() : get(s3Client$);
});

const userArtifactsS3Client = createS3ClientGetter(userArtifactsS3Credentials);
const userArtifactsS3Client$ = computed(() => {
  return userArtifactsS3Client();
});
const userArtifactsPublicS3Client = createS3ClientGetter(
  userArtifactsS3Credentials,
  true,
);
const userArtifactsPublicS3Client$ = computed((get): S3Client => {
  return env("S3_PUBLIC_ENDPOINT")
    ? userArtifactsPublicS3Client()
    : get(userArtifactsS3Client$);
});

function privateArtifactsS3Credentials(): S3Credentials {
  const accessKeyId = env("R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID");
  const secretAccessKey = env("R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY");
  if (!accessKeyId || !secretAccessKey) {
    throw new Error(
      "R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID and R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY must be configured",
    );
  }
  return { accessKeyId, secretAccessKey };
}

const privateArtifactsS3Client = createS3ClientGetter(
  privateArtifactsS3Credentials,
);
const privateArtifactsS3Client$ = computed(() => {
  return privateArtifactsS3Client();
});
const privateArtifactsPublicS3Client = createS3ClientGetter(
  privateArtifactsS3Credentials,
  true,
);
const privateArtifactsPublicS3Client$ = computed((get): S3Client => {
  return env("S3_PUBLIC_ENDPOINT")
    ? privateArtifactsPublicS3Client()
    : get(privateArtifactsS3Client$);
});

// Dedicated read-only credentials for immutable drafts.
function prefillReaderCredentials(): S3Credentials {
  const accessKeyId = env("R2_PREFILL_ACCESS_KEY_ID");
  const secretAccessKey = env("R2_PREFILL_SECRET_ACCESS_KEY");
  if (!accessKeyId || !secretAccessKey) {
    throw new Error("Prefill reader credentials are missing");
  }
  return { accessKeyId, secretAccessKey };
}
const prefillReader = createS3ClientGetter(prefillReaderCredentials);
const prefillReader$ = computed(() => {
  return prefillReader();
});

function s3ClientForBucket(
  bucket: string,
  usePublicEndpoint = false,
): Computed<S3Client> {
  if (bucket === env("R2_STATIC_BUCKET_NAME")) {
    return staticS3Client$;
  }
  if (bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")) {
    return usePublicEndpoint
      ? privateArtifactsPublicS3Client$
      : privateArtifactsS3Client$;
  }
  if (bucket === env("R2_USER_ARTIFACTS_BUCKET_NAME")) {
    return usePublicEndpoint
      ? userArtifactsPublicS3Client$
      : userArtifactsS3Client$;
  }
  if (bucket === env("R2_PREFILL_BUCKET_NAME")) {
    return prefillReader$;
  }
  return usePublicEndpoint ? publicS3Client$ : s3Client$;
}

export type PresignedGetUrlSigner = (
  bucket: string,
  key: string,
  options?: {
    readonly filename?: string;
    readonly responseCacheControl?: string;
    readonly signingDate?: Date;
  },
) => Promise<string>;

function createPresignedGetUrlSigner(client$: Computed<S3Client>) {
  return computed((get): PresignedGetUrlSigner => {
    const client = get(client$);
    return (bucket, key, options) => {
      return signPresignedGetUrl(client, bucket, key, options);
    };
  });
}

const presignedGetUrlSigner$ = createPresignedGetUrlSigner(s3Client$);
export const publicPresignedGetUrlSigner$ =
  createPresignedGetUrlSigner(publicS3Client$);
const userArtifactsGetUrlSigner$ = createPresignedGetUrlSigner(
  userArtifactsS3Client$,
);
const userArtifactsPublicGetUrlSigner$ = createPresignedGetUrlSigner(
  userArtifactsPublicS3Client$,
);
const privateArtifactsGetUrlSigner$ = createPresignedGetUrlSigner(
  privateArtifactsS3Client$,
);
const privateArtifactsPublicGetUrlSigner$ = createPresignedGetUrlSigner(
  privateArtifactsPublicS3Client$,
);

/** Select a preconstructed signer without creating request-scoped signals. */
export function presignedGetUrlSignerForBucket(
  bucket: string,
  usePublicEndpoint = false,
): Computed<PresignedGetUrlSigner> {
  if (bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")) {
    return usePublicEndpoint
      ? privateArtifactsPublicGetUrlSigner$
      : privateArtifactsGetUrlSigner$;
  }
  if (bucket === env("R2_USER_ARTIFACTS_BUCKET_NAME")) {
    return usePublicEndpoint
      ? userArtifactsPublicGetUrlSigner$
      : userArtifactsGetUrlSigner$;
  }
  return usePublicEndpoint
    ? publicPresignedGetUrlSigner$
    : presignedGetUrlSigner$;
}

const hostedSitesS3Client = createS3ClientGetter(hostedSitesS3Credentials);
const hostedSitesS3Client$ = computed(() => {
  return hostedSitesS3Client();
});
const hostedSitesPublicS3Client = createS3ClientGetter(
  hostedSitesS3Credentials,
  true,
);
const hostedSitesPublicS3Client$ = computed((get): S3Client => {
  return env("S3_PUBLIC_ENDPOINT")
    ? hostedSitesPublicS3Client()
    : get(hostedSitesS3Client$);
});

// A bucket name alone must never upgrade the caller's storage authority.
// Match the existing credential scope as well as the configured bucket.
function boundBucket(client$: Computed<S3Client>, bucket: string) {
  const storage = currentRequestRuntime()?.storage;
  if (!storage) {
    return undefined;
  }
  if (client$ === s3Client$ && bucket === env("R2_USER_STORAGES_BUCKET_NAME")) {
    return storage.USER_STORAGES_BUCKET;
  }
  if (
    client$ === userArtifactsS3Client$ &&
    bucket === env("R2_USER_ARTIFACTS_BUCKET_NAME")
  ) {
    return storage.PUBLIC_ARTIFACTS_BUCKET;
  }
  if (
    client$ === privateArtifactsS3Client$ &&
    bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")
  ) {
    return storage.PRIVATE_ARTIFACTS_BUCKET;
  }
  if (
    client$ === hostedSitesS3Client$ &&
    bucket === env("R2_HOSTED_SITES_BUCKET_NAME")
  ) {
    return storage.HOSTED_SITES_BUCKET;
  }
  return undefined;
}

export function listS3Objects(
  bucket: string,
  prefix: string,
  signal?: AbortSignal,
): Computed<Promise<readonly S3Object[]>> {
  const client$ = s3ClientForBucket(bucket);
  return computed(async (get) => {
    return await listS3ObjectsWithClient(get(client$), bucket, prefix, signal);
  });
}

export const listS3Objects$ = command(
  async ({ get }, bucket: string, prefix: string, signal: AbortSignal) => {
    return await listS3ObjectsWithClient(
      get(s3ClientForBucket(bucket)),
      bucket,
      prefix,
      signal,
    );
  },
);

export const listHostedDeploymentSizes$ = command(
  async (
    { get },
    bucket: string,
    deploymentPrefix: string,
    signal: AbortSignal,
  ) => {
    const { prefix } = sitePreviewScope();
    const objects = await listS3ObjectsWithClient(
      get(hostedSitesS3Client$),
      bucket,
      hostedKey(`${deploymentPrefix}/`),
      signal,
    );
    return new Map(
      objects.map(({ key, size }) => {
        if (!key.startsWith(prefix)) {
          throw new Error("Hosted object listing escaped its environment");
        }
        return [key.slice(prefix.length), size] as const;
      }),
    );
  },
);

async function listS3ObjectsWithClient(
  client: S3Client,
  bucket: string,
  prefix: string,
  signal?: AbortSignal,
): Promise<readonly S3Object[]> {
  const objects: S3Object[] = [];
  let continuationToken: string | undefined;

  do {
    signal?.throwIfAborted();
    const response = await client.send(
      new ListObjectsV2Command({
        Bucket: bucket,
        Prefix: prefix,
        ContinuationToken: continuationToken,
      }),
      signal ? { abortSignal: signal } : undefined,
    );
    signal?.throwIfAborted();

    for (const item of response.Contents ?? []) {
      if (item.Key && item.Size !== undefined && item.LastModified) {
        objects.push({
          key: item.Key,
          size: item.Size,
          lastModified: item.LastModified,
        });
      }
    }

    const next = response.NextContinuationToken;
    if (
      (response.IsTruncated && !next) ||
      (next && next === continuationToken)
    ) {
      throw new Error("S3 object listing did not advance");
    }
    continuationToken = next;
  } while (continuationToken);

  return objects;
}

/**
 * One bounded, lexicographically ordered object page. Callers that perform
 * maintenance own their durable scan position. StartAfter can resume even if
 * the previous key was deleted; this helper never fetches additional pages.
 */
export function listS3ObjectsPage(
  bucket: string,
  prefix: string,
  maxKeys: number,
  startAfter?: string,
  signal?: AbortSignal,
): Computed<Promise<S3ObjectPage>> {
  if (!Number.isInteger(maxKeys) || maxKeys <= 0 || maxKeys > 1000) {
    throw new Error("S3 list page size must be an integer between 1 and 1000");
  }
  if (
    startAfter !== undefined &&
    (!startAfter || !startAfter.startsWith(prefix))
  ) {
    throw new Error("S3 list cursor must belong to its prefix");
  }
  return computed(async (get): Promise<S3ObjectPage> => {
    signal?.throwIfAborted();
    const client = get(s3ClientForBucket(bucket));
    const response = await client.send(
      new ListObjectsV2Command({
        Bucket: bucket,
        Prefix: prefix,
        MaxKeys: maxKeys,
        ...(startAfter === undefined ? {} : { StartAfter: startAfter }),
      }),
      { abortSignal: signal },
    );
    signal?.throwIfAborted();
    const contents = response.Contents ?? [];
    const isTruncated = response.IsTruncated === true;
    // Reject an oversized response before allocating/normalizing another array.
    if (contents.length > maxKeys || (isTruncated && contents.length === 0)) {
      throw new Error("S3 object listing returned an invalid bounded page");
    }
    let previousKey = startAfter;
    const objects = contents.map((item): S3Object => {
      if (
        !item.Key ||
        item.Size === undefined ||
        !Number.isSafeInteger(item.Size) ||
        item.Size < 0 ||
        !item.LastModified ||
        !Number.isFinite(item.LastModified.getTime())
      ) {
        throw new Error(
          "S3 object listing returned incomplete object metadata",
        );
      }
      if (!item.Key.startsWith(prefix)) {
        throw new Error("S3 object listing escaped its prefix");
      }
      // S3 orders keys by UTF-8 bytes, not JavaScript's UTF-16 string ordering.
      if (
        previousKey !== undefined &&
        Buffer.compare(Buffer.from(item.Key), Buffer.from(previousKey)) <= 0
      ) {
        throw new Error("S3 object listing did not advance its cursor");
      }
      previousKey = item.Key;
      return {
        key: item.Key,
        size: item.Size,
        lastModified: item.LastModified,
      };
    });
    return { objects, isTruncated };
  });
}

export function deleteS3Objects(
  bucket: string,
  keys: readonly string[],
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return deleteS3ObjectsWithClient(
    s3ClientForBucket(bucket),
    bucket,
    keys,
    signal,
  );
}

export function deleteHostedSitesS3Objects(
  bucket: string,
  keys: readonly string[],
  signal: AbortSignal,
): Computed<Promise<void>> {
  return deleteS3ObjectsWithClient(
    hostedSitesS3Client$,
    bucket,
    keys.map(hostedKey),
    signal,
  );
}

export function deleteArtifactSnapshotObjects(
  bucket: string,
  keys: readonly string[],
  hosted: boolean,
  signal: AbortSignal,
): Computed<Promise<void>> {
  return deleteS3ObjectsWithClient(
    hosted ? hostedSitesS3Client$ : s3ClientForBucket(bucket),
    bucket,
    hosted ? keys.map(hostedKey) : keys,
    signal,
  );
}

function deleteS3ObjectsWithClient(
  client$: Computed<S3Client>,
  bucket: string,
  keys: readonly string[],
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get): Promise<void> => {
    if (keys.length === 0) {
      return;
    }
    await deleteS3ObjectBatches(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      keys,
      signal,
    );
  });
}

async function deleteS3ObjectBatches(
  client: S3Client | R2Bucket,
  bucket: string,
  keys: readonly string[],
  signal?: AbortSignal,
): Promise<void> {
  // Stop at the first failed batch. Retrying already deleted keys is safe.
  for (
    let offset = 0;
    offset < keys.length;
    offset += S3_DELETE_OBJECTS_LIMIT
  ) {
    signal?.throwIfAborted();
    const batch = keys.slice(offset, offset + S3_DELETE_OBJECTS_LIMIT);
    if (!("send" in client)) {
      await client.delete(batch);
      signal?.throwIfAborted();
      continue;
    }
    const response = await client.send(
      new DeleteObjectsCommand({
        Bucket: bucket,
        Delete: {
          Objects: batch.map((Key) => {
            return { Key };
          }),
        },
      }),
      signal ? { abortSignal: signal } : undefined,
    );
    if (response.Errors && response.Errors.length > 0) {
      throw new Error(
        `S3 object deletion failed for ${response.Errors.length.toString()} object(s)`,
      );
    }
  }
}

export function downloadS3Buffer(
  bucket: string,
  key: string,
  options?:
    | AbortSignal
    | {
        readonly signal?: AbortSignal;
        readonly onFailure?: DownloadS3BufferOptions["onFailure"];
      },
): Computed<Promise<Buffer>> {
  const downloadOptions = isAbortSignal(options)
    ? { signal: options }
    : options;
  return downloadS3BufferWithClient(
    s3ClientForBucket(bucket),
    bucket,
    key,
    { onFailure: downloadOptions?.onFailure },
    downloadOptions?.signal,
  );
}

export function downloadS3BufferWithMaxBytes(
  bucket: string,
  key: string,
  maxBytes: number,
  signal?: AbortSignal,
): Computed<Promise<Buffer>> {
  return downloadS3BufferWithClient(
    s3ClientForBucket(bucket),
    bucket,
    key,
    {
      maxBytes,
    },
    signal,
  );
}

interface BoundedS3Read {
  readonly bucket: string;
  readonly key: string;
  readonly maxBytes: number;
}

async function getObject(
  client: S3Client | R2Bucket,
  bucket: string,
  key: string,
  signal?: AbortSignal,
) {
  signal?.throwIfAborted();
  if ("send" in client) {
    return await client.send(
      new GetObjectCommand({ Bucket: bucket, Key: key }),
      { abortSignal: signal },
    );
  }
  const object = await client.get(key);
  if (!object) {
    signal?.throwIfAborted();
    throw Object.assign(new Error("Object not found"), { name: "NoSuchKey" });
  }
  return {
    nativeR2: true,
    Body: object.body,
    ContentLength: object.size,
    ETag: object.httpEtag,
    $metadata: undefined,
  };
}

export interface S3ObjectStreamSource {
  readonly bucket: string;
  readonly key: string;
  readonly byteLength: number;
  readonly etag: string;
}

/** Open a fresh, single-use body for the revision authorized by the caller. */
export const openS3ObjectStream$ = command(
  async (
    { get },
    source: S3ObjectStreamSource,
    signal: AbortSignal,
  ): Promise<ReadableStream<Uint8Array> | null> => {
    const { bucket, key } = source;
    const client$ = s3ClientForBucket(bucket);
    const object = await getObject(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      key,
      signal,
    );
    if (
      signal.aborted ||
      object.ContentLength !== source.byteLength ||
      object.ETag !== source.etag
    ) {
      closeS3Body(object.Body);
      signal.throwIfAborted();
      return null;
    }
    if (!isAsyncIterableByteStream(object.Body)) {
      closeS3Body(object.Body);
      throw new Error("S3 object body is not an async byte stream");
    }
    const body: ReadableStream<Uint8Array> =
      object.Body instanceof ReadableStream
        ? object.Body
        : ReadableStream.from(object.Body);
    // Native R2 streams carry their length. Workers using the SDK need a
    // fixed-length stream because fetch ignores an explicit Content-Length.
    return "nativeR2" in object || typeof FixedLengthStream === "undefined"
      ? body
      : body.pipeThrough(new FixedLengthStream(source.byteLength), { signal });
  },
);

async function readBoundedS3Object(
  client: S3Client | R2Bucket,
  args: BoundedS3Read,
  signal: AbortSignal,
): Promise<Buffer> {
  const response = await getObject(client, args.bucket, args.key, signal);
  return readS3ObjectBody(
    response,
    args.key,
    { maxBytes: args.maxBytes },
    signal,
  );
}

/** Fixed reader retaining SDK failure and body validation/cancellation order. */
export const downloadS3BufferWithMaxBytes$ = command(
  async (
    { get },
    args: BoundedS3Read,
    signal: AbortSignal,
  ): Promise<Buffer> => {
    const client$ = s3ClientForBucket(args.bucket);
    return await readBoundedS3Object(
      boundBucket(client$, args.bucket) ?? get(client$),
      args,
      signal,
    );
  },
);

function isAsyncIterableByteStream(
  value: unknown,
): value is AsyncIterable<Uint8Array> {
  if (!value || typeof value !== "object") {
    return false;
  }
  const iterator = (value as { [Symbol.asyncIterator]?: unknown })[
    Symbol.asyncIterator
  ];
  return typeof iterator === "function";
}

function isPromiseLike(value: unknown): value is PromiseLike<unknown> {
  if (!value || typeof value !== "object") {
    return false;
  }
  const then = (value as { then?: unknown }).then;
  return typeof then === "function";
}

function closeS3Body(body: unknown): void {
  if (!body || typeof body !== "object") {
    return;
  }

  const destroy = (body as { destroy?: () => void }).destroy;
  if (typeof destroy === "function") {
    destroy.call(body);
    return;
  }

  const cancel = (body as { cancel?: () => unknown }).cancel;
  if (typeof cancel === "function") {
    const result = cancel.call(body);
    if (isPromiseLike(result)) {
      detach(
        Promise.resolve(result),
        Mechanism.BestEffortCleanup,
        "s3 body cancel",
      );
    }
  }
}

function s3ErrorMetadata(error: unknown): {
  readonly providerStatus: number | undefined;
  readonly providerAttempts: number | undefined;
} {
  const metadata =
    typeof error === "object" &&
    error !== null &&
    "$metadata" in error &&
    typeof error.$metadata === "object" &&
    error.$metadata !== null
      ? error.$metadata
      : undefined;
  return {
    providerStatus:
      metadata !== undefined &&
      "httpStatusCode" in metadata &&
      typeof metadata.httpStatusCode === "number"
        ? metadata.httpStatusCode
        : undefined,
    providerAttempts:
      metadata !== undefined &&
      "attempts" in metadata &&
      typeof metadata.attempts === "number"
        ? metadata.attempts
        : undefined,
  };
}

type ArtifactStorageReadOperation =
  | "read_artifact_reference"
  | "read_legacy_share_policy"
  | "read_delivery_alias"
  | "read_shared_thread_policy"
  | "read_hosted_preview_html"
  | "read_preview_image";

export class ArtifactStorageAuthorizationError extends Error {
  constructor(readonly storageOperation: ArtifactStorageReadOperation) {
    super(`Object storage denied ${storageOperation}`);
  }
}

/** A storage refusal is an operational failure even when the caller has artifact access. */
export function artifactStorageReadError(
  error: unknown,
  storageOperation: ArtifactStorageReadOperation,
): unknown {
  const metadata = s3ErrorMetadata(error);
  const sdk = error as {
    readonly name?: unknown;
    readonly Code?: unknown;
    readonly $fault?: unknown;
    readonly $metadata?: { readonly totalRetryDelay?: unknown };
  } | null;
  const accessDenied =
    sdk?.name === "AccessDenied" || sdk?.Code === "AccessDenied";
  if (!accessDenied && metadata.providerStatus !== 403) {
    return error;
  }
  // SDK errors may contain object paths and raw responses. Keep only finite diagnostics.
  return Object.assign(
    new ArtifactStorageAuthorizationError(storageOperation),
    {
      name: accessDenied ? "AccessDenied" : "ArtifactStorageAuthorizationError",
      ...(accessDenied ? { Code: "AccessDenied" } : {}),
      ...(sdk?.$fault === "client" || sdk?.$fault === "server"
        ? { $fault: sdk.$fault }
        : {}),
      $metadata: {
        httpStatusCode: metadata.providerStatus,
        attempts: metadata.providerAttempts,
        ...(typeof sdk?.$metadata?.totalRetryDelay === "number"
          ? { totalRetryDelay: sdk.$metadata.totalRetryDelay }
          : {}),
      },
    },
  );
}

function downloadS3BufferWithClient(
  client$: Computed<S3Client>,
  bucket: string,
  key: string,
  options: DownloadS3BufferOptions = {},
  signal?: AbortSignal,
): Computed<Promise<Buffer>> {
  return computed(async (get): Promise<Buffer> => {
    const startedAt = performance.now();
    const binding = boundBucket(client$, bucket);
    const downloaded = await settle(
      getObject(binding ?? get(client$), bucket, key, signal),
    );
    if (!downloaded.ok) {
      options.onFailure?.({
        backend: binding ? "native_r2" : "s3_sdk",
        ...(binding ? {} : s3ErrorMetadata(downloaded.error)),
        stage: "get_object",
        stageDurationMs: Math.round(performance.now() - startedAt),
        receivedBytes: 0,
        signalAborted: signal?.aborted ?? false,
      });
      throw downloaded.error;
    }
    return await readS3ObjectBody(downloaded.value, key, options, signal);
  });
}

async function readS3ObjectBody(
  response: Awaited<ReturnType<typeof getObject>>,
  key: string,
  options: DownloadS3BufferOptions,
  signal?: AbortSignal,
): Promise<Buffer> {
  const startedAt = performance.now();
  let totalLength = 0;
  const expected = response.ContentLength;

  function checkSize(size: number) {
    if (options.maxBytes !== undefined && size > options.maxBytes) {
      throw new S3ObjectSizeLimitError(
        key,
        size,
        options.maxBytes,
        response.ETag ?? null,
      );
    }
    if (expected !== undefined && size > expected) {
      throw new Error(`S3 object body length mismatch for ${key}`);
    }
  }

  async function readR2Body(reader: R2ByteReader, size: number) {
    let bytes = new ArrayBuffer(size);
    while (totalLength < size) {
      // Keep partial-read progress even when a later block fails.
      const length = Math.min(256 * 1024, size - totalLength);
      const chunk = await reader.readAtLeast(
        length,
        new Uint8Array(bytes, totalLength, length),
      );
      signal?.throwIfAborted();
      if (chunk.done) {
        throw new Error(`S3 object body length mismatch for ${key}`);
      }
      // Each BYOB read transfers the entire buffer to the returned view.
      bytes = chunk.value.buffer;
      totalLength += chunk.value.byteLength;
    }
    // Probe EOF separately so the final read cannot detach the result.
    const tail = await reader.read(new Uint8Array(1));
    signal?.throwIfAborted();
    if (!tail.done) {
      totalLength += tail.value.byteLength;
      checkSize(totalLength);
    }
    return Buffer.from(bytes);
  }

  async function readBody() {
    if (!response.Body) {
      throw new Error("S3 object body is empty");
    }
    if (!isAsyncIterableByteStream(response.Body)) {
      throw new Error("S3 object body is not an async byte stream");
    }
    signal?.throwIfAborted();
    if (expected !== undefined) {
      checkSize(expected);
    }
    if ("nativeR2" in response) {
      const reader = response.Body.getReader({ mode: "byob" });
      // A slow source can leave readAtLeast pending between chunks.
      const cancel = () => {
        closeS3Body(reader);
      };
      signal?.addEventListener("abort", cancel, { once: true });
      return readR2Body(reader, response.ContentLength).finally(() => {
        signal?.removeEventListener("abort", cancel);
        reader.releaseLock();
      });
    }

    const output = expected === undefined ? undefined : Buffer.alloc(expected);
    const chunks: Uint8Array[] = [];
    for await (const chunk of response.Body) {
      signal?.throwIfAborted();
      if (!(chunk instanceof Uint8Array)) {
        throw new Error("S3 object body yielded a non-byte chunk");
      }
      const offset = totalLength;
      totalLength += chunk.byteLength;
      checkSize(totalLength);
      if (output) {
        output.set(chunk, offset);
      } else {
        chunks.push(chunk);
      }
    }
    if (expected !== undefined && totalLength !== expected) {
      throw new Error(`S3 object body length mismatch for ${key}`);
    }
    return output ?? Buffer.concat(chunks, totalLength);
  }

  const downloaded = await settle(
    onRejection(readBody(), () => {
      closeS3Body(response.Body);
    }),
    signal,
  );
  if (!downloaded.ok) {
    options.onFailure?.({
      backend: "nativeR2" in response ? "native_r2" : "s3_sdk",
      stage: "read_body",
      stageDurationMs: Math.round(performance.now() - startedAt),
      receivedBytes: totalLength,
      expectedBytes: response.ContentLength,
      providerStatus: response.$metadata?.httpStatusCode,
      providerRequestId: response.$metadata?.requestId,
      providerAttempts: response.$metadata?.attempts,
      providerRetryDelayMs: response.$metadata?.totalRetryDelay,
      signalAborted: signal?.aborted ?? false,
    });
    throw downloaded.error;
  }
  return downloaded.value;
}

export function downloadHostedSitesS3Buffer(
  bucket: string,
  key: string,
): Computed<Promise<Buffer>> {
  return downloadS3BufferWithClient(
    hostedSitesS3Client$,
    bucket,
    hostedKey(key),
    {},
  );
}

export const readArtifactPreviewBytes$ = command(
  async (
    { get },
    operation: "read_hosted_preview_html" | "read_preview_image",
    source: { readonly bucket: string; readonly key: string },
    signal: AbortSignal,
  ) => {
    const hostedHtml = operation === "read_hosted_preview_html";
    const client$ = hostedHtml
      ? hostedSitesS3Client$
      : s3ClientForBucket(source.bucket);
    const result = await settle(
      readBoundedS3Object(
        boundBucket(client$, source.bucket) ?? get(client$),
        {
          ...source,
          key: hostedHtml ? hostedKey(source.key) : source.key,
          maxBytes: (hostedHtml ? 4 : 10) * 1024 * 1024,
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      throw artifactStorageReadError(result.error, operation);
    }
    return result.value;
  },
);

/**
 * Generate a presigned PUT URL so the browser/CLI can upload a file body
 * directly to R2. Generate one short-lived signature per upload.
 */
export function generatePresignedPutUrl(
  bucket: string,
  key: string,
  contentType: string,
  options: {
    readonly metadata?: Readonly<Record<string, string>>;
    /** Bind a browser File PUT to the declared byte length as well. */
    readonly contentLength?: number;
    /** Short-lived upload permissions may override the shared artifact URL lifetime. */
    readonly expiresInSeconds?: number;
    readonly immutableChecksum?: string;
    readonly checksumSha256?: string;
    /** Omit for unconditional writes. null requires an absent destination. */
    readonly expectedEtag?: string | null;
  } = {},
  signal?: AbortSignal,
): Computed<Promise<string>> {
  return generatePresignedPutUrlWithClient(
    s3ClientForBucket(bucket, true),
    { bucket, key, contentType, ...options },
    signal,
  );
}

export function s3MetadataHeaders(
  metadata: Readonly<Record<string, string>>,
): Readonly<Record<string, string>> {
  return Object.fromEntries(
    Object.entries(metadata).map(([name, value]) => {
      return [`x-amz-meta-${name}`, value];
    }),
  );
}

interface MultipartDestination {
  readonly bucket: string;
  readonly key: string;
  readonly contentType: string;
  readonly metadata?: Readonly<Record<string, string>>;
}

async function startMultipartUpload(
  client: S3Client,
  { bucket, key, contentType, metadata }: MultipartDestination,
  signal?: AbortSignal,
): Promise<string> {
  const response = await client.send(
    new CreateMultipartUploadCommand({
      Bucket: bucket,
      Key: key,
      ContentType: contentType,
      Metadata: metadata,
    }),
    { abortSignal: signal },
  );
  if (!response.UploadId) {
    throw new Error("R2 did not return a multipart upload ID");
  }
  return response.UploadId;
}

export function createMultipartS3Upload(
  bucket: string,
  key: string,
  contentType: string,
  metadata?: Readonly<Record<string, string>>,
  signal?: AbortSignal,
): Computed<Promise<string>> {
  return computed(async (get): Promise<string> => {
    const client = get(s3ClientForBucket(bucket));
    await get(
      publicArtifactWriteRegistration(
        bucket,
        { key, contentType, metadata },
        signal,
      ),
    );
    return await startMultipartUpload(
      client,
      { bucket, key, contentType, metadata },
      signal,
    );
  });
}

export function generatePresignedUploadPartUrl(
  bucket: string,
  key: string,
  uploadId: string,
  partNumber: number,
): Computed<Promise<string>> {
  return computed((get): Promise<string> => {
    const client = get(s3ClientForBucket(bucket, true));
    return getSignedUrl(
      client,
      new UploadPartCommand({
        Bucket: bucket,
        Key: key,
        UploadId: uploadId,
        PartNumber: partNumber,
      }),
      { expiresIn: PRESIGNED_URL_TTL_SECONDS },
    );
  });
}

interface MultipartLocation {
  readonly bucket: string;
  readonly key: string;
  readonly uploadId: string;
}

interface MultipartPartInput extends MultipartLocation {
  readonly partNumber: number;
  readonly body: Uint8Array;
}

async function sendMultipartPart(
  client: S3Client,
  args: MultipartPartInput,
  signal?: AbortSignal,
): Promise<MultipartS3Part> {
  const result = await client.send(
    new UploadPartCommand({
      Bucket: args.bucket,
      Key: args.key,
      UploadId: args.uploadId,
      PartNumber: args.partNumber,
      Body: args.body,
    }),
    { abortSignal: signal },
  );
  if (!result.ETag) {
    throw new Error("R2 did not return a multipart part ETag");
  }
  return { partNumber: args.partNumber, etag: result.ETag };
}

export function uploadMultipartS3Part(
  args: MultipartPartInput,
  signal?: AbortSignal,
): Computed<Promise<MultipartS3Part>> {
  return computed(async (get): Promise<MultipartS3Part> => {
    const client = get(s3ClientForBucket(args.bucket));
    return await sendMultipartPart(client, args, signal);
  });
}

type MultipartS3PartsResult =
  | { readonly parts: readonly MultipartS3Part[] }
  | {
      readonly parts: null;
      readonly providerError:
        "NotFound" | "NoSuchKey" | "NoSuchUpload" | "other";
      readonly providerStatus: number | undefined;
      readonly providerAttempts: number | undefined;
    };

export function tryListMultipartS3Parts(
  bucket: string,
  key: string,
  uploadId: string,
): Computed<Promise<MultipartS3PartsResult>> {
  return computed(async (get): Promise<MultipartS3PartsResult> => {
    const client = get(s3ClientForBucket(bucket));
    const result = await settle(
      client.send(
        new ListPartsCommand({
          Bucket: bucket,
          Key: key,
          UploadId: uploadId,
          MaxParts: 1000,
        }),
      ),
    );
    if (!result.ok) {
      if (isS3NotFoundError(result.error)) {
        const name =
          typeof result.error === "object" &&
          result.error !== null &&
          "name" in result.error
            ? result.error.name
            : undefined;
        return {
          parts: null,
          providerError:
            name === "NotFound" ||
            name === "NoSuchKey" ||
            name === "NoSuchUpload"
              ? name
              : "other",
          ...s3ErrorMetadata(result.error),
        };
      }
      throw result.error;
    }
    return {
      parts: (result.value.Parts ?? []).map((part) => {
        if (part.PartNumber === undefined || part.ETag === undefined) {
          throw new Error("R2 returned incomplete multipart part metadata");
        }
        return { partNumber: part.PartNumber, etag: part.ETag };
      }),
    };
  });
}

async function finishMultipartUpload(
  client: S3Client,
  { bucket, key, uploadId }: MultipartLocation,
  parts: readonly MultipartS3Part[],
  signal?: AbortSignal,
): Promise<void> {
  await client.send(
    new CompleteMultipartUploadCommand({
      Bucket: bucket,
      Key: key,
      UploadId: uploadId,
      MultipartUpload: {
        Parts: parts.map((part) => {
          return { ETag: part.etag, PartNumber: part.partNumber };
        }),
      },
    }),
    { abortSignal: signal },
  );
}

export function completeMultipartS3Upload(
  bucket: string,
  key: string,
  uploadId: string,
  parts: readonly MultipartS3Part[],
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get): Promise<void> => {
    const client = get(s3ClientForBucket(bucket));
    await finishMultipartUpload(
      client,
      { bucket, key, uploadId },
      parts,
      signal,
    );
  });
}

async function cancelMultipartUpload(
  client: S3Client,
  { bucket, key, uploadId }: MultipartLocation,
  signal?: AbortSignal,
): Promise<void> {
  await client.send(
    new AbortMultipartUploadCommand({
      Bucket: bucket,
      Key: key,
      UploadId: uploadId,
    }),
    { abortSignal: signal },
  );
}

export function abortMultipartS3Upload(
  bucket: string,
  key: string,
  uploadId: string,
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get): Promise<void> => {
    const client = get(s3ClientForBucket(bucket));
    await cancelMultipartUpload(client, { bucket, key, uploadId }, signal);
  });
}

function generatePresignedPutUrlWithClient(
  client$: Computed<S3Client>,
  options: {
    readonly bucket: string;
    readonly key: string;
    readonly contentType: string;
    readonly metadata?: Readonly<Record<string, string>>;
    readonly contentLength?: number;
    readonly expiresInSeconds?: number;
    readonly immutableChecksum?: string;
    readonly checksumSha256?: string;
    readonly expectedEtag?: string | null;
  },
  signal?: AbortSignal,
): Computed<Promise<string>> {
  return computed(async (get): Promise<string> => {
    const client = get(client$);
    const { bucket, key, contentType } = options;
    await get(
      publicArtifactWriteRegistration(
        bucket,
        { key, contentType, metadata: options.metadata },
        signal,
      ),
    );
    const metadataHeaders = options.metadata
      ? s3MetadataHeaders(options.metadata)
      : undefined;
    const checksumSha256 = options.checksumSha256 ?? options.immutableChecksum;
    const expectedEtag =
      options.expectedEtag !== undefined
        ? options.expectedEtag
        : options.immutableChecksum
          ? null
          : undefined;
    const conditionHeader =
      expectedEtag === null
        ? "if-none-match"
        : expectedEtag
          ? "if-match"
          : undefined;
    const command = new PutObjectCommand({
      Bucket: bucket,
      Key: key,
      ContentType: contentType,
      Metadata: options.metadata,
      ContentLength: options.contentLength,
      ...(expectedEtag === null ? { IfNoneMatch: "*" } : {}),
      ...(expectedEtag ? { IfMatch: expectedEtag } : {}),
      ...(checksumSha256 ? { ChecksumSHA256: checksumSha256 } : {}),
    });
    const signable = [
      ...(options.contentLength !== undefined ? ["content-length"] : []),
      ...(conditionHeader ? [conditionHeader, "content-type"] : []),
    ];
    return getSignedUrl(client, command, {
      expiresIn: options.expiresInSeconds ?? PRESIGNED_URL_TTL_SECONDS,
      ...(signable.length > 0 ? { signableHeaders: new Set(signable) } : {}),
      unhoistableHeaders: new Set([
        ...Object.keys(metadataHeaders ?? {}),
        ...(checksumSha256 ? ["x-amz-checksum-sha256"] : []),
      ]),
    });
  });
}

export function generateHostedSitesPresignedPutUrl(
  bucket: string,
  key: string,
  contentType: string,
  immutable?: {
    readonly contentLength: number;
    readonly immutableChecksum: string;
  },
): Computed<Promise<string>> {
  return generatePresignedPutUrlWithClient(hostedSitesPublicS3Client$, {
    bucket,
    key: hostedKey(key),
    contentType,
    ...immutable,
  });
}

export function generateHostedSitesPresignedGetUrl(
  bucket: string,
  key: string,
): Computed<Promise<string>> {
  return generatePresignedGetUrlWithClient(
    hostedSitesPublicS3Client$,
    bucket,
    hostedKey(key),
  );
}

export function generatePresignedGetUrl(
  bucket: string,
  key: string,
  filename?: string,
  usePublicEndpoint = false,
): Computed<Promise<string>> {
  return generatePresignedGetUrlWithClient(
    s3ClientForBucket(bucket, usePublicEndpoint),
    bucket,
    key,
    {
      filename,
      responseCacheControl:
        bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")
          ? PRIVATE_ARTIFACT_CACHE_CONTROL
          : undefined,
    },
  );
}

/** Use the same clock for the signature and its advertised expiration. */
export const generateArtifactPreviewUrl$ = command(
  async (
    { get },
    bucket: string,
    key: string,
    options: {
      readonly signingDate: Date;
    },
    signal: AbortSignal,
  ): Promise<{ url: string; expiresAt: string }> => {
    const signingDate = new Date(
      Math.floor(options.signingDate.getTime() / 1000) * 1000,
    );
    const sign = get(presignedGetUrlSignerForBucket(bucket, true));
    const url = await sign(bucket, key, {
      signingDate,
      responseCacheControl:
        bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")
          ? PRIVATE_ARTIFACT_CACHE_CONTROL
          : undefined,
    });
    signal.throwIfAborted();
    return {
      url,
      expiresAt: new Date(
        signingDate.getTime() + PRESIGNED_URL_TTL_SECONDS * 1000,
      ).toISOString(),
    };
  },
);

function generatePresignedGetUrlWithClient(
  client$: Computed<S3Client>,
  bucket: string,
  key: string,
  options?: {
    readonly filename?: string;
    readonly responseCacheControl?: string;
  },
): Computed<Promise<string>> {
  return computed((get): Promise<string> => {
    return signPresignedGetUrl(get(client$), bucket, key, options);
  });
}

/** Sign with an already resolved client without allocating a signal. */
function signPresignedGetUrl(
  client: S3Client,
  bucket: string,
  key: string,
  options?: {
    readonly expiresInSeconds?: number;
    readonly ifMatch?: string;
    readonly filename?: string;
    readonly responseCacheControl?: string;
    readonly signingDate?: Date;
  },
): Promise<string> {
  const command = new GetObjectCommand({
    Bucket: bucket,
    Key: key,
    ...(options?.ifMatch ? { IfMatch: options.ifMatch } : {}),
    ...(options?.responseCacheControl
      ? { ResponseCacheControl: options.responseCacheControl }
      : {}),
    ...(options?.filename
      ? {
          ResponseContentDisposition: `attachment; filename*=UTF-8''${encodeURIComponent(
            options.filename,
          ).replace(/['()*]/gu, (character) => {
            return `%${character.charCodeAt(0).toString(16).toUpperCase()}`;
          })}`,
        }
      : {}),
  });
  return getSignedUrl(client, command, {
    expiresIn: options?.expiresInSeconds ?? PRESIGNED_URL_TTL_SECONDS,
    ...(options?.ifMatch ? { signableHeaders: new Set(["if-match"]) } : {}),
    ...(options?.signingDate ? { signingDate: options.signingDate } : {}),
  });
}

// The Node SDK merges both default profile files even with explicit R2 keys.
// Check their presence once per environment and leave parsing to the SDK.
function needsDefaultAwsProfileLookup() {
  if (currentRequestRuntime()) {
    return false;
  }
  const home = optionalEnv("HOME") ?? optionalEnv("USERPROFILE");
  // The SDK resolves HOMEDRIVE + HOMEPATH before consulting os.homedir().
  if (!home && optionalEnv("HOMEPATH")) {
    return true;
  }
  const directory = join(home ?? homedir(), ".aws");
  return (
    existsSync(join(directory, "config")) ||
    existsSync(join(directory, "credentials"))
  );
}

// Each environment fixes the storage bucket, credential identity and cache policy.
const contentBundleSigning = envSingleton(() => {
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const privateBucket = bucket === env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
  const responseCacheControl = privateBucket
    ? PRIVATE_ARTIFACT_CACHE_CONTROL
    : undefined;
  const credentials = privateBucket
    ? privateArtifactsS3Credentials()
    : bucket === env("R2_USER_ARTIFACTS_BUCKET_NAME")
      ? userArtifactsS3Credentials()
      : defaultS3Credentials();
  // SDK overrides can change the endpoint or the signed checksum query field.
  const checksum = optionalEnv("AWS_RESPONSE_CHECKSUM_VALIDATION");
  const sdkOverrides =
    (checksum !== undefined && checksum !== "WHEN_SUPPORTED") ||
    optionalEnv("AWS_PROFILE") ||
    optionalEnv("AWS_CONFIG_FILE") ||
    optionalEnv("AWS_SHARED_CREDENTIALS_FILE") ||
    optionalEnv("AWS_USE_FIPS_ENDPOINT") === "true" ||
    optionalEnv("AWS_USE_DUALSTACK_ENDPOINT") === "true" ||
    needsDefaultAwsProfileLookup();
  const config = {
    ...s3Settings(),
    endpoint: internalS3Endpoint(),
    bucket,
    credentials,
    responseCacheControl,
    expiresIn: PRESIGNED_URL_TTL_SECONDS,
  };
  return {
    config,
    sign: sdkOverrides ? undefined : createContentBundleUrlSigner(config),
  };
});

export const signContentBundleGetUrls$ = command(
  async (
    { get },
    keys: readonly string[],
    signingDate: Date,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const firstKey = keys[0];
    if (firstKey === undefined) {
      return [];
    }
    const { config, sign } = contentBundleSigning();
    if (sign) {
      return sign(keys, signingDate);
    }

    const { bucket, responseCacheControl } = config;
    const sdkSign = get(presignedGetUrlSignerForBucket(bucket));
    const signKey = (key: string) => {
      return sdkSign(bucket, key, { signingDate, responseCacheControl });
    };
    const firstUrl = await signKey(firstKey);
    signal.throwIfAborted();
    if (keys.length === 1) {
      return [firstUrl];
    }
    const matched = matchContentBundleUrlSigner(
      config,
      signingDate,
      firstKey,
      firstUrl,
    );
    const remaining = keys.slice(1);
    const urls = matched
      ? remaining.map(matched)
      : await joinAll(remaining.map(signKey));
    signal.throwIfAborted();
    return [firstUrl, ...urls];
  },
);

/** Sign from plain request data through a preconstructed bucket client. */
export const signPresignedGetUrl$ = command(
  async (
    { get },
    args: {
      readonly bucket: string;
      readonly key: string;
      readonly publicEndpoint: boolean;
      readonly expiresInSeconds?: number;
      readonly ifMatch?: string;
      readonly filename?: string;
      readonly responseCacheControl?: string;
      readonly signingDate?: Date;
    },
  ): Promise<string> => {
    return await signPresignedGetUrl(
      get(s3ClientForBucket(args.bucket, args.publicEndpoint)),
      args.bucket,
      args.key,
      args,
    );
  },
);

export function putS3Object(
  bucket: string,
  key: string,
  body: string | Buffer,
  contentType: string,
  options?:
    | AbortSignal
    | {
        readonly signal?: AbortSignal;
        readonly metadata?: Readonly<Record<string, string>>;
      },
): Computed<Promise<void>> {
  const writeOptions = isAbortSignal(options) ? { signal: options } : options;
  return putS3ObjectWithClient(
    s3ClientForBucket(bucket),
    {
      bucket,
      key,
      body,
      contentType,
      metadata: writeOptions?.metadata,
    },
    writeOptions?.signal,
  );
}

interface PutS3ObjectArgs {
  readonly bucket: string;
  readonly key: string;
  readonly body: string | Buffer;
  readonly contentType: string;
  readonly metadata?: Readonly<Record<string, string>>;
  readonly ifNoneMatch?: "*";
  readonly ifMatch?: string;
  readonly cacheControl?: string;
}

// Conditional writes use S3's existing atomic 412 contract.
function writableBucket(client$: Computed<S3Client>, args: PutS3ObjectArgs) {
  return args.ifNoneMatch || args.ifMatch
    ? undefined
    : boundBucket(client$, args.bucket);
}

async function writeObject(
  client: S3Client | R2Bucket,
  args: PutS3ObjectArgs,
  signal?: AbortSignal,
): Promise<string | undefined> {
  signal?.throwIfAborted();
  if (!("send" in client)) {
    const result = await client.put(args.key, args.body, {
      httpMetadata: {
        contentType: args.contentType,
        cacheControl: args.cacheControl,
      },
      customMetadata: args.metadata,
    });
    signal?.throwIfAborted();
    return result.httpEtag;
  }
  const result = await client.send(
    new PutObjectCommand({
      Bucket: args.bucket,
      Key: args.key,
      Body: args.body,
      ContentType: args.contentType,
      Metadata: args.metadata,
      ...(args.cacheControl === undefined
        ? {}
        : { CacheControl: args.cacheControl }),
      ...(args.ifMatch === undefined ? {} : { IfMatch: args.ifMatch }),
      ...(args.ifNoneMatch === undefined
        ? {}
        : { IfNoneMatch: args.ifNoneMatch }),
    }),
    signal ? { abortSignal: signal } : undefined,
  );
  return result.ETag;
}

/** Write plain request data using the adapter's existing bucket clients. */
export const putS3Object$ = command(
  async (
    { get },
    args: PutS3ObjectArgs,
    signal?: AbortSignal,
  ): Promise<string | undefined> => {
    const registryBucket = publicArtifactWriteRegistrationBucket(
      args.bucket,
      args,
    );
    if (registryBucket !== null) {
      await registerLegacyArtifactWrite(
        get(hostedSitesS3Client$),
        registryBucket,
        args,
        signal,
      );
    }
    const client$ = s3ClientForBucket(args.bucket);
    return await writeObject(
      writableBucket(client$, args) ?? get(client$),
      args,
      signal,
    );
  },
);

function isAbortSignal(value: unknown): value is AbortSignal {
  return (
    typeof value === "object" &&
    value !== null &&
    "aborted" in value &&
    "addEventListener" in value
  );
}

function putS3ObjectWithClient(
  client$: Computed<S3Client>,
  args: PutS3ObjectArgs,
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get): Promise<void> => {
    await get(sendPutS3Object(client$, args, signal));
  });
}

function sendPutS3Object(
  client$: Computed<S3Client>,
  args: PutS3ObjectArgs,
  signal?: AbortSignal,
): Computed<Promise<string | undefined>> {
  return computed(async (get) => {
    await get(publicArtifactWriteRegistration(args.bucket, args, signal));
    return await writeObject(
      writableBucket(client$, args) ?? get(client$),
      args,
      signal,
    );
  });
}

/**
 * The PutObject response already carries the stored object's ETag. A caller
 * that writes its own bytes therefore needs no follow-up HeadObject to learn
 * the revision it just created.
 */
export function putS3ObjectReturningEtag(
  bucket: string,
  key: string,
  body: string | Buffer,
  contentType: string,
  signal?: AbortSignal,
): Computed<Promise<string>> {
  return computed(async (get): Promise<string> => {
    const stored = await get(
      sendPutS3Object(
        s3ClientForBucket(bucket),
        { bucket, key, body, contentType },
        signal,
      ),
    );
    if (!stored) {
      throw new Error(`S3 put returned no revision for ${key}`);
    }
    return stored;
  });
}

const IMMUTABLE_CACHE_CONTROL = "public, max-age=31536000, immutable";

export function isS3PreconditionFailedError(error: unknown): boolean {
  const candidate = error as {
    readonly name?: string;
    readonly $metadata?: { readonly httpStatusCode?: number };
  };
  return (
    candidate.name === "PreconditionFailed" ||
    candidate.$metadata?.httpStatusCode === 412
  );
}

// Workers buffer outgoing node:http requests. Keep the GET's Web stream
// intact through the PUT, using the original bucket-specific credentials.
function streamingS3Client(credentials: () => S3Credentials) {
  return computed(() => {
    return new S3Client({
      ...s3Settings(),
      endpoint: internalS3Endpoint(),
      credentials: credentials(),
      requestChecksumCalculation: "WHEN_REQUIRED",
      requestHandler: new FetchHttpHandler({
        requestInit: () => {
          return { redirect: "manual" };
        },
      }),
    });
  });
}

const prefillStreamReader$ = streamingS3Client(prefillReaderCredentials);
const privateStreamWriter$ = streamingS3Client(privateArtifactsS3Credentials);

interface AttachmentTransfer {
  readonly previouslyReserved: boolean;
  readonly sourceBucket: string;
  readonly sourceKey: string;
  readonly destination: {
    readonly bucket: string;
    readonly key: string;
    readonly metadata: Readonly<Record<string, string>>;
  };
  readonly contentType: string;
  readonly size: number;
  readonly sha256: string;
}

// A conditional PUT can lose a race before R2 checks its request body.
// Verify the winner, including objects written before checksum headers.
async function verifyExistingAttachment(
  client: S3Client,
  args: AttachmentTransfer,
  signal: AbortSignal,
): Promise<void> {
  const { bucket, key } = args.destination;
  const response = await client.send(
    new GetObjectCommand({ Bucket: bucket, Key: key }),
    { abortSignal: signal },
  );
  if (
    response.ContentLength !== args.size ||
    !isAsyncIterableByteStream(response.Body)
  ) {
    closeS3Body(response.Body);
    throw new Error("Existing attachment size mismatch");
  }
  const hash = createHash("sha256");
  let size = 0;
  for await (const chunk of response.Body) {
    signal.throwIfAborted();
    size += chunk.byteLength;
    if (size > args.size) {
      throw new Error("Existing attachment exceeds its declared size");
    }
    hash.update(chunk);
  }
  if (size !== args.size || hash.digest("hex") !== args.sha256) {
    throw new Error("Existing attachment digest mismatch");
  }
}

// Workers derives Content-Length from the body, ignoring the signed header.
// The SDK's checksum stream can lose the source stream's known length.
declare const FixedLengthStream: new (size: number) => TransformStream<
  Uint8Array,
  Uint8Array
> & {
  readonly readable: R2ReadableStream;
};

/** Preserve the credential check when selecting the native private binding. */
function privateInputBinding(bucket: string) {
  if (s3ClientForBucket(bucket) !== privateArtifactsS3Client$) {
    throw new Error("Invalid private input bucket");
  }
  return boundBucket(privateArtifactsS3Client$, bucket);
}

export interface PrivateInputMultipart {
  uploadPart(partNumber: number, body: Uint8Array): Promise<MultipartS3Part>;
  complete(parts: MultipartS3Part[]): Promise<unknown>;
  abort(): Promise<void>;
}

/** One provider upload per import. Only the caller owns its part buffers. */
export const startPrivateInputMultipart$ = command(
  async (
    { get },
    input: MultipartDestination,
    signal: AbortSignal,
  ): Promise<PrivateInputMultipart> => {
    const { bucket, key, contentType, metadata } = input;
    const binding = privateInputBinding(bucket);
    if (binding) {
      // The caller must own the handle before checking for cancellation so it
      // can abort this upload if the request ended during creation.
      return await binding.createMultipartUpload(key, {
        httpMetadata: { contentType },
        customMetadata: metadata,
      });
    }
    const client = get(privateArtifactsS3Client$);
    const uploadId = await startMultipartUpload(client, input, signal);
    const location = { bucket, key, uploadId };
    return {
      uploadPart(partNumber, body) {
        return sendMultipartPart(
          client,
          { ...location, partNumber, body },
          signal,
        );
      },
      complete(parts) {
        return finishMultipartUpload(client, location, parts, signal);
      },
      abort() {
        // Cancellation of the transfer must not prevent cleanup.
        return cancelMultipartUpload(
          client,
          location,
          AbortSignal.timeout(15_000),
        );
      },
    };
  },
);

export const putPrivateInputStream$ = command(
  async (
    { get },
    args: {
      readonly bucket: string;
      readonly key: string;
      readonly contentType: string;
      readonly metadata: Readonly<Record<string, string>>;
      readonly body: ReadableStream<Uint8Array>;
      readonly size: number;
    },
    signal: AbortSignal,
  ) => {
    const binding = privateInputBinding(args.bucket);
    const fixed = new FixedLengthStream(args.size);
    const body = args.body.pipeThrough(fixed, { signal });
    if (binding) {
      await binding.put(args.key, fixed.readable, {
        customMetadata: args.metadata,
        httpMetadata: { contentType: args.contentType },
      });
      signal.throwIfAborted();
      return;
    }
    await get(privateStreamWriter$).send(
      new PutObjectCommand({
        Bucket: args.bucket,
        Key: args.key,
        Body: body,
        ContentLength: args.size,
        ContentType: args.contentType,
        Metadata: args.metadata,
      }),
      { abortSignal: signal },
    );
  },
);

export const streamPrivateAttachment$ = command(
  async ({ get }, args: AttachmentTransfer, signal: AbortSignal) => {
    const { sourceBucket, sourceKey, destination } = args;
    const reader$ =
      sourceBucket === env("R2_PREFILL_BUCKET_NAME")
        ? prefillStreamReader$
        : undefined;
    if (
      !reader$ ||
      destination.bucket !== env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")
    ) {
      throw new Error("Invalid attachment storage configuration");
    }
    const writer = get(privateStreamWriter$);
    if (args.previouslyReserved) {
      // A prior attempt can have stored bytes even if it never marked the row ready.
      const existing = await settle(
        verifyExistingAttachment(writer, args, signal),
        signal,
      );
      if (existing.ok) {
        return;
      }
      if (!isS3NotFoundError(existing.error)) {
        throw existing.error;
      }
    }
    const source = await get(reader$).send(
      new GetObjectCommand({ Bucket: sourceBucket, Key: sourceKey }),
      { abortSignal: signal },
    );
    signal.throwIfAborted();
    if (!source.Body || source.ContentLength !== args.size) {
      closeS3Body(source.Body);
      throw new Error("Source attachment size mismatch");
    }
    const body =
      typeof FixedLengthStream !== "undefined" &&
      source.Body instanceof ReadableStream
        ? source.Body.pipeThrough(new FixedLengthStream(args.size))
        : source.Body;
    // R2 validates the signed checksum before committing this single PUT.
    const written = await settle(
      writer.send(
        new PutObjectCommand({
          Bucket: destination.bucket,
          Key: destination.key,
          Body: body,
          ContentLength: args.size,
          ChecksumSHA256: Buffer.from(args.sha256, "hex").toString("base64"),
          IfNoneMatch: "*",
          CacheControl: IMMUTABLE_CACHE_CONTROL,
          ContentType: args.contentType,
          Metadata: destination.metadata,
        }),
        { abortSignal: signal },
      ),
      signal,
    );
    if (!written.ok) {
      // Fetch owns a locked request stream and cancels it on transport failure.
      if (!("locked" in body && body.locked)) {
        closeS3Body(body);
      }
      if (!isS3PreconditionFailedError(written.error)) {
        throw written.error;
      }
      await verifyExistingAttachment(writer, args, signal);
    }
  },
);

/**
 * Upload an object exactly once. An existing key is an idempotent success, so
 * callers can safely retry without changing bytes behind an immutable URL.
 */
export function putImmutableS3Object(
  bucket: string,
  key: string,
  body: string | Buffer,
  contentType: string,
  options?:
    | AbortSignal
    | {
        readonly signal?: AbortSignal;
        readonly metadata?: Readonly<Record<string, string>>;
        readonly contentEncoding?: string;
      },
): Computed<Promise<void>> {
  const writeOptions = isAbortSignal(options) ? { signal: options } : options;
  return putImmutableS3ObjectWithOptions(
    {
      bucket,
      key,
      body,
      contentType,
      metadata: writeOptions?.metadata,
      contentEncoding: writeOptions?.contentEncoding,
      cacheControl: IMMUTABLE_CACHE_CONTROL,
    },
    writeOptions?.signal,
  );
}

function putImmutableS3ObjectWithOptions(
  args: {
    readonly bucket: string;
    readonly key: string;
    readonly body: string | Buffer;
    readonly contentType: string;
    readonly metadata?: Readonly<Record<string, string>>;
    readonly contentEncoding?: string;
    readonly cacheControl: string;
  },
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return computed(async (get): Promise<void> => {
    const { bucket, key, body, contentType } = args;
    const client = get(s3ClientForBucket(bucket));
    await get(
      publicArtifactWriteRegistration(
        bucket,
        { key, contentType, metadata: args.metadata },
        signal,
      ),
    );
    const uploaded = await settle(
      client.send(
        new PutObjectCommand({
          Bucket: bucket,
          Key: key,
          Body: body,
          ContentType: contentType,
          ContentEncoding: args.contentEncoding,
          Metadata: args.metadata,
          CacheControl: args.cacheControl,
          IfNoneMatch: "*",
        }),
        signal ? { abortSignal: signal } : undefined,
      ),
    );
    if (!uploaded.ok && !isS3PreconditionFailedError(uploaded.error)) {
      throw uploaded.error;
    }
  });
}

/** Server-side immutable sharing copies never receive upload credentials. */
export function copyArtifactShareObject(
  args: {
    readonly bucket: string;
    readonly sourceKey: string;
    readonly targetKey: string;
    readonly hosted: boolean;
  },
  signal: AbortSignal,
): Computed<Promise<void>> {
  const { bucket, sourceKey, targetKey, hosted } = args;
  return computed(async (get) => {
    const client = get(
      hosted ? hostedSitesS3Client$ : s3ClientForBucket(bucket),
    );
    await client.send(
      new CopyObjectCommand({
        Bucket: bucket,
        Key: hosted ? hostedKey(targetKey) : targetKey,
        CopySource: `${bucket}/${(hosted ? hostedKey(sourceKey) : sourceKey).split("/").map(encodeURIComponent).join("/")}`,
      }),
      { abortSignal: signal },
    );
  });
}

/** Body and validator must describe the same source revision. */
export function readHostedSiteSnapshotSource(
  bucket: string,
  key: string,
  signal: AbortSignal,
) {
  return computed(async (get) => {
    const response = await getObject(
      boundBucket(hostedSitesS3Client$, bucket) ?? get(hostedSitesS3Client$),
      bucket,
      hostedKey(key),
      signal,
    );
    const buffer = await readS3ObjectBody(
      response,
      key,
      { maxBytes: 4 * 1024 * 1024 },
      signal,
    );
    if (!response.ETag) {
      throw new Error("Hosted snapshot source has no storage revision");
    }
    return { buffer, etag: response.ETag };
  });
}

/** Publish independent bytes without changing the source object's access. */
export const copyPublicArtifactObject$ = command(
  async (
    { get },
    args: {
      readonly sourceKey: string;
      readonly key: string;
      readonly filename: string;
      readonly contentType: string;
      readonly size: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const bucket = env("R2_USER_ARTIFACTS_BUCKET_NAME");
    const client = get(s3ClientForBucket(bucket));
    const source = { Bucket: bucket, Key: args.sourceKey };
    const head = await client.send(new HeadObjectCommand(source), {
      abortSignal: signal,
    });
    signal.throwIfAborted();
    if (head.ContentLength !== args.size || !head.ETag) {
      throw new Error("Shared attachment source changed or has no ETag");
    }
    const metadata = {
      filename: encodeURIComponent(args.filename),
      "public-brand": linkLayoutSegment(CURRENT_LINK_LAYOUT),
    };
    await get(
      publicArtifactWriteRegistration(
        bucket,
        {
          key: args.key,
          contentType: args.contentType,
          metadata,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    const target = {
      Bucket: bucket,
      Key: args.key,
      ContentType: args.contentType,
      CacheControl: IMMUTABLE_CACHE_CONTROL,
      Metadata: metadata,
    };
    await client.send(
      new CopyObjectCommand({
        ...target,
        CopySource: `${bucket}/${args.sourceKey.split("/").map(encodeURIComponent).join("/")}`,
        CopySourceIfMatch: head.ETag,
        MetadataDirective: "REPLACE",
      }),
      { abortSignal: signal },
    );
    signal.throwIfAborted();
  },
);

/** Read the body and revision validator from the same strongly consistent read. */
export function readArtifactSharePolicyObject(
  bucket: string,
  key: string,
  signal: AbortSignal,
) {
  return computed(async (get) => {
    const response = await getObject(
      boundBucket(hostedSitesS3Client$, bucket) ?? get(hostedSitesS3Client$),
      bucket,
      hostedKey(key),
      signal,
    );
    const buffer = await readS3ObjectBody(response, key, {}, signal);
    if (!response.ETag) {
      throw new Error("Artifact sharing policy has no storage revision");
    }
    return { buffer, etag: response.ETag };
  });
}

/** Read a policy under the caller's cancellation without constructing a signal. */
export const readArtifactSharePolicyObject$ = command(
  async (
    { get },
    args: { readonly bucket: string; readonly key: string },
    signal: AbortSignal,
  ) => {
    const response = await getObject(
      boundBucket(hostedSitesS3Client$, args.bucket) ??
        get(hostedSitesS3Client$),
      args.bucket,
      hostedKey(args.key),
      signal,
    );
    const buffer = await readS3ObjectBody(response, args.key, {}, signal);
    if (!response.ETag) {
      throw new Error("Artifact sharing policy has no storage revision");
    }
    return { buffer, etag: response.ETag };
  },
);

/** A delayed writer cannot overwrite a policy acknowledged by a newer writer. */
export function writeArtifactSharePolicyObject(
  bucket: string,
  key: string,
  body: string,
  etag: string | null,
  signal: AbortSignal,
) {
  return computed(async (get): Promise<void> => {
    await get(hostedSitesS3Client$).send(
      new PutObjectCommand({
        Bucket: bucket,
        Key: hostedKey(key),
        Body: body,
        ContentType: "application/json",
        ...(etag === null ? { IfNoneMatch: "*" } : { IfMatch: etag }),
      }),
      { abortSignal: signal },
    );
  });
}

export function putHostedSitesS3Object(
  bucket: string,
  key: string,
  body: string | Buffer,
  contentType: string,
  signal?: AbortSignal,
): Computed<Promise<void>> {
  return putS3ObjectWithClient(
    hostedSitesS3Client$,
    {
      bucket,
      key: hostedKey(key),
      body,
      contentType,
    },
    signal,
  );
}

/** An exact, bounded range from an immutable source revision. */
export function readS3ObjectRange(
  args: {
    readonly bucket: string;
    readonly key: string;
    readonly offset: number;
    readonly length: number;
    readonly etag?: string;
  },
  signal: AbortSignal,
): Computed<Promise<Buffer>> {
  return computed(async (get) => {
    signal.throwIfAborted();
    if (args.length === 0) {
      return Buffer.alloc(0);
    }
    if (
      !Number.isSafeInteger(args.offset) ||
      args.offset < 0 ||
      !Number.isSafeInteger(args.length) ||
      args.length < 0 ||
      args.length > 16 * 1024 * 1024
    ) {
      throw new Error("Invalid bounded storage range");
    }
    const response = await get(s3ClientForBucket(args.bucket)).send(
      new GetObjectCommand({
        Bucket: args.bucket,
        Key: args.key,
        Range: `bytes=${args.offset}-${args.offset + args.length - 1}`,
        IfMatch: args.etag,
      }),
      { abortSignal: signal },
    );
    signal.throwIfAborted();
    const body = await readS3ObjectBody(
      response,
      args.key,
      { maxBytes: args.length },
      signal,
    );
    signal.throwIfAborted();
    if (
      body.length !== args.length ||
      !response.ContentRange?.startsWith(
        `bytes ${args.offset}-${args.offset + args.length - 1}/`,
      )
    ) {
      throw new Error("Storage returned an incomplete or mismatched range");
    }
    return body;
  });
}

export type S3ObjectHead =
  | { readonly kind: "missing" }
  | {
      readonly kind: "found";
      readonly contentLength: number | undefined;
      readonly contentType: string | undefined;
      readonly lastModified: Date | undefined;
      readonly metadata: Readonly<Record<string, string>>;
      readonly etag?: string;
    };

export function isS3NotFoundError(error: unknown): boolean {
  const candidate = error as {
    readonly name?: string;
    readonly $metadata?: { readonly httpStatusCode?: number };
  };
  return (
    candidate.name === "NotFound" ||
    candidate.name === "NoSuchKey" ||
    candidate.name === "NoSuchUpload" ||
    candidate.$metadata?.httpStatusCode === 404
  );
}

export function s3ObjectHead(
  bucket: string,
  key: string,
  signal?: AbortSignal,
): Computed<Promise<S3ObjectHead>> {
  return computed(async (get): Promise<S3ObjectHead> => {
    const client$ = s3ClientForBucket(bucket);
    return await objectHead(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      key,
      signal,
    );
  });
}

export const s3ObjectHead$ = command(
  async ({ get }, bucket: string, key: string, signal: AbortSignal) => {
    const client$ = s3ClientForBucket(bucket);
    return await objectHead(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      key,
      signal,
    );
  },
);

async function lookupObject(
  client: S3Client | R2Bucket,
  bucket: string,
  key: string,
  signal?: AbortSignal,
) {
  signal?.throwIfAborted();
  if (!("send" in client)) {
    const object = await client.head(key);
    signal?.throwIfAborted();
    return object ?? undefined;
  }
  const result = await settle(
    client.send(new HeadObjectCommand({ Bucket: bucket, Key: key }), {
      abortSignal: signal,
    }),
  );
  signal?.throwIfAborted();
  if (result.ok) {
    return result.value;
  }
  if (isS3NotFoundError(result.error)) {
    return undefined;
  }
  throw result.error;
}

async function objectHead(
  client: S3Client | R2Bucket,
  bucket: string,
  key: string,
  signal?: AbortSignal,
): Promise<S3ObjectHead> {
  const object = await lookupObject(client, bucket, key, signal);
  if (!object) {
    return { kind: "missing" };
  }
  if ("httpEtag" in object) {
    return {
      kind: "found",
      contentLength: object.size,
      contentType: object.httpMetadata?.contentType,
      lastModified: object.uploaded,
      metadata: object.customMetadata ?? {},
      etag: object.httpEtag,
    };
  }
  return {
    kind: "found",
    contentLength: object.ContentLength,
    contentType: object.ContentType,
    lastModified: object.LastModified,
    metadata: object.Metadata ?? {},
    etag: object.ETag,
  };
}

export function s3ObjectExists(
  bucket: string,
  key: string,
): Computed<Promise<boolean>> {
  const client$ = s3ClientForBucket(bucket);
  return computed(async (get) => {
    const object = await lookupObject(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      key,
    );
    return object !== undefined;
  });
}

export const checkS3ObjectExists$ = command(
  async (
    { get },
    bucket: string,
    key: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const client$ = s3ClientForBucket(bucket);
    const object = await lookupObject(
      boundBucket(client$, bucket) ?? get(client$),
      bucket,
      key,
      signal,
    );
    return object !== undefined;
  },
);

export const headHostedSiteFileSize$ = command(
  async ({ get }, bucket: string, key: string, signal: AbortSignal) => {
    const head = await objectHead(
      boundBucket(hostedSitesS3Client$, bucket) ?? get(hostedSitesS3Client$),
      bucket,
      hostedKey(key),
      signal,
    );
    if (head.kind === "missing") {
      return undefined;
    }
    if (head.contentLength === undefined) {
      throw new Error("Hosted file metadata is missing the content length");
    }
    return head.contentLength;
  },
);

/** One small page, including uploads whose creation receipt was never saved. */
export function listMultipartS3UploadsPage(
  bucket: string,
  prefix: string,
  signal: AbortSignal,
): Computed<
  Promise<{
    readonly uploads: readonly {
      readonly key: string;
      readonly uploadId: string;
      readonly initiated: Date;
    }[];
    readonly isTruncated: boolean;
  }>
> {
  return computed(async (get) => {
    signal.throwIfAborted();
    const response = await get(s3ClientForBucket(bucket)).send(
      new ListMultipartUploadsCommand({
        Bucket: bucket,
        Prefix: prefix,
        MaxUploads: 10,
      }),
      { abortSignal: signal },
    );
    signal.throwIfAborted();
    const uploads = (response.Uploads ?? []).map((upload) => {
      if (!upload.Key || !upload.UploadId || !upload.Initiated) {
        throw new Error("R2 returned incomplete multipart upload metadata");
      }
      return {
        key: upload.Key,
        uploadId: upload.UploadId,
        initiated: upload.Initiated,
      };
    });
    return { uploads, isTruncated: response.IsTruncated === true };
  });
}

/** Delete-first pagination lets cleanup resume without an expiring R2 cursor. */
export function listUserExportStagingPage(
  bucket: string,
  prefix: string,
  signal: AbortSignal,
): Computed<
  Promise<{ readonly keys: readonly string[]; readonly isTruncated: boolean }>
> {
  return computed(async (get) => {
    signal.throwIfAborted();
    const response = await get(s3ClientForBucket(bucket)).send(
      new ListObjectsV2Command({
        Bucket: bucket,
        Prefix: prefix,
        MaxKeys: 1000,
      }),
      { abortSignal: signal },
    );
    signal.throwIfAborted();
    const keys = (response.Contents ?? []).map((object) => {
      if (!object.Key || !object.Key.startsWith(prefix)) {
        throw new Error(
          "R2 returned an object outside the export cleanup prefix",
        );
      }
      return object.Key;
    });
    return { keys, isTruncated: response.IsTruncated === true };
  });
}
