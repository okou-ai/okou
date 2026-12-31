import { createStore } from "ccstate";
import { tracing } from "cloudflare:workers";
import type {
  ExecutionContext,
  Hyperdrive,
  ScheduledController,
  Span,
  TraceItem,
} from "@cloudflare/workers-types";
import { uuid } from "zod";
import { trace } from "@opentelemetry/api";
import { drizzle } from "drizzle-orm/node-postgres";
import { Pool } from "pg";

import cronSchedules from "../cron-schedules.json";
import { instrumentPgPool } from "./lib/db-instrumentation";
import type { ApiDb } from "./lib/db-types";
import { env } from "./lib/env";
import { logger, writeWorkerTelemetry } from "./lib/log";
import { PgDiagnostics } from "./lib/pg-diagnostics";
import {
  currentRequestRuntime,
  withRequestRuntime,
  type RequestQuerySpan,
  type RequestRuntime,
  type StorageBindings,
} from "./lib/request-runtime";
import { nowDate } from "./lib/time";
import { createProductionApp } from "./production-bootstrap";
import { requestIO, runInvocation } from "./signals/context/request-io";
import { setRootSignal$ } from "./signals/context/root";
import {
  CHAT_LAUNCH_CHANNEL,
  COMPLETION_PUSH_CHANNEL,
  DRIVE_UPLOAD_CHANNEL,
} from "./signals/external/chat-launch";
import { VIDEO_POSTER_CHANNEL } from "./signals/external/video-poster";
import { consumeVideoUpload$ } from "./signals/services/video-poster.service";
import { consumeDriveUpload$ } from "./signals/services/drive-upload-worker";
import { consumeCompletionPush$ } from "./signals/services/completion-push.service";
import { consumeChatLaunch$ } from "./signals/services/chat-launch-tail.service";
import { getDatasetName } from "./signals/external/axiom";
import { settleIncludingAbort } from "./signals/utils";

import { VoiceUpload as VoiceUploadHandler } from "./lib/voice-upload";

import { AgentCatalogRelay as CatalogHandler } from "./lib/agent-catalog-relay";
export class AgentCatalogRelay extends CatalogHandler {}
export class VoiceUpload extends VoiceUploadHandler {}

interface WorkerBindings extends StorageBindings {
  readonly HYPERDRIVE: Hyperdrive;
  readonly CHAT_LAUNCH_PRODUCER?: string;
  readonly CHAT_LAUNCH_CONSUMER?: string;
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
// for each request.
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
  const dbDiagnostics = new PgDiagnostics();
  return {
    dbDiagnostics,
    chatLaunchTail: Boolean(bindings.CHAT_LAUNCH_CONSUMER),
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
        dbDiagnostics.watch(pool, activeClientError);
        database = drizzle(pool);
      }
      return database;
    },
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

async function workerFetch(
  request: Request,
  bindings: WorkerBindings,
  context: ExecutionContext,
): Promise<Response> {
  const catalog =
    /^\/api\/remote-devices\/agent-catalog\/live\/([0-9a-f]{64})$/u.exec(
      new URL(request.url).pathname,
    );
  if (
    catalog?.[1] &&
    request.method === "GET" &&
    bindings.AGENT_CATALOG &&
    request.headers.get("Upgrade")?.toLowerCase() === "websocket"
  ) {
    const namespace = bindings.AGENT_CATALOG;
    const reply = await namespace
      .get(namespace.idFromString(catalog[1]))
      .fetch("https://catalog.internal/live", {
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol":
            request.headers.get("Sec-WebSocket-Protocol") ?? "",
        },
      });
    const headers = new Headers();
    const protocol = reply.headers.get("Sec-WebSocket-Protocol");
    if (protocol) {
      headers.set("Sec-WebSocket-Protocol", protocol);
    }
    const init = {
      status: reply.status,
      webSocket: reply.webSocket,
      headers,
    };
    return new Response(null, init);
  }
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

// Unsupported codecs and failed transforms are local to a single upload.
async function consumePoster(work: Promise<void>, fileId: string) {
  const result = await settleIncludingAbort(work);
  if (!result.ok) {
    logger("video-poster").warn("Video poster unavailable", {
      fileId,
      reason: result.error instanceof Error ? result.error.name : "unknown",
    });
  }
}

// Only the private consumer has a producer binding. Ignore ordinary API
// invocations without constructing a store or opening a database connection.
async function tail(
  traces: readonly Pick<TraceItem, "scriptName" | "diagnosticsChannelEvents">[],
  bindings: WorkerBindings,
): Promise<void> {
  const runIds = new Set<string>();
  const videoIds = new Set<string>();
  const pushIds = new Set<string>();
  const driveIds = new Set<string>();
  const channels = new Map([
    [CHAT_LAUNCH_CHANNEL, runIds],
    [VIDEO_POSTER_CHANNEL, videoIds],
    [COMPLETION_PUSH_CHANNEL, pushIds],
    [DRIVE_UPLOAD_CHANNEL, driveIds],
  ]);
  for (const item of traces) {
    if (
      !bindings.CHAT_LAUNCH_PRODUCER ||
      item.scriptName !== bindings.CHAT_LAUNCH_PRODUCER
    ) {
      continue;
    }
    for (const event of item.diagnosticsChannelEvents) {
      const ids = channels.get(event.channel);
      if (!ids) {
        continue;
      }
      const id = uuid().safeParse(event.message);
      if (id.success) {
        ids.add(id.data);
      }
    }
  }
  if (!runIds.size && !videoIds.size && !pushIds.size && !driveIds.size) {
    return;
  }
  await tracing.enterSpan("api.chat_launch_tail", async (span) => {
    span.setAttributes({
      "okou.api.commit_sha": env("GIT_COMMIT_SHA"),
      "okou.chat.launch_count": runIds.size,
      "okou.video.poster_count": videoIds.size,
      "okou.chat.completion_push_count": pushIds.size,
      "okou.chat.drive_upload_count": driveIds.size,
    });
    const signal = new AbortController().signal;
    const runtime = workerRuntime(bindings, span, signal);
    const started = performance.now();
    const result = await settleIncludingAbort(() => {
      return withRequestRuntime(runtime, () => {
        return runInvocation(async () => {
          // One tail batch can mix actors. Keep memoized reads local to each
          // event and drain all work before the invocation releases its pool.
          const io = requestIO();
          for (const [channel, ids] of channels) {
            for (const id of ids) {
              const store = createStore();
              store.set(setRootSignal$, signal);
              if (channel === DRIVE_UPLOAD_CHANNEL) {
                io.join(store.set(consumeDriveUpload$, id, signal));
              } else if (channel === COMPLETION_PUSH_CHANNEL) {
                io.join(store.set(consumeCompletionPush$, id, signal));
              } else if (channel === CHAT_LAUNCH_CHANNEL) {
                io.join(store.set(consumeChatLaunch$, id, signal));
              } else {
                io.join(
                  consumePoster(store.set(consumeVideoUpload$, id, signal), id),
                );
              }
            }
          }
          await io.finishRequired();
        });
      });
    });
    writeWorkerTelemetry(getDatasetName("web-logs"), {
      _time: nowDate().toISOString(),
      type: "chat_launch_tail",
      launch_count: runIds.size,
      poster_count: videoIds.size,
      completion_push_count: pushIds.size,
      drive_upload_count: driveIds.size,
      api_commit_sha: env("GIT_COMMIT_SHA"),
      duration_ms: performance.now() - started,
      outcome: result.ok ? "completed" : "failed",
    });
    if (!result.ok) {
      throw result.error;
    }
  });
}

export default { fetch: workerFetch, scheduled, tail };
