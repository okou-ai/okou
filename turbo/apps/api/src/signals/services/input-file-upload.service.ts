import { createHash } from "node:crypto";
import { command } from "ccstate";
import {
  abortMultipartS3Upload,
  completeMultipartS3Upload,
  createMultipartS3Upload,
  privateInputBinding,
  putPrivateInputStream$,
  putS3Object$,
  uploadMultipartS3Part,
  type MultipartS3Part,
} from "../external/s3";
import { onRejection, settleIncludingAbort } from "../utils";
import { privateArtifactsBucket } from "./private-artifact-storage.service";

export class InputFileImportError extends Error {
  constructor(
    readonly code:
      | "download-failed"
      | "too-large"
      | "unsupported-type"
      | "html-response"
      | "invalid-url",
    message: string,
    readonly statusCode?: number,
  ) {
    super(message);
    this.name = "InputFileImportError";
  }
}

const PART_BYTES = 5 * 1024 * 1024;

interface PrivateInput {
  readonly key: string;
  readonly metadata: Readonly<Record<string, string>>;
  readonly contentType: string;
}

function responseLength(response: Response, maxBytes: number) {
  const header = response.headers.get("content-length");
  if (header === null || response.headers.has("content-encoding")) {
    return undefined;
  }
  const length = Number(header);
  if (!Number.isSafeInteger(length) || length <= 0) {
    throw new InputFileImportError("download-failed", "Invalid file length");
  }
  if (length > maxBytes) {
    throw new InputFileImportError("too-large", "File exceeds maximum size");
  }
  return length;
}

// Wait for a byte beyond the current part before opening a multipart session.
// Reuse the buffer only after its upload has settled.
async function* inputParts(
  body: ReadableStream<Uint8Array>,
  signal: AbortSignal,
) {
  // Most small files fit in one network chunk. Reserve a full part only
  // once there is enough data to outgrow this first buffer.
  let buffer = Buffer.allocUnsafe(64 * 1024);
  let used = 0;
  for await (const chunk of body) {
    signal.throwIfAborted();
    for (let offset = 0; offset < chunk.byteLength;) {
      if (used === PART_BYTES) {
        yield { bytes: buffer, last: false };
        used = 0;
      }
      const length = Math.min(chunk.byteLength - offset, PART_BYTES - used);
      if (used + length > buffer.byteLength) {
        const part = Buffer.allocUnsafe(PART_BYTES);
        part.set(buffer.subarray(0, used));
        buffer = part;
      }
      buffer.set(chunk.subarray(offset, offset + length), used);
      used += length;
      offset += length;
    }
  }
  signal.throwIfAborted();
  yield { bytes: buffer.subarray(0, used), last: true };
}

const uploadParts$ = command(
  async (
    { get, set },
    input: PrivateInput & { readonly bucket: string },
    body: ReadableStream<Uint8Array>,
    signal: AbortSignal,
  ) => {
    const { bucket, key, contentType, metadata } = input;
    const binding = privateInputBinding(bucket);
    const parts: MultipartS3Part[] = [];
    let uploadId: string | undefined;
    const upload = (async () => {
      for await (const { bytes, last } of inputParts(body, signal)) {
        signal.throwIfAborted();
        if (!uploadId) {
          if (last) {
            await set(
              putS3Object$,
              { bucket, key, contentType, metadata, body: bytes },
              signal,
            );
            return;
          }
          uploadId = binding
            ? (
                await binding.createMultipartUpload(key, {
                  httpMetadata: { contentType },
                  customMetadata: metadata,
                })
              ).uploadId
            : await get(
                createMultipartS3Upload(
                  bucket,
                  key,
                  contentType,
                  metadata,
                  signal,
                ),
              );
          signal.throwIfAborted();
        }
        const partNumber = parts.length + 1;
        const part = binding
          ? await binding
              .resumeMultipartUpload(key, uploadId)
              .uploadPart(partNumber, bytes)
          : await get(
              uploadMultipartS3Part(
                { bucket, key, uploadId, partNumber, body: bytes },
                signal,
              ),
            );
        signal.throwIfAborted();
        parts.push(part);
        if (last) {
          if (binding) {
            await binding.resumeMultipartUpload(key, uploadId).complete(parts);
          } else {
            await get(
              completeMultipartS3Upload(bucket, key, uploadId, parts, signal),
            );
          }
          signal.throwIfAborted();
        }
      }
    })();
    await onRejection(upload, async () => {
      if (uploadId) {
        // The transfer may have been cancelled. Only abort this attempt's parts.
        await settleIncludingAbort(
          binding
            ? binding.resumeMultipartUpload(key, uploadId).abort()
            : get(
                abortMultipartS3Upload(
                  bucket,
                  key,
                  uploadId,
                  AbortSignal.timeout(15_000),
                ),
              ),
        );
      }
    });
    signal.throwIfAborted();
  },
);

export const uploadInputFile$ = command(
  async (
    { set },
    input: PrivateInput & {
      readonly maxBytes: number;
      readonly response: Response;
    },
    signal: AbortSignal,
  ) => {
    if (!input.key.startsWith("private-artifacts/")) {
      throw new Error("Expected private input storage");
    }
    const { response, maxBytes, key, contentType, metadata } = input;
    const destination = {
      bucket: privateArtifactsBucket(),
      key,
      contentType,
      metadata,
    };
    if (!response.body) {
      throw new InputFileImportError("download-failed", "File is empty");
    }
    const length = responseLength(response, maxBytes);
    const hash = createHash("sha256");
    let sizeBytes = 0;
    const body = response.body.pipeThrough(
      new TransformStream<Uint8Array, Uint8Array>({
        transform(chunk, controller) {
          sizeBytes += chunk.byteLength;
          if (sizeBytes > maxBytes) {
            throw new InputFileImportError(
              "too-large",
              "File exceeds maximum size",
            );
          }
          if (length !== undefined && sizeBytes > length) {
            throw new InputFileImportError(
              "download-failed",
              "File exceeds declared length",
            );
          }
          hash.update(chunk);
          controller.enqueue(chunk);
        },
        flush() {
          if (!sizeBytes || (length !== undefined && sizeBytes !== length)) {
            throw new InputFileImportError(
              "download-failed",
              "Empty or truncated file",
            );
          }
        },
      }),
      { signal },
    );
    if (length !== undefined && "FixedLengthStream" in globalThis) {
      await set(
        putPrivateInputStream$,
        { ...destination, body, size: length },
        signal,
      );
    } else {
      await set(uploadParts$, destination, body, signal);
    }
    signal.throwIfAborted();
    return { sizeBytes, checksumSha256: hash.digest("hex") };
  },
);
