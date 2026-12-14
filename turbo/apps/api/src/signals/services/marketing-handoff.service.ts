import { createHash } from "node:crypto";
import { command } from "ccstate";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { PREFILL_MAX_FILE_BYTES } from "@okouai/api-contracts/validators/prefill-limits";
import {
  downloadS3BufferWithMaxBytes,
  putImmutableS3Object,
} from "../external/s3";
import {
  allocatePrivateArtifact$,
  completePrivateArtifact$,
  privateArtifactRecord$,
} from "./private-artifact-storage.service";

// UUID imports have always used this namespace. Retain the same private file
// ID when a request is retried across a deployment.
function importedFileId(
  userId: string,
  orgId: string,
  prefillId: string,
  intentId: string,
  index: number,
): string {
  const bytes = createHash("sha256")
    .update(
      JSON.stringify([
        "marketing-handoff-v1",
        userId,
        orgId,
        prefillId,
        intentId,
        index,
      ]),
    )
    .digest()
    .subarray(0, 16);
  bytes[6] = (bytes[6]! & 0x0f) | 0x40;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export const importPrefillFiles$ = command(
  async (
    { get, set },
    args: {
      bucket: string;
      prefillId: string;
      files: readonly {
        file: PrefillManifest["files"][number];
        index: number;
        key: string;
      }[];
      userId: string;
      orgId: string;
      intentId: string;
    },
    signal: AbortSignal,
  ) => {
    const files = [];
    for (const { file, index, key } of args.files) {
      const content = await get(
        downloadS3BufferWithMaxBytes(
          args.bucket,
          key,
          PREFILL_MAX_FILE_BYTES,
          signal,
        ),
      );
      signal.throwIfAborted();
      if (
        content.length !== file.size ||
        createHash("sha256").update(content).digest("hex") !== file.hash
      ) {
        throw new Error("Prefill file digest mismatch");
      }
      const location = await set(
        allocatePrivateArtifact$,
        {
          id: importedFileId(
            args.userId,
            args.orgId,
            args.prefillId,
            args.intentId,
            index,
          ),
          userId: args.userId,
          orgId: args.orgId,
          filename: file.filename,
          contentType: file.contentType,
          size: file.size,
          purpose: "prefill",
        },
        signal,
      );
      await get(
        putImmutableS3Object(
          location.bucket,
          location.key,
          content,
          file.contentType,
          { signal, metadata: location.metadata },
        ),
      );
      signal.throwIfAborted();
      await set(
        completePrivateArtifact$,
        {
          id: location.id,
          url: location.url,
          contentType: file.contentType,
          size: file.size,
        },
        signal,
      );
      if (!(await set(privateArtifactRecord$, location.id, signal))) {
        throw new Error("The imported attachment is no longer available");
      }
      files.push({
        id: location.id,
        url: location.url,
        filename: file.filename,
        contentType: file.contentType,
        size: file.size,
      });
    }
    return files;
  },
);
