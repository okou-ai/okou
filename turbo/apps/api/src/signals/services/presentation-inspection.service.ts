import { command } from "ccstate";
import type { PresentationInspection } from "@okouai/api-contracts/contracts/presentation-inspection";
import { env } from "../../lib/env";
import {
  downloadS3BufferWithMaxBytes$,
  S3ObjectSizeLimitError,
} from "../external/s3";
import { settle } from "../utils";
import { privateArtifactsBucket } from "./private-artifact-storage.service";
import {
  inspectPresentation,
  MAX_PRESENTATION_INSPECTION_BYTES,
} from "./presentation-inspection";

/** Called only for an already owned PPTX behind PresentationDeliveryActions. */
export const inspectStoredPresentation$ = command(
  async (
    { set },
    file: { readonly storageKey: string; readonly sizeBytes: number | null },
    signal: AbortSignal,
  ): Promise<PresentationInspection | null> => {
    signal.throwIfAborted();
    if (
      file.sizeBytes !== null &&
      file.sizeBytes > MAX_PRESENTATION_INSPECTION_BYTES
    ) {
      return null;
    }
    const downloaded = await settle(
      set(
        downloadS3BufferWithMaxBytes$,
        {
          bucket: file.storageKey.startsWith("private-artifacts/")
            ? privateArtifactsBucket()
            : env("R2_USER_ARTIFACTS_BUCKET_NAME"),
          key: file.storageKey,
          maxBytes: MAX_PRESENTATION_INSPECTION_BYTES,
        },
        signal,
      ),
      signal,
    );
    if (!downloaded.ok) {
      if (downloaded.error instanceof S3ObjectSizeLimitError) {
        return null;
      }
      // Storage denial, missing bytes and transport failures remain real errors.
      throw downloaded.error;
    }
    signal.throwIfAborted();
    const inspection = inspectPresentation(downloaded.value);
    signal.throwIfAborted();
    return inspection;
  },
);
