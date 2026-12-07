import { OTLPTraceExporter } from "@opentelemetry/exporter-trace-otlp-http";
import { ATTR_SERVICE_VERSION } from "@opentelemetry/semantic-conventions";
import {
  httpIntegration,
  init,
  nativeNodeFetchIntegration,
} from "@sentry/node";
import { registerOTel } from "@vercel/otel";

import { env } from "./lib/env";
import {
  filterDiscordOauthSentryBreadcrumb,
  filterDiscordOauthSentryEvent,
  isDiscordOauthTelemetryUrl,
} from "./lib/discord-oauth-telemetry";
import {
  containsCredentialPathUrl,
  CREDENTIAL_PATH_URL,
  isCredentialPathUrl,
  outboundSpanRedaction,
  redactHttpUrls,
  redactSentryErrorUrls,
} from "./lib/outbound-telemetry";
import { isTelegramAuthTelemetryUrl } from "./lib/telegram-auth-telemetry";
import { safeSync } from "./signals/utils";

const OTEL_SERVICE_NAME = "vm0-api";
// Axiom ingest calls are the telemetry writes themselves. Tracing them adds a
// span per write to the same Axiom org; ingest failures already surface as
// Axiom client errors.
const AXIOM_INGEST_URL =
  /^https:\/\/api\.axiom\.co\/v1\/datasets\/[^/?#]+\/ingest(?:[?#]|$)/u;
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

class AxiomTraceExporter extends OTLPTraceExporter {
  override export(
    spans: Parameters<OTLPTraceExporter["export"]>[0],
    callback: Parameters<OTLPTraceExporter["export"]>[1],
  ): void {
    // Ignoring the outbound fetch does not protect a parent span that records
    // its exception. Inspect the public OTLP content, not SDK object internals.
    super.export(
      spans.filter((span) => {
        return !containsCredentialPathUrl({
          name: span.name,
          attributes: span.attributes,
          status: span.status,
          events: span.events,
          links: span.links,
          resource: span.resource.attributes,
          scope: span.instrumentationScope,
        });
      }),
      callback,
    );
  }
}

function buildAxiomTraceExporter(): OTLPTraceExporter {
  return new AxiomTraceExporter({
    url: "https://api.axiom.co/v1/traces",
    headers: {
      authorization: `Bearer ${env("AXIOM_TOKEN_TELEMETRY")}`,
      "x-axiom-dataset": `vm0-traces-${env("AXIOM_DATASET_SUFFIX")}`,
    },
  });
}

function setupOpenTelemetry() {
  registerOTel({
    serviceName: OTEL_SERVICE_NAME,
    attributes: { [ATTR_SERVICE_VERSION]: env("GIT_COMMIT_SHA") },
    traceExporter: buildAxiomTraceExporter(),
    spanProcessors: [outboundSpanRedaction, "auto"],
    instrumentationConfig: {
      fetch: {
        ignoreUrls: [
          AXIOM_INGEST_URL,
          CREDENTIAL_PATH_URL,
          GMAIL_DRAFT_RESOURCE_URL,
        ],
      },
    },
  });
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
            isTelegramAuthTelemetryUrl(url) ||
            isCredentialBearingInteraction(url)
          );
        },
      }),
      nativeNodeFetchIntegration({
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
        (url && isTelegramAuthTelemetryUrl(url)) ||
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
            (isTelegramAuthTelemetryUrl(value) || isCredentialPathUrl(value))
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

function instrument() {
  setupOpenTelemetry();
  setupSentry();
}

instrument();
