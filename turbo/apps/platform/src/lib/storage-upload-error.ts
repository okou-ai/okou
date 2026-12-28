export interface StorageUploadContext {
  readonly file_id: string;
  readonly file_size: number;
  readonly part_number: number;
  readonly part_count: number;
  readonly restarted: boolean;
}

/** Safe observations only: never retain a URL, filename, body or request headers. */
export interface StorageUploadObservation extends StorageUploadContext {
  readonly attempt: number;
  readonly request_event: "load" | "error" | "timeout";
  readonly target_origin: "cloudflare_r2" | "other";
  readonly target_protocol: "https" | "http";
  readonly network_observation:
    "http_response" | "timeout" | "browser_offline" | "no_readable_response";
  /** XHR upload load is a client-side milestone, not a storage acknowledgement. */
  readonly upload_completed: boolean;
  readonly transfer_stage:
    | "no_progress_observed"
    | "progress_observed"
    | "body_sent"
    | "response_readable";
  readonly source_probe?: "readable" | "unavailable";
  readonly multipart_cleanup?: "aborted" | "already_absent" | "unconfirmed";
  readonly response_status: number;
  readonly retry_after_ms?: number;
  readonly ready_state: number;
  /** Browser-reported bytes do not establish that storage received the part. */
  readonly reported_bytes: number;
  readonly total_bytes: number;
  readonly elapsed_ms: number;
  readonly timeout_ms: number;
  readonly online: boolean;
  readonly with_credentials: boolean;
}

export class StorageUploadError extends TypeError {
  constructor(readonly diagnostics: StorageUploadObservation) {
    // Preserve the existing messages for callers and Sentry.
    super(
      diagnostics.request_event === "load"
        ? `storage returned ${String(diagnostics.response_status)}`
        : "Storage upload failed",
    );
  }
}
