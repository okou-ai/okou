import assert from "node:assert/strict";
import { resolve } from "node:path";
import process from "node:process";
import { test } from "node:test";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { apiTestEnvironment } from "../src/__tests__/test-environment.ts";
import { bundleWorker } from "./worker-modules.mjs";
import { workerSchemas } from "./worker-schemas.mjs";
import {
  scheduledWorkflowOptions,
  workerModules,
} from "./worker-test-runtime.mjs";

test("the scheduled Workflow finishes a tick with the real progress RPC and an empty queue", async (t) => {
  // A tick scans all tenants. Run on a freshly migrated test database before any API traffic.
  const database = process.env.DATABASE_URL;
  assert.ok(database, "Expected a disposable API task test database");
  const { hostname, pathname } = new globalThis.URL(database);
  assert.ok(
    (hostname === "postgres" && pathname === "/postgres") ||
      (["localhost", "127.0.0.1", "[::1]"].includes(hostname) &&
        pathname.endsWith("_test")),
    "Use the CI service or a local database ending in _test",
  );
  const apiRoot = resolve(import.meta.dirname, "..");
  const name = "scheduled-tasks";
  const { outputFiles } = await bundleWorker(apiRoot, [workerSchemas]);
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      cf: false,
      telemetry: { enabled: false },
      workers: [
        await scheduledWorkflowOptions(apiRoot, name),
        {
          name: "api",
          compatibilityDate: "2026-09-02",
          compatibilityFlags: ["nodejs_compat", "global_fetch_strictly_public"],
          modulesRoot: resolve(apiRoot, "dist-worker"),
          modules: workerModules(outputFiles),
          bindings: { ...apiTestEnvironment, DATABASE_URL: database },
          hyperdrives: { HYPERDRIVE: database },
          workflows: {
            API_TASKS: { name, className: "Scheduled", scriptName: name },
          },
          outboundService() {
            assert.fail("An idle tick must not call an external service");
          },
        },
      ],
    }),
  );
  t.after(() => {
    return runtime.dispose();
  });
  const { MONITOR } = await runtime.getBindings(name);
  const schedule = { cron: "* * * * *", scheduledTime: Date.now() };
  const instance = await MONITOR.create({ params: { schedule } });
  const result = await t.waitFor(
    async () => {
      const current = await instance.status();
      assert.ok(["complete", "errored", "terminated"].includes(current.status));
      return current;
    },
    { timeout: 20_000 },
  );
  assert.equal(result.status, "complete", result.error?.message);
  assert.deepEqual(result.output, ["completed"]);
});
