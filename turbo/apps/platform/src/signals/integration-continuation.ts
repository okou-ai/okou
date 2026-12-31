import { ROUTES } from "./route-paths.ts";
import { integrationOAuthCallbackProvider } from "@okouai/core/integration-routes";

// Match the Router's case-insensitive paths and optional trailing slash.
export function integrationPath(pathname: string): string {
  return pathname.toLowerCase().replace(/\/$/u, "");
}

export function isChatActionLocation(
  url: Pick<Location, "pathname" | "search" | "hash">,
) {
  return (
    !url.search &&
    !url.hash &&
    /^\/actions\/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/u.test(
      url.pathname,
    )
  );
}

export function isConnectorOAuthPath(path: string): boolean {
  return path === ROUTES.connectorOAuthReturn;
}

// Old API callbacks and saved links still use Works (#40196). Retire only
// after no serving/retained API emits them and the public URL contract,
// including supported in-flight/browser/saved links, is explicitly retired.
export function isLegacyDiscordCallback(
  pathname: string,
  searchParams: URLSearchParams,
): boolean {
  const marker = searchParams.get("discord");
  return (
    integrationPath(pathname) === ROUTES.works &&
    (marker === "pending" || marker === "error" || marker === "connected")
  );
}

/** Public continuation only; bootstrap has already consumed Discord's proof. */
export function isIntegrationAuthContinuation(url: URL): boolean {
  const path = integrationPath(url.pathname);
  return (
    integrationOAuthCallbackProvider(url.pathname, url.searchParams) !== null ||
    isChatActionLocation(url) ||
    isConnectorOAuthPath(path) ||
    [
      ROUTES.settingsEmail,
      ROUTES.settingsAgentPhone,
      ROUTES.settingsWhatsapp,
      ROUTES.settingsSlack,
      ROUTES.settingsDiscord,
      ROUTES.settingsDiscordInstall,
      ROUTES.settingsTeams,
      ROUTES.settingsTelegram,
      ROUTES.telegramConnect,
    ].some((route) => {
      return path === route;
    }) ||
    isLegacyDiscordCallback(url.pathname, url.searchParams)
  );
}
