export interface BrowserErrorShape<S extends number = number> {
  readonly kind: "error";
  readonly status: S;
  readonly code: string;
  readonly message: string;
}

export type BrowserServiceError = BrowserErrorShape<
  400 | 403 | 404 | 409 | 502 | 503
>;

export function browserErrorResponse<S extends number>(
  error: BrowserErrorShape<S>,
) {
  return {
    status: error.status,
    body: { error: { message: error.message, code: error.code } },
  };
}
