import { createHash } from "node:crypto";
import { accept } from "@okouai/connectors/accept";
import {
  serviceStatusCacheKey,
  serviceStatusSummarySchema,
  serviceStatusSummaryUrl,
} from "@okouai/api-contracts/validators/service-status";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { publishServiceStatusChanged$ } from "../external/realtime";
import {
  isS3PreconditionFailedError,
  putS3Object$,
  s3ObjectHead$,
} from "../external/s3";
import { settle } from "../utils";

// A concurrent refresh may have already replaced this revision. Never write
// through that conflict, including when recording a successful publication.
const commitSnapshot$ = command(
  async (
    { set },
    input: {
      bucket: string;
      body: string;
      expected: string | null;
      published?: string;
    },
    signal: AbortSignal,
  ) => {
    const stored = await settle(
      set(
        putS3Object$,
        {
          bucket: input.bucket,
          key: serviceStatusCacheKey,
          body: input.body,
          contentType: "application/json",
          cacheControl: "public, max-age=0, must-revalidate",
          ...(input.expected === null
            ? { ifNoneMatch: "*" }
            : { ifMatch: input.expected }),
          metadata: input.published ? { published: input.published } : {},
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!stored.ok) {
      if (isS3PreconditionFailedError(stored.error)) {
        return null;
      }
      throw stored.error;
    }
    if (!stored.value) {
      throw new Error("Service status write returned no revision");
    }
    return stored.value;
  },
);

// Webhooks are invalidations. Re-read the public source, even on duplicate or
// out-of-order deliveries. Never copy provider webhook fields into public R2.
export const syncServiceStatus$ = command(
  async ({ set }, signal: AbortSignal) => {
    if (env("ENV") !== "production") {
      return { published: false };
    }
    const bucket = env("R2_STATIC_BUCKET_NAME");
    if (!bucket) {
      throw new Error("Service status storage is not configured");
    }
    // Fence the entire upstream read against overlapping webhook and cron runs.
    const head = await set(
      s3ObjectHead$,
      bucket,
      serviceStatusCacheKey,
      signal,
    );
    signal.throwIfAborted();
    const expected = head.kind === "found" ? head.etag : null;
    if (expected !== null && !expected) {
      throw new Error("Missing service status revision");
    }
    const checkedAt = now();
    // Instatus's public summary otherwise has a two-minute shared cache.
    const response = await accept(
      fetch(`${serviceStatusSummaryUrl}?check=${checkedAt}`, {
        signal,
        redirect: "error",
      }),
      [200],
    );
    signal.throwIfAborted();
    const summary: unknown = await response.json();
    signal.throwIfAborted();
    const snapshot = {
      checkedAt,
      summary: serviceStatusSummarySchema.parse(summary),
    };
    const revision = createHash("sha256")
      .update(JSON.stringify(snapshot.summary))
      .digest("hex");
    const unchanged =
      head.kind === "found" && head.metadata.published === revision;
    const body = JSON.stringify(snapshot);
    // Refresh the snapshot age even on quiet days. A write without a published
    // marker stays eligible for delivery on the next reconciliation.
    const etag = await set(
      commitSnapshot$,
      {
        bucket,
        body,
        expected,
        published: unchanged ? revision : undefined,
      },
      signal,
    );
    signal.throwIfAborted();
    if (unchanged || etag === null) {
      return { published: false };
    }
    await set(publishServiceStatusChanged$, signal);
    signal.throwIfAborted();
    await set(
      commitSnapshot$,
      { bucket, body, expected: etag, published: revision },
      signal,
    );
    signal.throwIfAborted();
    return { published: true };
  },
);
