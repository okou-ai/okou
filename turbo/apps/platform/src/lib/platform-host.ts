import { isOkouProductionHostname } from "@okouai/core/platform-service-origin";

type PlatformEnvironment = "development" | "preview" | "production";

interface PlatformServiceStatusConfig {
  readonly issuesUrl: string;
  readonly pageBaseUrl: string;
}

// Resolved from `location` and build-time constants alone, so every value comes
// from the hostname or an `import.meta.env` constant inlined at build time.
interface PlatformRuntimeConfig {
  readonly environment: PlatformEnvironment;
  readonly clerkPublishableKey: string;
  readonly publicArtifactsBaseUrl: "https://cdn.vm0.io" | "https://cdn.vm7.io";
  readonly publicStaticAssetsBaseUrl: string;
  readonly postHogHost: string | null;
  readonly postHogKey: string | null;
  readonly sentryDsn: string | null;
  readonly vapidPublicKey: string | null;
}

interface PlatformClientTelemetryConfig {
  readonly environment: PlatformEnvironment;
  readonly token: string | null;
}

const OFFICE_DOCUMENT_VIEWER_BASE_URL =
  "https://view.officeapps.live.com/op/embed.aspx";
const PRODUCTION_HOSTED_SITE_DOMAINS = ["sites.vm0.io", "okou.app"] as const;
const PREVIEW_HOSTED_SITE_DOMAINS = ["sites.vm7.io"] as const;
const PRODUCTION_SERVICE_STATUS_ISSUES_URL =
  "https://api.instatus.com/issues?locale=en&secretToBypassPrivacy=02c0ef5a&host=status.okou.ai";
const PRODUCTION_SERVICE_STATUS_PAGE_BASE_URL = "https://status.okou.ai";

function browserHostname(): string | null {
  if (typeof location === "undefined" || !location.hostname) {
    return null;
  }
  return location.hostname.toLowerCase();
}

export function resolvePlatformPlausibleConfig(origin: string) {
  return origin === "https://app.okou.ai"
    ? { endpoint: "https://plausible.io/api/event", domain: "okou.ai" }
    : null;
}

export function resolvePlatformServiceStatusConfig(
  hostname: string,
): PlatformServiceStatusConfig | null {
  const normalizedHostname = hostname.toLowerCase();
  return normalizedHostname === "app.okou.ai"
    ? {
        issuesUrl: PRODUCTION_SERVICE_STATUS_ISSUES_URL,
        pageBaseUrl: PRODUCTION_SERVICE_STATUS_PAGE_BASE_URL,
      }
    : null;
}

export function resolvePlatformEnvironment(): PlatformEnvironment {
  const hostname = browserHostname();
  if (!hostname) {
    return "preview";
  }

  if (hostname === "localhost" || hostname === "127.0.0.1") {
    return "development";
  }

  return isOkouProductionHostname(hostname) ? "production" : "preview";
}

function optionalBuildValue(value: unknown): string | null {
  if (typeof value !== "string") {
    return null;
  }
  const normalized = value.trim();
  return normalized.length > 0 ? normalized : null;
}

function requiredBuildValue(value: unknown, name: string): string {
  const normalized = optionalBuildValue(value);
  if (!normalized) {
    throw new Error(`Missing ${name} environment variable`);
  }
  return normalized;
}

export function resolvePlatformClientTelemetryConfig(): PlatformClientTelemetryConfig {
  const environment = resolvePlatformEnvironment();
  return {
    environment,
    token:
      environment === "production"
        ? optionalBuildValue(import.meta.env.VITE_AXIOM_CLIENT_TELEMETRY_TOKEN)
        : null,
  };
}

export function resolvePlatformRuntimeConfig(): PlatformRuntimeConfig {
  const clientTelemetryConfig = resolvePlatformClientTelemetryConfig();
  const { environment } = clientTelemetryConfig;
  const publicStaticAssetsBaseUrl = "https://static.okou.io";

  if (environment === "production") {
    return {
      environment,
      // Both keys are inlined into every artifact and selected by hostname,
      // mirroring the early bootstrap in index.html. Keep the two selections
      // in step; src/__tests__/clerk-entrypoint.test.ts pins them together.
      clerkPublishableKey: requiredBuildValue(
        import.meta.env.VITE_CLERK_PUBLISHABLE_KEY_PROD,
        "VITE_CLERK_PUBLISHABLE_KEY_PROD",
      ),
      publicArtifactsBaseUrl: "https://cdn.vm0.io",
      publicStaticAssetsBaseUrl,
      postHogHost: "https://j.okou.io",
      postHogKey: optionalBuildValue(import.meta.env.VITE_POSTHOG_KEY),
      sentryDsn: optionalBuildValue(import.meta.env.VITE_SENTRY_DSN_PROD),
      vapidPublicKey: optionalBuildValue(
        import.meta.env.VITE_VAPID_PUBLIC_KEY_PROD,
      ),
    };
  }

  return {
    environment,
    clerkPublishableKey: requiredBuildValue(
      import.meta.env.VITE_CLERK_PUBLISHABLE_KEY_PREVIEW,
      "VITE_CLERK_PUBLISHABLE_KEY_PREVIEW",
    ),
    publicArtifactsBaseUrl: "https://cdn.vm7.io",
    publicStaticAssetsBaseUrl,
    postHogHost: null,
    postHogKey: null,
    sentryDsn: null,
    vapidPublicKey: optionalBuildValue(
      import.meta.env.VITE_VAPID_PUBLIC_KEY_PREVIEW,
    ),
  };
}

export function resolvePublicArtifactsBaseUrl():
  "https://cdn.vm0.io" | "https://cdn.vm7.io" {
  return resolvePlatformRuntimeConfig().publicArtifactsBaseUrl;
}

export function resolveArtifactImageTransformOrigin():
  "https://a.okou.io" | "https://cdn.vm7.io" {
  return resolvePlatformEnvironment() === "production"
    ? "https://a.okou.io"
    : "https://cdn.vm7.io";
}

/** Data Router publishes its MCP tool catalog to unauthenticated callers. */
export function resolveDataRouterUrl():
  | "https://data.okou.ai/mcp"
  | "https://okou-data-router-staging.vm0.workers.dev/mcp" {
  return resolvePlatformEnvironment() === "production"
    ? "https://data.okou.ai/mcp"
    : "https://okou-data-router-staging.vm0.workers.dev/mcp";
}

export function resolveRunDebugUrl(runId: string): string {
  return new URL(`/runs/${encodeURIComponent(runId)}`, "https://debug.okou.ai")
    .href;
}

export function resolveOfficeDocumentViewerBaseUrl(): string {
  return OFFICE_DOCUMENT_VIEWER_BASE_URL;
}

export function resolveHostedSiteDomains(): readonly (
  "sites.vm0.io" | "okou.app" | "sites.vm7.io"
)[] {
  return resolvePlatformEnvironment() === "production"
    ? PRODUCTION_HOSTED_SITE_DOMAINS
    : PREVIEW_HOSTED_SITE_DOMAINS;
}

export function resolveEditableHostedSiteDomain(): "okou.app" | "sites.vm7.io" {
  return resolvePlatformEnvironment() === "production"
    ? "okou.app"
    : "sites.vm7.io";
}

/** Send only the app origin to our hosted previews, including private ones. */
export function hostedArtifactReferrerPolicy(
  url: string,
): "origin" | "no-referrer" {
  if (!URL.canParse(url)) {
    return "no-referrer";
  }
  const parsed = new URL(url);
  return parsed.protocol === "https:" &&
    resolveHostedSiteDomains().some((domain) => {
      return parsed.hostname.endsWith(`.${domain}`);
    })
    ? "origin"
    : "no-referrer";
}
