import { ROUTES } from "./route-paths.ts";

export function christmasTask(params: URLSearchParams): number | null {
  const values = params.getAll("christmasTask");
  const first = values[0];
  return values.length === 1 && first && /^[1-6]$/u.test(first)
    ? Number(first)
    : null;
}

// Rebuild a same-origin destination from an allowlist. Never forward prompt,
// redirect_url, files, model, or an arbitrary return URL through onboarding.
export function christmasReturn(url: URL | null, origin: string): URL | null {
  if (!url || url.origin !== origin || url.username || url.password) {
    return null;
  }
  if (
    url.pathname !== ROUTES.christmas &&
    !(
      url.pathname === ROUTES.onboarding &&
      url.searchParams.has("christmasTask")
    )
  ) {
    return null;
  }
  const destination = new URL(ROUTES.christmas, origin);
  const task = christmasTask(url.searchParams);
  if (task) {
    destination.searchParams.set("christmasTask", String(task));
  }
  return destination;
}
