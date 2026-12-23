import { tracing, WorkerEntrypoint } from "cloudflare:workers";
import type {
  ExecutionContext,
  Hyperdrive,
  ScheduledController,
  Span,
} from "@cloudflare/workers-types";
import { trace } from "@opentelemetry/api";
import { drizzle } from "drizzle-orm/node-postgres";
import { Pool } from "pg";

import cronSchedules from "../cron-schedules.json";
import { instrumentPgPool } from "./lib/db-instrumentation";
import type { ApiDb } from "./lib/db-types";
import { env } from "./lib/env";
import { writeWorkerTelemetry } from "./lib/log";
import {
  currentRequestRuntime,
  withRequestRuntime,
  type RequestQuerySpan,
  type RequestRuntime,
  type StorageBindings,
} from "./lib/request-runtime";
import { nowDate } from "./lib/time";
import { createProductionApp } from "./production-bootstrap";
import { rpcSignalHandler } from "./signals/context/route";
import { consumeWorkflowContinuation } from "./signals/services/api-continuation.service";
import { getDatasetName } from "./signals/external/axiom";
import {
  admitQueueMonitor$,
  runQueueMonitor$,
  runWorkflowProgress$,
} from "./signals/services/api-task.service";
import { settleIncludingAbort } from "./signals/utils";

interface WorkerBindings extends StorageBindings {
  readonly HYPERDRIVE: Hyperdrive;
  readonly API_TASKS?: {
    create(options: { params: { apiTask: string } }): Promise<unknown>;
  };
  readonly APNS?: RequestRuntime["apns"];
  readonly GCP_MTLS?: RequestRuntime["gcpMtls"];
}

function traceWorkerQuery(
  name: string,
  execute: (span: RequestQuerySpan) => Promise<unknown>,
): Promise<unknown> {
  return tracing.enterSpan(name, async (span) => {
    span.setAttributes({
      "db.system": "postgresql",
      "db.system.name": "postgresql",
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
    span.setAttribute("okou.outcome", "error");
    span.setAttribute(
      "error.type",
      result.error instanceof Error ? result.error.name : "unknown",
    );
    throw result.error;
  });
}

// Share the compiled router across the isolate. Resolve the root signal only
// for each invocation, including private Workflow service requests.
const app = createProductionApp(() => {
  const runtime = currentRequestRuntime();
  if (!runtime) {
    throw new Error("Worker route dispatched outside a request");
  }
  return runtime.signal;
});

function workerRuntime(
  bindings: WorkerBindings,
  requestSpan: Span,
  signal: AbortSignal,
): RequestRuntime {
  let database: ApiDb | undefined;
  return {
    signal,
    apns: bindings.APNS,
    gcpMtls: bindings.GCP_MTLS,
    storage: bindings,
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
    ...(bindings.API_TASKS
      ? {
          wakeApiTask: async (apiTask: string) => {
            await bindings.API_TASKS?.create({ params: { apiTask } });
          },
        }
      : {}),
    traceQuery: traceWorkerQuery,
    observeHttp(method, route, status) {
      requestSpan.setAttributes({
        "http.request.method": method,
        ...("path_template" in route
          ? { "http.route": route.path_template }
          : { "okou.request_kind": route.request_kind }),
        "http.response.status_code": status,
        "okou.runtime": "cloudflare-workers",
        "okou.outcome": status >= 500 ? "error" : "success",
      });
    },
  };
  function activeClientError(error: Error): void {
    requestSpan.setAttribute("okou.db.connection_error", error.name);
  }
}

const admitMonitor = rpcSignalHandler(admitQueueMonitor$);
const consumeMonitor = rpcSignalHandler(runQueueMonitor$);
const consumeProgress = rpcSignalHandler(runWorkflowProgress$);

// Only the private Workflow service binding reaches this named entrypoint.
// Every RPC owns its own graph, signal and Hyperdrive clients. No work or
// connection may escape into a later Workflow step.
export class ApiTaskRunner extends WorkerEntrypoint<WorkerBindings> {
  // rpcSignalHandler forwards every argument after its signal to the command.
  // Keeping the signal last here makes a direct handler reference a type error.
  #invoke<T extends string>(
    kind: string,
    operation: (
      wake: RequestRuntime["wakeApiTask"],
      signal: AbortSignal,
    ) => Promise<T>,
    timeoutMs = 40_000,
  ) {
    return tracing.enterSpan("api.task", (span) => {
      span.setAttribute("okou.api.commit_sha", env("GIT_COMMIT_SHA"));
      span.setAttribute("okou.task.kind", kind);
      const signal = AbortSignal.timeout(timeoutMs);
      const runtime = workerRuntime(this.env, span, signal);
      return withRequestRuntime(runtime, async () => {
        // A failed RPC can become a persisted Workflow error. Keep SQL and
        // driver diagnostics out of Workflow history.
        const result = await settleIncludingAbort(() => {
          return operation(runtime.wakeApiTask, signal);
        });
        if (!result.ok) {
          span.setAttribute("okou.task.outcome", "error");
          throw new Error("API task RPC failed");
        }
        span.setAttribute("okou.task.outcome", result.value);
        return result.value;
      });
    });
  }

  async admitMonitor(scheduledTime: number, capabilities = false) {
    const outcome = await this.#invoke(
      "monitor-chat-event-queue",
      (_wake, signal) => {
        return admitMonitor(signal, scheduledTime);
      },
    );
    // Older Workflows only know the admission outcome. An older API ignores
    // the extra argument and makes the new Workflow skip the extra RPC.
    return capabilities
      ? { outcome, workflowProgress: true, continuations: true }
      : outcome;
  }

  consumeContinuation(key?: string) {
    return this.#invoke(
      "continuation",
      (wake, signal) => {
        return consumeWorkflowContinuation(signal, key, wake);
      },
      90_000,
    );
  }

  consumeWorkflowProgress() {
    return this.#invoke("refresh-workflow-progress", (_wake, signal) => {
      return consumeProgress(signal);
    });
  }

  consumeMonitor(scheduledTime?: number) {
    return this.#invoke("monitor-chat-event-queue", (_wake, signal) => {
      return consumeMonitor(signal, scheduledTime);
    });
  }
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
    const runtime = workerRuntime(
      bindings,
      requestSpan,
      new AbortController().signal,
    );
    return withRequestRuntime(runtime, async () => {
      return await app.fetch(request, bindings, context);
    });
  });
}

interface CronContext {
  readonly exports: { readonly default: Pick<typeof globalThis, "fetch"> };
}

async function dispatchCron(context: CronContext, path: string): Promise<void> {
  // A loopback fetch gives each job its own request runtime and Hyperdrive
  // connections, and never sends the cron credential over the public network.
  const url = new URL(path, env("OKOU_API_BACKEND_URL"));
  const response = await context.exports.default.fetch(url.href, {
    headers: { Authorization: `Bearer ${env("CRON_SECRET")}` },
    redirect: "manual",
  });
  await response.arrayBuffer();
  if (!response.ok) {
    throw new Error(`Cron ${path} returned HTTP ${response.status}`);
  }
}

async function scheduled(
  controller: ScheduledController,
  _bindings: WorkerBindings,
  context: CronContext,
): Promise<void> {
  // A failed request must not replay successful siblings in the same tick.
  controller.noRetry();
  const jobs = Object.entries(cronSchedules).filter(([, schedule]) => {
    return schedule === controller.cron;
  });
  if (jobs.length === 0) {
    throw new Error(`Unknown cron schedule: ${controller.cron}`);
  }
  const results = await Promise.allSettled(
    jobs.map(async ([path]) => {
      const started = performance.now();
      const result = await settleIncludingAbort(dispatchCron(context, path));
      writeWorkerTelemetry(getDatasetName("web-logs"), {
        _time: nowDate().toISOString(),
        type: "cron_dispatch",
        path_template: path,
        duration_ms: performance.now() - started,
        outcome: result.ok ? "completed" : "failed",
      });
      if (!result.ok) {
        throw result.error;
      }
    }),
  );
  const failures = results.flatMap((result) => {
    return result.status === "rejected" ? [result.reason] : [];
  });
  if (failures.length) {
    throw new AggregateError(failures, "Scheduled API jobs failed");
  }
}

export default { fetch: workerFetch, scheduled };
