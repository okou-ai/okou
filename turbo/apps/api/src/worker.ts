import { tracing } from "cloudflare:workers";
import type { ExecutionContext, Hyperdrive } from "@cloudflare/workers-types";
import { trace } from "@opentelemetry/api";
import { drizzle } from "drizzle-orm/node-postgres";
import { Pool } from "pg";

import { instrumentPgPool } from "./lib/db-instrumentation";
import type { ApiDb } from "./lib/db-types";
import { env } from "./lib/env";
import {
  withRequestRuntime,
  type RequestQuerySpan,
  type RequestRuntime,
} from "./lib/request-runtime";
import { createProductionApp } from "./production-bootstrap";
import { settleIncludingAbort } from "./signals/utils";

interface WorkerBindings {
  readonly HYPERDRIVE: Hyperdrive;
  readonly GCP_MTLS?: RequestRuntime["gcpMtls"];
}

function traceWorkerQuery(
  name: string,
  sql: string | undefined,
  execute: (span: RequestQuerySpan) => Promise<unknown>,
): Promise<unknown> {
  return tracing.enterSpan(name, async (span) => {
    span.setAttributes({
      "db.system": "postgresql",
      "db.system.name": "postgresql",
      "db.statement": sql,
      "db.query.text": sql,
      "okou.runtime": "cloudflare-workers",
    });
    const result = await settleIncludingAbort(() => {
      return execute(span);
    });
    if (result.ok) {
      span.setAttribute("okou.outcome", "success");
      return result.value;
    }
    // Native custom spans have no setStatus API yet. Keep an explicit
    // outcome; missing OTel status must not be interpreted as success.
    // Never include query parameter values in telemetry attributes.
    span.setAttribute("okou.outcome", "error");
    span.setAttribute(
      "error.type",
      result.error instanceof Error ? result.error.name : "unknown",
    );
    throw result.error;
  });
}

function workerFetch(
  request: Request,
  bindings: WorkerBindings,
  context: ExecutionContext,
): Promise<Response> {
  return tracing.enterSpan("api.request", (requestSpan) => {
    requestSpan.setAttributes({
      "server.address": new URL(request.url).hostname,
      "okou.api.commit_sha": env("GIT_COMMIT_SHA"),
    });
    let database: ApiDb | undefined;
    const runtime: RequestRuntime = {
      signal: new AbortController().signal,
      gcpMtls: bindings.GCP_MTLS,
      database() {
        if (!database) {
          // Hyperdrive cleans up these client connections when the invocation ends.
          const pool = instrumentPgPool(
            new Pool({
              connectionString: bindings.HYPERDRIVE.connectionString,
              min: 0,
              max: Math.min(4, env("DB_POOL_MAX")),
              connectionTimeoutMillis: env("DB_POOL_CONNECT_TIMEOUT_MS"),
              idleTimeoutMillis: env("DB_POOL_IDLE_TIMEOUT_MS"),
            }),
            trace.getTracer("vm0-api/pg"),
          );
          pool.on("error", activeClientError);
          pool.on("acquire", (client) => {
            client.on("error", activeClientError);
          });
          pool.on("release", (_error, client) => {
            client.removeListener("error", activeClientError);
          });
          database = drizzle(pool);
        }
        return database;
      },
      waitUntil(work) {
        context.waitUntil(work);
      },
      traceQuery: traceWorkerQuery,
      observeHttp(method, route, status) {
        requestSpan.setAttributes({
          "http.request.method": method,
          "http.route": route,
          "http.response.status_code": status,
          "okou.runtime": "cloudflare-workers",
          "okou.outcome": status >= 500 ? "error" : "success",
        });
      },
    };
    function activeClientError(error: Error): void {
      requestSpan.setAttribute("okou.db.connection_error", error.name);
    }
    return withRequestRuntime(runtime, async () => {
      const app = createProductionApp(runtime.signal);
      return await app.fetch(request, bindings, context);
    });
  });
}

// Workers Logs and traces observe this entry natively; Sentry is not
// initialized here, so shared captureException calls are no-ops.
export default { fetch: workerFetch };
