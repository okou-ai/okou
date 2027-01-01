import { channel } from "node:diagnostics_channel";
import { onTestFinished } from "vitest";
import { now } from "../lib/time";
import type {
  ExecutionContext,
  Hyperdrive,
  Socket,
  Span,
  Tracing,
} from "@cloudflare/workers-types";
import type { HttpHandler } from "msw";
import { ApnsTransport } from "../apns-worker";
import type { SignedApnsNotification } from "../lib/apns-transport";
import { env, mockEnv } from "../lib/env";
import type { RequestRuntime } from "../lib/request-runtime";
import { server } from "../mocks/server";
import worker from "../worker";

/** A span of the Workers tracing SDK that records nothing. */
class UntracedSpan implements Span {
  get isTraced(): boolean {
    return false;
  }
  setAttribute(): this {
    return this;
  }
  setAttributes(): this {
    return this;
  }
  recordException(): void {}
  end(): void {}
}

/** The Workers tracing SDK of a host that traces nothing. */
const untraced: Readonly<Tracing> = {
  enterSpan(_name, callback, ...args) {
    return callback(new UntracedSpan(), ...args);
  },
  startActiveSpan(_name, callback, ...args) {
    return callback(new UntracedSpan(), ...args);
  },
  startSpan() {
    return new UntracedSpan();
  },
  getActiveSpan() {
    return undefined;
  },
  Span: UntracedSpan,
};

/** The Hyperdrive binding for the local database; the pg pool connects over TCP itself. */
function localHyperdrive(): Hyperdrive {
  const connectionString = env("DATABASE_URL");
  const url = new URL(connectionString);
  return {
    connectionString,
    host: url.hostname,
    ip: url.hostname,
    port: Number(url.port || 5432),
    user: decodeURIComponent(url.username),
    password: decodeURIComponent(url.password),
    database: url.pathname.slice(1),
    connect(): Socket {
      throw new Error("Hyperdrive sockets are not used by the pg pool");
    },
  };
}

// Only requests made by the private service can reach its Apple handler.
function bindApns(ctx: ExecutionContext, provider: HttpHandler) {
  const transport = new ApnsTransport(ctx, {});
  return {
    send: server.boundary((notification: SignedApnsNotification) => {
      server.use(provider);
      return transport.send(notification);
    }),
  };
}

export interface WorkerDiagnosticsChannelEvent {
  readonly channel: string;
  readonly message: unknown;
  readonly timestamp: number;
}

export interface WorkerTraceItem {
  readonly scriptName: string | null;
  readonly diagnosticsChannelEvents: WorkerDiagnosticsChannelEvent[];
}

export interface WorkerCronController {
  readonly cron: string;
  readonly scheduledTime: number;
  noRetry(): void;
}

export interface WorkerHost {
  tail(traces: readonly WorkerTraceItem[]): Promise<void>;
  request(path: string, init: RequestInit): Promise<Response>;
  scheduled(
    controller: WorkerCronController,
    fetch: typeof globalThis.fetch,
  ): Promise<void>;
}

export function workerHost(options?: {
  readonly apnsProvider?: HttpHandler;
  readonly media?: RequestRuntime["storage"]["MEDIA"];
  readonly gcpMtls?: RequestRuntime["gcpMtls"];
}): WorkerHost {
  // Local TCP connections outlive the invocation, unlike Hyperdrive sockets.
  // Retire idle clients before pools from successive fetches and tails pile up.
  mockEnv("DB_POOL_IDLE_TIMEOUT_MS", 250);
  const executionContext: ExecutionContext = {
    waitUntil() {
      throw new Error("Unexpected Worker lifetime extension");
    },
    passThroughOnException() {},
    exports: {},
    props: {},
    tracing: untraced,
    abort() {},
  };
  const bindings = {
    HYPERDRIVE: localHyperdrive(),
    ...(options?.apnsProvider
      ? { APNS: bindApns(executionContext, options.apnsProvider) }
      : {}),
    ...(options?.gcpMtls ? { GCP_MTLS: options.gcpMtls } : {}),
  };
  return {
    tail(traces: readonly WorkerTraceItem[]) {
      return worker.tail(traces, {
        ...bindings,
        CHAT_LAUNCH_PRODUCER: "api-test",
        MEDIA: options?.media,
      });
    },
    async request(path: string, init: RequestInit): Promise<Response> {
      return await worker.fetch(
        new Request(`http://api.test${path}`, init),
        { ...bindings, CHAT_LAUNCH_CONSUMER: "api-test-chat-tail" },
        executionContext,
      );
    },
    scheduled(
      controller: WorkerCronController,
      fetch: typeof globalThis.fetch,
    ): Promise<void> {
      return worker.scheduled(controller, bindings, {
        exports: { default: { fetch } },
      });
    },
  };
}

export function captureCompletionPushes() {
  return captureWorkerTrace("okou.chat.completion-push.v1");
}

export function captureDriveUploads() {
  return captureWorkerTrace("okou.chat.drive-upload.v1");
}

/** Capture the producer's actual diagnostics so tests can delay or replay the batch. */
function captureWorkerTrace(name: string) {
  const events: { channel: string; message: unknown; timestamp: number }[] = [];
  const capture = (message: unknown) => {
    events.push({ channel: name, message, timestamp: now() });
  };
  const source = channel(name);
  source.subscribe(capture);
  onTestFinished(() => {
    source.unsubscribe(capture);
  });
  return { scriptName: "api-test", diagnosticsChannelEvents: events };
}
