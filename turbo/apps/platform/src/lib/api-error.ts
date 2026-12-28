/** Only the final, explicitly expired responses of overlapping requests share this marker. */
export const sessionExpiry = Symbol("sessionExpiry");
export interface SessionExpiry {
  reported: boolean;
}

export class ApiError extends Error {
  readonly code: string;
  readonly status: number;
  readonly expected: boolean;
  readonly #expiry?: SessionExpiry;

  constructor(
    message: string,
    code: string,
    status: number,
    expected = false,
    expiry?: SessionExpiry,
  ) {
    super(message);
    this.name = "ApiError";
    this.code = code;
    this.status = status;
    this.expected = expected;
    this.#expiry = expiry;
  }

  // A locally handled denial must not consume the report for another caller.
  claimDetachedReport(): boolean {
    if (this.expected || this.#expiry?.reported) {
      return false;
    }
    if (this.#expiry) {
      this.#expiry.reported = true;
    }
    return true;
  }
}
