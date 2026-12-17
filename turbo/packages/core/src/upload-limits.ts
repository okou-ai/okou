/** Maximum total size of an attachment uploaded to object storage (5 GiB, via multipart). */
export const MAX_ATTACHMENT_UPLOAD_BYTES = 5 * 1024 * 1024 * 1024;

/**
 * Maximum size of a single PUT upload accepted by Cloudflare R2
 * (5 MiB below 5 GiB = 5,363,466,240 bytes).
 * https://developers.cloudflare.com/r2/platform/limits/
 */
export const MAX_SINGLE_PUT_UPLOAD_BYTES =
  MAX_ATTACHMENT_UPLOAD_BYTES - 5 * 1024 * 1024;

/** Human-readable label for the R2 single-PUT upload limit. */
export const MAX_SINGLE_PUT_UPLOAD_LABEL = "5115 MiB";
