import {
  httpIntegration,
  init,
  nativeNodeFetchIntegration,
} from "@sentry/node";

import { env } from "./lib/env";
import {
  filterDiscordOauthSentryBreadcrumb,
  filterDiscordOauthSentryEvent,
  isDiscordOauthTelemetryUrl,
} from "./lib/discord-oauth-telemetry";
import {
  containsCredentialPathUrl,
  isCredentialPathUrl,
  redactHttpUrls,
  redactSentryErrorUrls,
} from "./lib/outbound-telemetry";
import { isConnectorOAuthTelemetryUrl } from "./lib/connector-oauth-telemetry";
import { isTelegramAuthTelemetryUrl } from "./lib/telegram-auth-telemetry";
import { safeSync } from "./signals/utils";

// The resource path includes the caller-supplied draft ID.
const GMAIL_DRAFT_RESOURCE_URL =
  /^https:\/\/gmail\.googleapis\.com\/gmail\/v1\/users\/me\/drafts\/(?!send(?:[?#]|$))[^/?#]+(?:[?#]|$)/u;

function isCredentialBearingInteraction(url: string): boolean {
  const path = safeSync(() => {
    return decodeURI(new URL(url, "https://telemetry.invalid").pathname);
  });
  // Slack sends a response URL and Discord sends an interaction token.
  return (
    "ok" in path &&
    /^\/api\/(?:discord\/interactions|webhooks\/slack\/interactive)\/?$/u.test(
      path.ok,
    )
  );
}

function setupSentry() {
  const dsn = env("SENTRY_DSN");
  const environment = env("ENV");

  if (!dsn || environment !== "production") {
    return;
  }

  const release = env("GIT_COMMIT_SHA");

  init({
    dsn,
    beforeSendLog: () => {
      return null;
    },
    environment,
    initialScope: {
      tags: {
        app: "api",
      },
    },
    integrations: [
      httpIntegration({
        spans: false,
        tracePropagation: false,
        ignoreOutgoingRequests: isCredentialPathUrl,
        ignoreRequestBody: (url) => {
          return (
            isDiscordOauthTelemetryUrl(url) ||
            isConnectorOAuthTelemetryUrl(url) ||
            isTelegramAuthTelemetryUrl(url) ||
            isCredentialBearingInteraction(url)
          );
        },
      }),
      nativeNodeFetchIntegration({
        spans: false,
        tracePropagation: false,
        ignoreOutgoingRequests: isCredentialPathUrl,
      }),
    ],
    release,
    dataCollection: {
      userInfo: false,
      cookies: false,
      httpHeaders: false,
      httpBodies: ["incomingRequest"],
      urlQueryParams: false,
      graphQL: { document: false, variables: false },
      genAI: { inputs: false, outputs: false },
      mcp: { inputs: false, outputs: false },
      databaseQueryData: false,
      queues: false,
      stackFrameVariables: false,
    },
    beforeSend: (event) => {
      const url = event.request?.url;
      if (
        (url &&
          (isConnectorOAuthTelemetryUrl(url) ||
            isTelegramAuthTelemetryUrl(url))) ||
        containsCredentialPathUrl(event)
      ) {
        return null;
      }
      const filtered = filterDiscordOauthSentryEvent(event);
      return filtered ? redactSentryErrorUrls(filtered) : null;
    },
    beforeBreadcrumb: (breadcrumb) => {
      const url: unknown = breadcrumb.data?.url;
      if (typeof url === "string" && GMAIL_DRAFT_RESOURCE_URL.test(url)) {
        return null;
      }
      if (
        breadcrumb.data &&
        Object.values(breadcrumb.data).some((value) => {
          return (
            typeof value === "string" &&
            (isConnectorOAuthTelemetryUrl(value) ||
              isTelegramAuthTelemetryUrl(value) ||
              isCredentialPathUrl(value))
          );
        })
      ) {
        return null;
      }
      const filtered = filterDiscordOauthSentryBreadcrumb(breadcrumb);
      if (filtered?.data && typeof url === "string") {
        filtered.data.url = redactHttpUrls(url);
      }
      return filtered;
    },
    shutdownTimeout: 500,
    enableOpenTelemetrySetup: false,
    tracesSampleRate: 0,
  });
}

setupSentry();
