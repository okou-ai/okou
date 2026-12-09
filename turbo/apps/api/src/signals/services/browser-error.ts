export interface BrowserServiceError {
  readonly kind: "error";
  readonly status: 400 | 403 | 404 | 409 | 502 | 503;
  readonly code: string;
  readonly message: string;
}

export function browserErrorResponse(error: BrowserServiceError) {
  return {
    status: error.status,
    body: { error: { message: error.message, code: error.code } },
  };
}
