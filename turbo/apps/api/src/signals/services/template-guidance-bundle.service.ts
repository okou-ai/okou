import { command } from "ccstate";
import {
  contentBundleKey,
  type ContentBundleFile,
} from "@okouai/core/content-bundle";
import { prepareTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";

import { env } from "../../lib/env";
import { putImmutableS3Object$ } from "../external/s3";

/** Publish immutable bytes before making a template owner reference them. */
export const publishTemplateGuidanceBundle$ = command(
  async ({ set }, files: readonly ContentBundleFile[], signal: AbortSignal) => {
    const prepared = await prepareTemplateGuidanceBundle(files);
    signal.throwIfAborted();
    await set(
      putImmutableS3Object$,
      {
        bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        key: contentBundleKey(prepared.descriptor.sha256),
        body: prepared.archive,
        contentType: "application/gzip",
      },
      signal,
    );
    signal.throwIfAborted();
    return prepared.descriptor;
  },
);
