import * as Sentry from "@sentry/react";
import type { BrowserOptions } from "@sentry/react";
import { match } from "path-to-regexp";
import { LocalStreamClosedError } from "@okouai/core/node-tunnel/session";
import { NodeSubscriptionError } from "@okouai/core/node-tunnel/subscription";

import { setLogErrorHandler } from "../signals/log.ts";
import { ROUTES } from "../signals/route-paths.ts";
import { CdpFault } from "../signals/browser/cdp/errors.ts";
import { NativeNavigationFault } from "../signals/browser/navigation/rejection.ts";
import { fetchFailureContext } from "./network-error.ts";
import { resolvePlatformRuntimeConfig } from "./platform-host.ts";
import { SENTRY_APPLICATION_KEY } from "./sentry-application-key.ts";
import {
  isSentryLogContextArgument,
  SENTRY_LOG_CONTEXT,
  sentryLogContext,
} from "./sentry-log-context.ts";
import { redactProofUrl } from "./redact-proof-url.ts";
import { StorageUploadError } from "./storage-upload-error.ts";

// Some browsers include the signed member URL in a failed fetch.
function redactHostedDownloads(event: Sentry.Event) {
  for (const exception of event.exception?.values ?? []) {
    if (exception.value?.includes("/.okou/download/")) {
      exception.value = "Hosted publication download failed";
    }
  }
}

function redactDiagnosticUrls<T>(
  data: Record<string, T>,
): Record<string, T | string> {
  return Object.fromEntries(
    Object.entries(data).map(([key, value]) => {
      return [key, typeof value === "string" ? redactProofUrl(value) : value];
    }),
  );
}

function pageTemplate(url: string): string {
  if (!URL.canParse(url)) {
    return "[Filtered]";
  }
  const { pathname } = new URL(url);
  return (
    Object.values(ROUTES).find((pattern) => {
      return match(pattern, { decode: false })(pathname);
    }) ?? "[Filtered]"
  );
}

type Integration = ReturnType<typeof Sentry.getDefaultIntegrations>[number];

function distinguishBrowserCrashes(integration: Integration): Integration {
  if (integration.name !== "Dedupe" || !integration.processEvent) {
    return integration;
  }
  const dedupe = integration.processEvent.bind(integration);
  return {
    ...integration,
    processEvent(event, hint, client) {
      const id = event.contexts?.browser_crash?.id;
      if (typeof id !== "string") {
        return dedupe(event, hint, client);
      }
      // Distinct crashes share a stack and message. Compare by crash ID locally
      // without sending a per-crash fingerprint that would split Sentry issues.
      const comparison = { ...event, fingerprint: [id] };
      return dedupe(comparison, hint, client) === null ? null : event;
    },
  };
}

function addNodeDiagnostics(event: Sentry.Event, error: unknown) {
  if (error instanceof NodeSubscriptionError) {
    event.contexts = {
      ...event.contexts,
      node_subscription: { ...error.diagnostics },
    };
  }
  if (error instanceof LocalStreamClosedError) {
    const { service, cause } = error.diagnostics;
    event.contexts = { ...event.contexts, node_loopback: { service, cause } };
  }
}

function createPlatformSentryOptions(): BrowserOptions {
  const runtimeConfig = resolvePlatformRuntimeConfig();

  return {
    dsn: runtimeConfig.sentryDsn ?? undefined,

    // Production telemetry values are present in every build but are only
    // enabled when the serving domain resolves to the production environment.
    enabled: runtimeConfig.sentryDsn !== null,

    environment: runtimeConfig.environment,

    // Without a release every capture reports `<not logged>`, so a filter or
    // fix cannot be verified against the build that produced the events.
    release: __OKOU_APP_VERSION__,

    // Facebook and Instagram inject scripts under this scheme in their in-app browsers.
    denyUrls: [/^iabjs:\/\//iu],

    // Client-side equivalents of the Sentry project's Custom Inbound Filters
    // (Business-only on the server). Keep Firefox's `NetworkError ...` outside
    // this list so annotated `fetch_failure` diagnostics still report.
    ignoreErrors: [
      /^TypeError: Failed to fetch$/iu,
      /^TypeError: Load failed$/iu,
      /^Error: ClerkJS: Network error/iu,
      /^Error: Unable to connect \(network unreachable\)/iu,
      /Clerk: Network request failed while offline/iu,
      /Error:426/iu,
      /^ApiError: Error: 426$/iu,
      /^ApiError: HTTP 426$/iu,
      /^SharedDatabaseHttpError: Shared database request failed with status 426$/iu,
      /^Error: "Error: 426"$/iu,
      /^AbortError(?:: [\s\S]*)?$/iu,
      /presence channel while in suspended state/iu,
      /Chat database request failed with status 401/iu,
      /^UnhandledRejection: Non-Error promise rejection captured with value: Object Not Found Matching Id:[0-9].*, MethodName:update, ParamCount:4$/iu,
    ],

    integrations(defaults) {
      return [
        ...defaults.map(distinguishBrowserCrashes),
        // Errors containing our application frames still report.
        Sentry.thirdPartyErrorFilterIntegration({
          behaviour: "drop-error-if-exclusively-contains-third-party-frames",
          filterKeys: [SENTRY_APPLICATION_KEY],
        }),
      ];
    },

    initialScope: {
      tags: {
        app: "platform",
      },
    },

    // Only error tracking is needed. Sentry enables Logs by default since 10.71.
    enableLogs: false,
    tracesSampleRate: 0,

    // Preserve native fetch errors for application-level error handling.
    enhanceFetchErrorMessages: false,

    beforeSend(event, hint) {
      // Sentry's EventFilters integration skips exceptions with an empty value,
      // so drop message-less AbortError exceptions here as well.
      const lastException = event.exception?.values?.at(-1);
      if (lastException?.type === "AbortError" && !lastException.value) {
        return null;
      }
      redactHostedDownloads(event);
      const error = hint.originalException;
      const failure = fetchFailureContext(error);
      if (failure) {
        event.contexts = { ...event.contexts, fetch_failure: { ...failure } };
      }
      addNodeDiagnostics(event, error);
      if (error instanceof StorageUploadError) {
        event.contexts = {
          ...event.contexts,
          storage_upload: { ...error.diagnostics },
        };
      }
      if (error instanceof CdpFault && error.request) {
        event.contexts = {
          ...event.contexts,
          browser_cdp: {
            kind: error.kind,
            method: error.request.method,
            ...(error.request.phase ? { phase: error.request.phase } : {}),
            ...(error.request.code !== undefined
              ? { code: error.request.code }
              : {}),
          },
        };
      }
      if (event.request?.url) {
        event.request.url = failure
          ? pageTemplate(event.request.url)
          : redactProofUrl(event.request.url);
      }
      if (event.request?.headers) {
        if (failure) {
          // Keep browser attribution without the previous page's URL.
          const agent = event.request.headers["User-Agent"];
          event.request.headers = agent ? { "User-Agent": agent } : {};
        } else {
          event.request.headers = redactDiagnosticUrls(event.request.headers);
        }
      }
      return event;
    },

    beforeBreadcrumb(breadcrumb) {
      // The SDK records the expanded URL before the caller sees the failure.
      if (
        breadcrumb.category === "fetch" &&
        breadcrumb.level === "error" &&
        breadcrumb.data?.method === "GET" &&
        breadcrumb.data.status_code === undefined
      ) {
        return { ...breadcrumb, data: { method: "GET", url: "[Filtered]" } };
      }
      if (breadcrumb.data) {
        breadcrumb.data = redactDiagnosticUrls(breadcrumb.data);
      }
      return breadcrumb;
    },
  };
}

/** Keep native refusals local; deduplicate captured faults through wrappers. */
function claimCdpReport(error: Error): readonly CdpFault[] | null {
  const visited = new Set<Error>();
  const faults: CdpFault[] = [];
  let current: unknown = error;
  while (current instanceof Error && !visited.has(current)) {
    visited.add(current);
    if (current instanceof CdpFault) {
      if (
        current.reported ||
        (current instanceof NativeNavigationFault && current.expected)
      ) {
        return null;
      }
      faults.push(current);
    }
    current = current.cause;
  }
  for (const fault of faults) {
    fault.reported = true;
  }
  return faults;
}

export function captureSentryLogError(
  loggerName: string,
  args: unknown[],
): void {
  const contextArgument = args.find(isSentryLogContextArgument);
  const context = contextArgument?.[SENTRY_LOG_CONTEXT];
  const captureContext = {
    ...context,
    tags: { ...context?.tags, logger: loggerName },
  };
  const capturedArgs = args.filter((arg) => {
    return !isSentryLogContextArgument(arg);
  });
  const error = capturedArgs.find((arg): arg is Error | DOMException => {
    return arg instanceof Error || arg instanceof DOMException;
  });
  if (error) {
    const faults = claimCdpReport(error);
    if (!faults) {
      return;
    }
    const navigation = faults.find((fault) => {
      return fault instanceof NativeNavigationFault;
    });
    Sentry.captureException(error, {
      ...captureContext,
      ...(navigation
        ? {
            contexts: {
              ...captureContext.contexts,
              browser_navigation: {
                method: "Page.navigate",
                reason: navigation.reason,
              },
            },
          }
        : {}),
    });
    return;
  }
  Sentry.captureMessage(capturedArgs.map(String).join(" "), {
    ...captureContext,
    level: "error",
  });
}

export function setupSentryLogger(): void {
  setLogErrorHandler(captureSentryLogError);
}

// Initialize Sentry synchronously so that global error/unhandledrejection
// handlers are installed before the app bootstraps. Errors during bootstrap
// (route resolution, signal evaluation) would be missed with deferred init.
export function initSentry(): void {
  Sentry.init(createPlatformSentryOptions());
  setupSentryLogger();
}

export function setSentryUser(userId: string) {
  Sentry.setUser({ id: userId });
}

export function clearSentryUser() {
  Sentry.setUser(null);
}

export { Sentry, sentryLogContext };
