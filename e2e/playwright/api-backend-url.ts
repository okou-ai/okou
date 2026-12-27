const CANONICAL_API_BACKEND_URL_KEY = "OKOU_API_BACKEND_URL";

type ApiBackendUrlEnvironment = Readonly<Record<string, string | undefined>>;

export function resolveApiBackendUrl(
  environment: ApiBackendUrlEnvironment = process.env,
): string {
  const value = environment[CANONICAL_API_BACKEND_URL_KEY];
  if (!value) {
    throw new Error(
      `E2E API backend URL is required: canonical_key=${CANONICAL_API_BACKEND_URL_KEY} state=missing`,
    );
  }
  return value;
}

// Only accept the exact App and API pair for this job before any test account writes.
export function matchesPreviewOrigins(
  ref: string,
  appUrl: string,
  apiUrl: string,
): boolean {
  return (
    /^(pr-[1-9][0-9]{0,42}|staging)$/u.test(ref) &&
    appUrl === `https://${ref}-app.omby.ai` &&
    (apiUrl === `https://${ref}-api.omby.ai` ||
      apiUrl === `https://okou-api-preview-${ref}.vm0.workers.dev`)
  );
}
