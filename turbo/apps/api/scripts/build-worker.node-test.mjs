import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { resolve } from "node:path";
import process from "node:process";
import { test } from "node:test";

import { build } from "esbuild";
import { workerRequireBanner } from "./worker-bundle-banner.mjs";
import { lowerSchemas } from "./worker-schemas.mjs";

const apiRoot = resolve(import.meta.dirname, "..");
const { outputFiles } = await build({
  stdin: {
    contents: `const pg = require("pg"); const email = require("@react-email/render"); module.exports = { pg, email };`,
    resolveDir: apiRoot,
  },
  platform: "node",
  format: "cjs",
  bundle: true,
  write: false,
  alias: {
    "pg-native": resolve(apiRoot, "src/worker-unsupported-pg-native.ts"),
    "@react-email/render": resolve(
      apiRoot,
      "src/worker-unsupported-react-email.ts",
    ),
  },
});
const runtimeRequire = createRequire(import.meta.url);
function load(forceNative = false) {
  const commonJsModule = { exports: {} };
  // Isolate pg's native-selection input without changing the test process env.
  const runtimeProcess = {
    ...process,
    env: { ...process.env, NODE_PG_FORCE_NATIVE: forceNative ? "1" : "" },
  };
  new Function("require", "module", "exports", "process", outputFiles[0].text)(
    runtimeRequire,
    commonJsModule,
    commonJsModule.exports,
    runtimeProcess,
  );
  return commonJsModule.exports;
}

test("Worker require interop initializes real Node builtins when import.meta.url is absent", async () => {
  const result = await build({
    stdin: {
      contents: `${workerRequireBanner}\nexport const EventEmitter = require("node:events").EventEmitter; export const processes = [require("process"), require("node:process")];`,
    },
    platform: "node",
    format: "cjs",
    bundle: true,
    write: false,
    // Reproduce the legacy Workers module-registry input, not Node's file URL.
    define: { "import.meta.url": "undefined" },
  });
  const commonJsModule = { exports: {} };
  new Function("require", "module", "exports", result.outputFiles[0].text)(
    runtimeRequire,
    commonJsModule,
    commonJsModule.exports,
  );
  const { EventEmitter, processes } = commonJsModule.exports;
  assert.equal(processes[0], process);
  assert.equal(processes[1], process);
  const emitter = new EventEmitter();
  let observed;
  emitter.on("probe", (value) => {
    observed = value;
  });
  emitter.emit("probe", "worker-native-require");
  assert.equal(observed, "worker-native-require");
});

test("Worker pg shim preserves real JS client initialization without connecting", () => {
  const { pg } = load();
  const client = new pg.Client();
  assert.equal(typeof client.query, "function");
  assert.ok(client.connection);
  assert.equal(client._connected, false);
  // Reading the lazy branch is also safe; only native construction fails.
  assert.throws(() => {
    return new pg.native.Client();
  }, /pg-native\/libpq is unsupported.*JavaScript.*NODE_PG_FORCE_NATIVE/);
});

test("forced native selection fails actionably on client construction, not startup", () => {
  const { pg } = load(true);
  assert.throws(() => {
    return new pg.Client();
  }, /pg-native\/libpq is unsupported/);
});

test("optional React renderer initializes safely and never fabricates email HTML", () => {
  const { email } = load();
  assert.throws(() => {
    return email.render();
  }, /Supply pre-rendered html\/text to Resend/);
});

test("Worker contracts allocate only the requested fields and preserve shared Zod values", async () => {
  const dir = resolve(apiRoot, "../../packages/api-contracts/src/contracts");
  const contents = lowerSchemas(
    resolve(dir, "fixture.ts"),
    `
    import { initContract } from "./trpc-contract";
    import { string as text, object } from "zod";
    const c = initContract();
    const shared = object({ label: text() });
    export const visible = text();
    export const routes = c.router({
      edit: { method:"POST", path:"/edit", body: shared, query: object({ id: text() }),
        responses: { 200: shared, 400: text(), 404: visible } },
      ingest: { method:"POST", path:"/api/webhooks/run/telemetry", body: text(), responses:{} }
    });
    export function read() { return { shared }; }
    export function shadow(shared) { return shared; }
  `,
  );
  const calls = [];
  const zod = runtimeRequire("zod");
  const result = await build({
    stdin: { contents, loader: "ts", resolveDir: dir },
    bundle: true,
    write: false,
    format: "cjs",
    platform: "node",
    external: ["zod"],
  });
  const mod = { exports: {} };
  new Function("require", "module", result.outputFiles[0].text)((name) => {
    assert.equal(name, "zod");
    return {
      ...zod,
      string() {
        const schema = zod.string();
        calls.push(schema);
        return schema;
      },
    };
  }, mod);
  const { routes, visible, shadow, read } = mod.exports;
  assert.equal(calls.length, 2);
  assert.deepEqual(calls, [visible, routes.ingest.body]);
  assert.equal(shadow("local"), "local");
  const route = routes.edit;
  assert.deepEqual(Object.keys(route.responses), ["200", "400", "404"]);
  assert.equal(route.responses[404], visible);
  assert.equal(route.responses[400].parse("err"), "err");
  assert.equal(calls.length, 3);
  assert.equal(route.body, route.responses[200]);
  assert.equal(route.body, read().shared);
  assert.equal(calls.length, 4);
  const query = route.query;
  assert.deepEqual(query.parse({ id: "1", drop: true }), { id: "1" });
  assert.equal(route.query, query);
  assert.equal(calls.length, 5);
});

test("Worker leaves effects, metadata and ordinary JSON initializers eager", () => {
  const source = `
    import { string, object } from "zod";
    import { string as other } from "./unrelated";
    const responseJsonSchema = { type:"object", properties:{}, required:["slugs"] };
    const unrelatedSchema = other();
    const configured = string(options());
    const registered = string().meta({id:"test"});
    const shape = object({ ...readFields() });
    const parsed = string().parse("test");
    const dynamic = object({ [readKey()]: string() });
  `;
  assert.equal(lowerSchemas(resolve(apiRoot, "test.ts"), source), undefined);
});
