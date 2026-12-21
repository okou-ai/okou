import "./instrument";
import { captureException } from "@sentry/node";
import { singleton } from "./lib/singleton";
import { createRunnerDispatchPool } from "./runner-dispatch-pool.node";
import { withRunnerDispatchTransport } from "./signals/external/runner-dispatch-transport";
import { createProductionApp } from "./production-bootstrap";

// Vercel function entry point built by `@hono/vite-build/vercel` (see
// `vite.config.ts`). Distinct from `./server.ts`, which is the long-lived
// Node entry used by `pnpm dev` / `pnpm start`. Vercel can't host the
// realtime relay WebSocket — Epic #12128 pivoted to Plan D (browser-direct
// to OpenAI), and the WS scaffolding has since been retired.
//
// (no-op API release marker refreshed for production delivery at 2026-11-06T21:06:45+08:00)

const app = (() => {
  const instanceAbortController = new AbortController();

  process.once("SIGTERM", () => {
    const error = new Error("Aborted due to terminated function instance");
    error.name = "AbortError";
    instanceAbortController.abort(error);
  });

  return createProductionApp(instanceAbortController.signal, captureException);
})();

const runnerDispatchTransport = singleton(() => {
  return createRunnerDispatchPool();
});

const fetch: typeof app.fetch = (...args) => {
  return withRunnerDispatchTransport(runnerDispatchTransport(), () => {
    return app.fetch(...args);
  });
};

export default { fetch };
