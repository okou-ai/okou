import type { ViewerError } from "../viewer/types.ts";

export interface CdpConnectionObservation {
  readonly source:
    "native-close" | "native-error" | "opening-timeout" | "response-timeout";
  readonly role?: "control" | "frames";
  readonly phase: "opening" | "open";
  readonly ready_state: number;
  readonly code?: number;
  readonly was_clean?: boolean;
  readonly pending_requests: number;
  readonly cancelled_awaiting_response: number;
}

/** Non-secret binding identity for private lifecycle joins, never authority. */
export interface CdpWindowObservation {
  readonly source: "native-window-removed";
  readonly instanceId: string;
  readonly primaryWindowId: number;
}

type CdpFrameStage = "frame-receipt" | "accepted-image";

type CdpFramePhase =
  | "awaiting-frame"
  | "frame-dropped"
  | "awaiting-admission"
  | "oversized-frame"
  | "decoding"
  | "frame-rejected"
  | "decode-failed";

/** Bounded non-secret capture observations for first-frame and decode failures. */
export interface CdpFrameObservation {
  readonly stage: CdpFrameStage;
  readonly phase: CdpFramePhase;
  readonly frames_received: number;
  readonly frames_pushed: number;
  readonly decode_started: number;
  readonly frames_rejected: number;
  readonly dropped_before_fence: number;
  readonly dropped_out_of_order: number;
  readonly dropped_suspended: number;
  readonly dropped_not_accepting: number;
  readonly admitted: boolean;
  readonly fenced: boolean;
}

export class CdpFault extends Error {
  /** Capture ownership follows this fault through wrappers retaining its cause. */
  reported = false;
  readonly connection: CdpConnectionObservation | undefined;
  readonly window: CdpWindowObservation | undefined;
  readonly frame: CdpFrameObservation | undefined;
  readonly readOnly: boolean;

  constructor(
    readonly kind: ViewerError["kind"],
    message: string,
    readonly code?: number,
    readonly request?: ViewerError["request"],
    options?: ErrorOptions & {
      readonly connection?: CdpConnectionObservation;
      readonly window?: CdpWindowObservation;
      readonly frame?: CdpFrameObservation;
      readonly readOnly?: boolean;
    },
  ) {
    super(message, options);
    this.name = "CdpFault";
    this.connection = options?.connection;
    this.window = options?.window;
    this.frame = options?.frame;
    this.readOnly = options?.readOnly === true;
  }
}

/** A failed read is not a lost wire or permission to use an unverified scope. */
export function isRecoverableReadFailure(error: unknown): error is CdpFault {
  return (
    error instanceof CdpFault &&
    error.readOnly &&
    error.code !== -32_601 &&
    (error.kind === "protocol" || error.kind === "scope")
  );
}

/** Preserve diagnostic context without changing a wrapper's control-flow code. */
export function requestDetails(error: unknown): ViewerError["request"] {
  return error instanceof CdpFault ? error.request : undefined;
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function validateConfiguration(url: string, windowId: number): void {
  if (
    !URL.canParse(url) ||
    !["ws:", "wss:"].includes(new URL(url).protocol) ||
    !new URL(url).hostname
  ) {
    throw new CdpFault(
      "configuration",
      "cdpUrl must be an absolute browser debugger WebSocket URL.",
    );
  }
  if (!Number.isSafeInteger(windowId)) {
    throw new CdpFault("configuration", "windowId must be an integer.");
  }
}
