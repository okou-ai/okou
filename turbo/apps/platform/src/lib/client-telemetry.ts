import { Axiom } from "@axiomhq/js";
import type { HttpMethod } from "@okouai/api-contracts/client/types";

import { logger } from "../signals/log.ts";
import { onRejection } from "../signals/utils.ts";
import { resolvePlatformClientTelemetryConfig } from "./platform-host.ts";
import { nowDate } from "./time.ts";

// The browser-visible token is a write-only credential whose dataset scope is
// the security boundary for this direct-ingest client.
const AXIOM_EDGE_DOMAIN = "us-east-1.aws.edge.axiom.co";
const AXIOM_CLIENT_TELEMETRY_DATASET = "vm0-client-telemetry-prod";
const CLIENT_TELEMETRY_SERVICE_NAME = "Okou-app";
const NANOSECONDS_PER_MILLISECOND = 1_000_000;
const L = logger("ClientTelemetry");

export type ClientTelemetryOutcome =
  "aborted" | "error" | "started" | "success";
type ClientTelemetryStatusCode = "ERROR" | "OK";
type ClientTelemetryAttributeValue = number | string;
type ClientTelemetryAttributes = Readonly<
  Record<string, ClientTelemetryAttributeValue>
>;

interface ClientTelemetryMeasurement {
  readonly startedAt: string;
  readonly startedAtMonotonic: number;
}

export type IndexedDbDatabase =
  "chat" | "voice_drafts" | "response_feedback" | "panel_tabs" | "main_tabs";

interface IndexedDbOpenTelemetry {
  readonly event_name: "indexeddb.open";
  readonly database: IndexedDbDatabase;
}

interface IndexedDbTransactionCreateTelemetry {
  readonly event_name: "indexeddb.transaction.create";
  readonly database: IndexedDbDatabase;
  readonly template: string;
  readonly transaction_mode: IDBTransactionMode;
}

interface IndexedDbTransactionTelemetry {
  readonly event_name: "indexeddb.transaction";
  readonly database: IndexedDbDatabase;
  readonly template: string;
  readonly transaction_mode: IDBTransactionMode;
  readonly request_count: number;
}

interface IndexedDbVersionChangedTelemetry {
  readonly event_name: "indexeddb.version_changed";
  readonly database: IndexedDbDatabase;
}

interface ChatDatabaseQueryTelemetry {
  readonly event_name: "chat_database.query";
  readonly template: string;
}

interface BootstrapStylesheetTelemetry {
  readonly event_name: "bootstrap.stylesheet";
}

interface HttpRequestTelemetry {
  readonly event_name: "http.request";
  readonly method: HttpMethod;
  readonly route: string;
  readonly response_status_code?: number;
  readonly client_request_id?: string;
  readonly retry_of?: string;
}

interface AcquisitionEventSendTelemetry {
  readonly event_name: "acquisition.event.send";
  readonly tag: "onboarding-start" | "checkout-start";
  readonly user_id: string;
  readonly org_id: string;
}

interface BrowserTerminationTelemetry {
  readonly event_name: "browser.target.termination";
  readonly crash_id: string;
  readonly status?: string;
  readonly errorCode?: number;
}

interface BrowserReloadTelemetry {
  readonly event_name: "browser.crash.reload";
  readonly crash_id: string;
  readonly attempt_id: string;
  readonly next_crash_id?: string;
}

export type ClientTelemetryOperation =
  | BrowserTerminationTelemetry
  | BrowserReloadTelemetry
  | IndexedDbOpenTelemetry
  | IndexedDbTransactionCreateTelemetry
  | IndexedDbTransactionTelemetry
  | IndexedDbVersionChangedTelemetry
  | ChatDatabaseQueryTelemetry
  | BootstrapStylesheetTelemetry
  | HttpRequestTelemetry
  | AcquisitionEventSendTelemetry;

function scopeName(operation: ClientTelemetryOperation): string {
  if (
    operation.event_name === "browser.target.termination" ||
    operation.event_name === "browser.crash.reload"
  ) {
    return "okou-app/browser";
  }
  if (operation.event_name === "acquisition.event.send") {
    return "okou-app/acquisition";
  }
  if (operation.event_name === "bootstrap.stylesheet") {
    return "okou-app/bootstrap";
  }
  if (
    operation.event_name === "indexeddb.open" ||
    operation.event_name === "indexeddb.transaction.create" ||
    operation.event_name === "indexeddb.transaction" ||
    operation.event_name === "indexeddb.version_changed"
  ) {
    return "okou-app/indexeddb";
  }
  return operation.event_name === "chat_database.query"
    ? "okou-app/chat-database"
    : "okou-app/http";
}

function statusCode(
  operation: ClientTelemetryOperation,
  outcome: ClientTelemetryOutcome,
): ClientTelemetryStatusCode | undefined {
  if (
    outcome === "aborted" ||
    outcome === "started" ||
    (operation.event_name === "http.request" &&
      operation.response_status_code !== undefined &&
      operation.response_status_code >= 400 &&
      operation.response_status_code < 500)
  ) {
    return undefined;
  }
  return outcome === "success" ? "OK" : "ERROR";
}

function operationName(operation: ClientTelemetryOperation): string {
  if (
    operation.event_name === "browser.target.termination" ||
    operation.event_name === "browser.crash.reload" ||
    operation.event_name === "acquisition.event.send" ||
    operation.event_name === "bootstrap.stylesheet"
  ) {
    return operation.event_name;
  }
  if (operation.event_name === "http.request") {
    return `${operation.method} ${operation.route}`;
  }
  if (operation.event_name === "indexeddb.open") {
    return `${operation.database}.open`;
  }
  if (operation.event_name === "indexeddb.version_changed") {
    return `${operation.database}.version_changed`;
  }
  if (operation.event_name === "indexeddb.transaction.create") {
    return `${operation.template}.transaction.create`;
  }
  return operation.template;
}

function operationAttributes(
  operation: ClientTelemetryOperation,
): ClientTelemetryAttributes {
  if (operation.event_name === "browser.target.termination") {
    return {
      "okou.browser.crash_id": operation.crash_id,
      ...(operation.status && {
        "okou.browser.termination_status": operation.status,
      }),
      ...(operation.errorCode !== undefined && {
        "okou.browser.error_code": operation.errorCode,
      }),
    };
  }
  if (operation.event_name === "browser.crash.reload") {
    return {
      "okou.browser.crash_id": operation.crash_id,
      "okou.browser.attempt_id": operation.attempt_id,
      ...(operation.next_crash_id && {
        "okou.browser.next_crash_id": operation.next_crash_id,
      }),
    };
  }
  if (operation.event_name === "http.request" && operation.client_request_id) {
    return {
      "okou.client.request_id": operation.client_request_id,
      ...(operation.retry_of && { "okou.client.retry_of": operation.retry_of }),
    };
  }
  if (operation.event_name === "acquisition.event.send") {
    return {
      "okou.acquisition.event.tag": operation.tag,
      "okou.acquisition.event.user_id": operation.user_id,
      "okou.acquisition.event.org_id": operation.org_id,
    };
  }
  if (
    operation.event_name === "indexeddb.open" ||
    operation.event_name === "indexeddb.version_changed"
  ) {
    return {
      "db.namespace": operation.database,
      "db.system": "indexeddb",
    };
  }
  if (operation.event_name === "indexeddb.transaction.create") {
    return {
      "db.namespace": operation.database,
      "db.system": "indexeddb",
      "okou.db.transaction.mode": operation.transaction_mode,
    };
  }
  if (operation.event_name !== "indexeddb.transaction") {
    return {};
  }
  return {
    "db.namespace": operation.database,
    "db.system": "indexeddb",
    "okou.db.request.count": operation.request_count,
    "okou.db.transaction.mode": operation.transaction_mode,
  };
}

function httpAttributes(
  operation: ClientTelemetryOperation,
): ClientTelemetryAttributes {
  if (operation.event_name !== "http.request") {
    return {};
  }
  return {
    "attributes.http.request.method": operation.method,
    "attributes.http.route": operation.route,
    ...(operation.response_status_code === undefined
      ? {}
      : {
          "attributes.http.response.status_code":
            operation.response_status_code,
        }),
  };
}

function createTelemetryClientCache(): (token: string) => Axiom {
  let cached:
    | {
        readonly client: Axiom;
        readonly token: string;
      }
    | undefined;

  return (token) => {
    if (cached?.token === token) {
      return cached.client;
    }
    const client = new Axiom({
      token,
      edge: AXIOM_EDGE_DOMAIN,
      onError(error) {
        L.warn("Axiom client telemetry failed", { error });
      },
    });
    cached = { client, token };
    return client;
  };
}

const telemetryClient = createTelemetryClientCache();

export function clientTelemetryOutcomeForError(
  error: unknown,
): ClientTelemetryOutcome {
  return typeof error === "object" &&
    error !== null &&
    "name" in error &&
    error.name === "AbortError"
    ? "aborted"
    : "error";
}

export function startClientTelemetryMeasurement(): ClientTelemetryMeasurement {
  return {
    startedAt: nowDate().toISOString(),
    startedAtMonotonic: performance.now(),
  };
}

export function recordClientTelemetry(
  measurement: ClientTelemetryMeasurement,
  operation: ClientTelemetryOperation,
  outcome: ClientTelemetryOutcome,
): void {
  const config = resolvePlatformClientTelemetryConfig();
  if (!config.token) {
    return;
  }
  const client = telemetryClient(config.token);
  const duration = Math.round(
    Math.max(0, performance.now() - measurement.startedAtMonotonic) *
      NANOSECONDS_PER_MILLISECOND,
  );
  const resolvedStatusCode = statusCode(operation, outcome);

  client.ingest(AXIOM_CLIENT_TELEMETRY_DATASET, [
    {
      _time: measurement.startedAt,
      "attributes.custom": {
        "okou.client.outcome": outcome,
        "okou.client.runtime": "window",
        ...operationAttributes(operation),
      },
      duration,
      kind: "client",
      name: operationName(operation),
      ...httpAttributes(operation),
      "resource.deployment.environment.name": config.environment,
      "scope.name": scopeName(operation),
      "service.name": CLIENT_TELEMETRY_SERVICE_NAME,
      "service.version": __OKOU_APP_VERSION__,
      ...(resolvedStatusCode === undefined
        ? {}
        : { "status.code": resolvedStatusCode }),
    },
  ]);
}

export async function observeClientOperation<TResult>(
  operation: ClientTelemetryOperation,
  execute: () => Promise<TResult>,
): Promise<TResult> {
  const measurement = startClientTelemetryMeasurement();
  // eslint-disable-next-line ccstate/no-on-rejection -- 存量 2026/10/21: shared client-operation telemetry.
  const result = await onRejection(execute, (error) => {
    recordClientTelemetry(
      measurement,
      operation,
      clientTelemetryOutcomeForError(error),
    );
  });
  recordClientTelemetry(measurement, operation, "success");
  return result;
}
