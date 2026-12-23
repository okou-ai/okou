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
import { env } from "../lib/env";
import type { RequestRuntime } from "../lib/request-runtime";
import { server } from "../mocks/server";
import worker, { ApiTaskRunner } from "../worker";
import { createLocalTask, webChatHost } from "./api-task-host";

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
export function localHyperdrive(): Hyperdrive {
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

/** Simulate an available, rejecting or absent Workflow binding. */
export function workerHost(options?: {
  readonly apnsProvider?: HttpHandler;
  readonly gcpMtls?: RequestRuntime["gcpMtls"];
  readonly onFirstTask?: () => void;
  readonly taskBinding?: "bound" | "reject" | "unbound";
}) {
  const workflowKeys: string[] = [];
  const workflows: Promise<unknown>[] = [];
  let onFirstTask = options?.onFirstTask;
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
  const workflow = {
    create({ params }: { params: { apiTask: string } }): Promise<void> {
      onFirstTask?.();
      onFirstTask = undefined;
      workflowKeys.push(params.apiTask);
      if (options?.taskBinding === "reject") {
        return Promise.reject(new Error("Workflow creation unavailable"));
      }
      return createLocalTask(params.apiTask, () => {
        const runtime = new ApiTaskRunner(executionContext, bindings);
        const execution = runtime.consumeContinuation(params.apiTask);
        workflows.push(execution);
        return execution;
      });
    },
  };
  const bindings = {
    HYPERDRIVE: localHyperdrive(),
    API_TASKS: options?.taskBinding === "unbound" ? undefined : workflow,
    ...(options?.apnsProvider
      ? { APNS: bindApns(executionContext, options.apnsProvider) }
      : {}),
    ...(options?.gcpMtls ? { GCP_MTLS: options.gcpMtls } : {}),
  };
  return {
    workflows,
    workflowKeys,
    tasks: new ApiTaskRunner(executionContext, bindings),
    async request(path: string, init: RequestInit): Promise<Response> {
      return await worker.fetch(
        new Request(`http://api.test${path}`, init),
        bindings,
        path === "/api/chat/events" && init.method === "POST"
          ? { ...executionContext, ...webChatHost }
          : executionContext,
      );
    },
  };
}
