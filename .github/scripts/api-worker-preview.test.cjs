const assert = require("node:assert/strict");
const { test, before, after, afterEach } = require("node:test");
const { createRequire } = require("node:module");
const childProcess = require("node:child_process");
const timers = require("node:timers/promises");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {
  packSecrets,
  parseEnvironment,
  request,
  command,
  sharedDatabase,
  main,
} = require("./api-worker-preview.cjs");

// .github is outside the pnpm workspace. Resolve the API's existing MSW
// dependency from its owning package, independent of the invocation directory.
const requireApi = createRequire(
  path.resolve(__dirname, "../../turbo/apps/api/package.json"),
);
const { http, HttpResponse } = requireApi("msw");
const { setupServer } = requireApi("msw/node");
const server = setupServer();
const boundaryErrors = [];
before(() => {
  server.events.on("unhandledException", ({ error }) =>
    boundaryErrors.push(error),
  );
  server.listen({
    onUnhandledRequest(incoming) {
      const error = new Error(`Unhandled ${incoming.method} ${incoming.url}`);
      boundaryErrors.push(error);
      throw error; // The installed MSW print.error() only logs; reject explicitly.
    },
  });
});
afterEach(() => {
  server.resetHandlers();
  // The production adapter sanitizes fetch failures. They must not hide a
  // missing handler or a failed assertion inside an MSW response resolver.
  assert.deepEqual(boundaryErrors.splice(0), []);
});
after(() => server.close());
const neonBase = "https://console.neon.tech/api/v2/projects/test-project";
const cfBase = `https://api.cloudflare.com/client/v4/accounts/${"a".repeat(32)}`;
const prUrl = "https://api.github.com/repos/example/repository/pulls/123";
const neon = (method, route) => request(neonBase, "test-token", method, route);
test("Worker consumes the exact prepared shared branch through a direct GET-only connection", async () => {
  const branch = {
    id: "br-shared-preview",
    name: "preview/pr-123",
    current_state: "ready",
  };
  const requests = [];
  server.use(
    http.get(`${neonBase}/branches`, ({ request: incoming }) => {
      const url = new URL(incoming.url);
      requests.push([incoming.method, `/branches${url.search}`]);
      assert.equal(url.searchParams.get("search"), branch.name);
      assert.equal(url.searchParams.get("limit"), "100");
      return HttpResponse.json({
        branches: [
          { ...branch, id: "br-unrelated", name: "preview/pr-123-other" },
          branch,
        ],
      });
    }),
    http.get(`${neonBase}/branches/${branch.id}`, () =>
      HttpResponse.json({ branch }),
    ),
    http.get(`${neonBase}/connection_uri`, ({ request: incoming }) => {
      assert.deepEqual(Object.fromEntries(new URL(incoming.url).searchParams), {
        branch_id: branch.id,
        database_name: "neondb",
        role_name: "neondb_owner",
        pooled: "false",
      });
      return HttpResponse.json({
        uri: "postgresql://preview:password@ep-shared.example.neon.tech/neondb",
      });
    }),
  );
  const database = await sharedDatabase(neon, branch.name);
  assert.equal(database.hostname, "ep-shared.example.neon.tech");
  assert.equal(database.searchParams.get("sslmode"), "verify-full");
  assert.equal(requests[0][1], "/branches?search=preview%2Fpr-123&limit=100");
});

test("a missing shared branch fails instead of allocating another Neon branch", async () => {
  const requests = [];
  server.use(
    http.get(`${neonBase}/branches`, ({ request: incoming }) => {
      const url = new URL(incoming.url);
      requests.push([incoming.method, `/branches${url.search}`]);
      return HttpResponse.json({ branches: [] });
    }),
  );
  await assert.rejects(
    sharedDatabase(neon, "preview/pr-123"),
    /Expected one existing shared API database branch/,
  );
  assert.deepEqual(requests, [
    ["GET", "/branches?search=preview%2Fpr-123&limit=100"],
  ]);
});

function operationEnvironment(t, values) {
  const previous = new Map();
  for (const [key, value] of Object.entries(values)) {
    previous.set(key, process.env[key]);
    if (value === undefined) delete process.env[key];
    else process.env[key] = value;
  }
  t.after(() => {
    for (const [key, value] of previous) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
  });
}

test("closed-PR cleanup releases its Worker and Hyperdrive without managing shared exports", async (t) => {
  operationEnvironment(t, {
    JOB_REF: "pr-123",
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
    GH_TOKEN: "test-token",
    GITHUB_REPOSITORY: "example/repository",
    NEON_API_KEY: undefined,
    NEON_PROJECT_ID: undefined,
  });
  const requests = [];
  server.use(
    http.get(prUrl, () => HttpResponse.json({ state: "closed" })),
    http.get(`${cfBase}/hyperdrive/configs`, () =>
      HttpResponse.json({
        success: true,
        result: [{ name: "okou-api-preview-pr-123", id: "b".repeat(32) }],
      }),
    ),
    ...[
      `${cfBase}/workers/scripts/okou-api-preview-pr-123`,
      `${cfBase}/hyperdrive/configs/${"b".repeat(32)}`,
    ].map((url) =>
      http.delete(url, ({ request: incoming }) => {
        assert.equal(
          incoming.headers.get("authorization"),
          "Bearer test-token",
        );
        requests.push([incoming.method, new URL(incoming.url).pathname]);
        return HttpResponse.json({ success: true, result: null });
      }),
    ),
  );
  await main("cleanup");
  assert.deepEqual(
    requests.filter(([method]) => method === "DELETE"),
    [
      [
        "DELETE",
        `/client/v4/accounts/${"a".repeat(32)}/workers/scripts/okou-api-preview-pr-123`,
      ],
      [
        "DELETE",
        `/client/v4/accounts/${"a".repeat(32)}/hyperdrive/configs/${"b".repeat(32)}`,
      ],
    ],
  );
});

test("a superseded PR revision is rejected before database or Cloudflare operations", async (t) => {
  operationEnvironment(t, {
    JOB_REF: "pr-123",
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
    GH_TOKEN: "test-token",
    GITHUB_REPOSITORY: "example/repository",
    EXPECTED_PR_HEAD_SHA: "1".repeat(40),
    GITHUB_EVENT_NAME: "pull_request",
  });
  server.use(
    http.get(prUrl, () =>
      HttpResponse.json({
        state: "open",
        head: {
          sha: "2".repeat(40),
          repo: { full_name: "example/repository" },
        },
      }),
    ),
  );
  await assert.rejects(main("deploy"), /Superseded PR revision/);
});

test("an unreadable later Hyperdrive page stops cleanup before mutations", async (t) => {
  operationEnvironment(t, {
    JOB_REF: "pr-123",
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
    GH_TOKEN: "test-token",
    GITHUB_REPOSITORY: "example/repository",
  });
  server.use(
    http.get(prUrl, () => HttpResponse.json({ state: "closed" })),
    http.get(`${cfBase}/hyperdrive/configs`, ({ request: incoming }) => {
      const page = new URL(incoming.url).searchParams.get("page");
      return page === "1"
        ? HttpResponse.json({
            success: true,
            result: Array.from({ length: 100 }, (_, i) => ({
              id: i.toString(16).padStart(32, "0"),
              name: `unrelated-${i}`,
            })),
          })
        : HttpResponse.json({ success: false }, { status: 500 });
    }),
  );
  await assert.rejects(main("cleanup"), /HTTP 500/);
});

function deploymentFixture(t, environment = {}, production = false) {
  const root = path.resolve(__dirname, "../..");
  const cwd = process.cwd();
  process.chdir(root);
  t.after(() => process.chdir(cwd));
  const directory = fs.mkdtempSync(
    path.join(os.tmpdir(), "shared-worker-test-"),
  );
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const previewRef = environment.JOB_REF ?? "pr-123";
  const envFile = path.join(directory, "runtime.env");
  fs.writeFileSync(
    envFile,
    `ENV=preview\nDATABASE_URL=postgresql://pooled.example.neon.tech/neondb\nSENTRY_AUTH_TOKEN=build-credential\nOKOU_API_BACKEND_URL=https://okou-api-preview-${previewRef}.vm0.workers.dev\nGIT_COMMIT_SHA=${"3".repeat(40)}\nAXIOM_DATASET_SUFFIX=dev\nAXIOM_TOKEN_TELEMETRY=\nPRIVATE_KEY=private-runtime-credential\nAPI_VALIDATED_ENV={"DATABASE_URL":"postgresql://pooled.example.neon.tech/neondb"}\n`,
    { mode: 0o600 },
  );
  const outputFile = path.join(directory, "outputs");
  operationEnvironment(t, {
    JOB_REF: "pr-123",
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
    GH_TOKEN: "test-token",
    GITHUB_REPOSITORY: "example/repository",
    EXPECTED_PR_HEAD_SHA: "1".repeat(40),
    NEON_API_KEY: "test-token",
    NEON_PROJECT_ID: "test-project",
    API_ENV_FILE: envFile,
    CF_API_TRACES_DESTINATION: "okou-api-dev-traces",
    CF_API_LOGS_DESTINATION: "okou-api-dev-logs",
    GCP_MTLS_CERTIFICATE_ID: undefined,
    GCP_MTLS_CERTIFICATE_CHAIN: undefined,
    GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER: undefined,
    GITHUB_OUTPUT: outputFile,
    GITHUB_STEP_SUMMARY: undefined,
    ...environment,
  });
  const branch = {
    id: production ? "br-shared-production" : "br-shared-preview",
    name: production ? "production" : `preview/${previewRef}`,
    current_state: "ready",
  };
  const hyperdrive = {
    id: production ? "e6429223ada347a9bd4e3c2fb949fbd5" : "b".repeat(32),
    name: production ? "okou-api-production" : `okou-api-preview-${previewRef}`,
    caching: { disabled: true },
  };
  const databaseHost = "ep-shared.example.neon.tech";
  const databaseUser = "preview";
  const mutations = [];
  const taskEnv = production ? "production" : previewRef;
  const taskScript = "okou-api-tasks-" + taskEnv;
  server.use(
    http.get(cfBase + "/workers/scripts/" + taskScript + "/subdomain", () =>
      HttpResponse.json({
        success: true,
        result: { enabled: false, previews_enabled: false },
      }),
    ),
    http.get(cfBase + "/workflows/okou-api-monitor-" + taskEnv, () =>
      HttpResponse.json({
        success: true,
        result: {
          script_name: taskScript,
          class_name: "ApiTaskWorkflow",
          schedules: [{ cron: "* * * * *" }],
        },
      }),
    ),
  );
  server.use(
    http.get(`${cfBase}/workers/scripts/${hyperdrive.name}/settings`, () =>
      HttpResponse.json({
        success: true,
        result: { bindings: [{ type: "secret_text", name: "API_ENV_JSON_9" }] },
      }),
    ),
    http.get(`${cfBase}/workers/scripts/${hyperdrive.name}/subdomain`, () =>
      HttpResponse.json({
        success: true,
        result: { enabled: false, previews_enabled: false },
      }),
    ),
    http.get(`${cfBase}/hyperdrive/configs/${hyperdrive.id}`, () =>
      HttpResponse.json({ success: true, result: hyperdrive }),
    ),
    http.get(`${cfBase}/workers/subdomain`, () =>
      HttpResponse.json({
        success: true,
        result: { subdomain: production ? "test-account" : "vm0" },
      }),
    ),
    http.get(prUrl, () =>
      HttpResponse.json({
        state: "open",
        head: {
          sha: "1".repeat(40),
          repo: { full_name: "example/repository" },
        },
      }),
    ),
    http.get(`${neonBase}/branches`, ({ request: incoming }) => {
      assert.equal(
        new URL(incoming.url).searchParams.get("search"),
        branch.name,
      );
      return HttpResponse.json({ branches: [branch] });
    }),
    http.get(`${neonBase}/branches/${branch.id}`, () =>
      HttpResponse.json({ branch }),
    ),
    http.get(`${neonBase}/connection_uri`, ({ request: incoming }) => {
      const params = new URL(incoming.url).searchParams;
      assert.equal(params.get("branch_id"), branch.id);
      assert.equal(params.get("pooled"), "false");
      return HttpResponse.json({
        uri: `postgresql://${databaseUser}:password@${databaseHost}/neondb`,
      });
    }),
    http.get(`${cfBase}/hyperdrive/configs`, ({ request: incoming }) => {
      const query = new URL(incoming.url).searchParams;
      assert.equal(query.get("per_page"), "100");
      const page = Number(query.get("page"));
      return HttpResponse.json({
        success: true,
        result:
          page === 1
            ? Array.from({ length: 100 }, (_, i) => ({
                id: i.toString(16).padStart(32, "0"),
                name: `okou-api-preview-pr-${i + 1}`,
              }))
            : [hyperdrive],
      });
    }),
    http.put(
      `${cfBase}/hyperdrive/configs/${hyperdrive.id}`,
      async ({ request: incoming }) => {
        assert.equal(
          incoming.headers.get("authorization"),
          "Bearer test-token",
        );
        const body = await incoming.json();
        mutations.push([incoming.method, new URL(incoming.url).pathname]);
        assert.deepEqual(body, {
          name: hyperdrive.name,
          origin: {
            scheme: "postgres",
            host: databaseHost,
            port: 5432,
            database: "neondb",
            user: databaseUser,
            password: "password",
          },
          caching: { disabled: true },
        });
        return HttpResponse.json({ success: true, result: hyperdrive });
      },
    ),
  );
  return { hyperdrive, outputFile, envFile, mutations };
}

// Stand in for the API's env:validate, which owns the schema: it receives the
// final Worker runtime in a private file and appends the decoded record.
function validateEnvironment(args) {
  const file = args.at(-1);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);
  const runtime = parseEnvironment(fs.readFileSync(file, "utf8"));
  fs.appendFileSync(
    file,
    `API_VALIDATED_ENV=${JSON.stringify({ DATABASE_URL: runtime.DATABASE_URL, ENV: runtime.ENV, DB_POOL_MAX: 10 })}\n`,
  );
  return { file, runtime };
}

test("a superseded merge group cannot republish a PR preview after building", async (t) => {
  const branch = `gh-readonly-queue/main/pr-123-${"2".repeat(40)}`;
  const { mutations } = deploymentFixture(t, {
    EXPECTED_PR_HEAD_SHA: undefined,
    PREVIEW_MERGE_REF: `refs/heads/${branch}`,
    GITHUB_SHA: "3".repeat(40),
  });
  let built = false;
  server.use(
    http.get(
      `https://api.github.com/repos/example/repository/git/ref/heads/${branch}`,
      () =>
        HttpResponse.json({ object: { sha: (built ? "4" : "3").repeat(40) } }),
    ),
  );
  t.mock.method(childProcess, "spawnSync", (_command, args) => {
    if (args.includes("env:validate")) validateEnvironment(args);
    else if (args.includes("build")) built = true;
    else assert.fail("Unexpected upload");
    return { status: 0 };
  });
  await assert.rejects(main("deploy"), /Superseded queue revision/);
  assert.equal(built, true);
  assert.deepEqual(mutations, []);
});

const apnsConfig = path.resolve(
  __dirname,
  "../../turbo/apps/api/wrangler.apns.json",
);
const apnsService = `${cfBase}/workers/scripts/okou-apns-transport-v1`;

function taskConfigPath(args) {
  const file = args[args.indexOf("--config") + 1];
  return file && path.basename(file) === "tasks.json" ? file : undefined;
}

function failUploads(t, failures) {
  t.mock.method(timers, "setTimeout", async () => {});
  const calls = { builds: 0, uploads: 0 };
  const warnings = [];
  t.mock.method(console, "warn", (message) => warnings.push(message));
  t.after(() => assert.doesNotMatch(warnings.join("\n"), /secret-value/));
  t.mock.method(childProcess, "spawnSync", (_command, args) => {
    if (args.includes("env:validate")) {
      validateEnvironment(args);
    } else if (args.includes(apnsConfig)) {
      assert.ok(args.includes("deploy"));
      assert.ok(!args.includes("--secrets-file"));
    } else if (args.includes("build")) {
      calls.builds++;
    } else if (taskConfigPath(args)) {
      assert.ok(!args.includes("--secrets-file"));
    } else {
      assert.ok(args.includes("deploy"));
      if (++calls.uploads <= failures)
        return { status: 1, stderr: "secret-value" };
    }
    return { status: 0 };
  });
  return calls;
}

test("preview fails after three retries without repeating setup or emitting outputs", async (t) => {
  const { mutations, outputFile } = deploymentFixture(t);
  const calls = failUploads(t, 4);
  await assert.rejects(main("deploy"), /Deploy API Worker preview failed/);
  assert.deepEqual(calls, { builds: 1, uploads: 4 });
  assert.equal(mutations.length, 1);
  assert.equal(fs.existsSync(outputFile), false);
});

test("a superseded PR cannot retry a failed Worker upload", async (t) => {
  deploymentFixture(t);
  const calls = failUploads(t, 1);
  server.use(
    http.get(prUrl, () =>
      HttpResponse.json({
        state: "open",
        head: {
          sha: (calls.uploads ? "2" : "1").repeat(40),
          repo: { full_name: "example/repository" },
        },
      }),
    ),
  );
  await assert.rejects(main("deploy"), /Superseded PR revision/);
  assert.deepEqual(calls, { builds: 1, uploads: 1 });
});

test("a Worker cannot publish with a different PR's API callback origin", async (t) => {
  const { envFile, mutations } = deploymentFixture(t);
  fs.writeFileSync(
    envFile,
    fs
      .readFileSync(envFile, "utf8")
      .replace("preview-pr-123.", "preview-pr-456."),
  );
  await assert.rejects(main("deploy"), /runtime and Worker origin must match/);
  assert.deepEqual(mutations, []);
});

// Capture the actual Wrangler files before the deploy script removes them.
async function captureDeployment(t, mode) {
  const commands = [];
  let validated, configPath, secretsPath, upload;
  t.mock.method(childProcess, "spawnSync", (_command, args) => {
    if (args.includes("env:validate")) {
      validated = validateEnvironment(args);
      commands.push("validate");
    } else if (args.includes("build")) {
      commands.push("build");
    } else if (args.includes(apnsConfig)) {
      assert.ok(args.includes("deploy"));
      assert.ok(!args.includes("--secrets-file"));
      commands.push("apns");
    } else if (taskConfigPath(args)) {
      assert.equal(commands.at(-1), "upload");
      assert.ok(args.includes("deploy"));
      assert.ok(!args.includes("--secrets-file"));
      assert.equal(
        args[args.indexOf("--tag") + 1],
        upload.runtime.GIT_COMMIT_SHA,
      );
      const taskConfig = JSON.parse(
        fs.readFileSync(taskConfigPath(args), "utf8"),
      );
      const target = mode === "deploy-production" ? "production" : "staging";
      assert.equal(taskConfig.name, "okou-api-tasks-" + target);
      assert.equal(taskConfig.workers_dev, false);
      assert.equal(taskConfig.preview_urls, false);
      assert.deepEqual(taskConfig.routes, []);
      assert.equal(taskConfig.hyperdrive, undefined);
      assert.deepEqual(taskConfig.services, [
        {
          binding: "TASKS",
          service: upload.config.name,
          entrypoint: "ApiTaskRunner",
        },
      ]);
      assert.deepEqual(taskConfig.workflows, [
        {
          binding: "MONITOR",
          name: "okou-api-monitor-" + target,
          class_name: "ApiTaskWorkflow",
          schedules: ["* * * * *"],
        },
      ]);
      commands.push("tasks");
    } else {
      assert.ok(args.includes("deploy"));
      configPath = args[args.indexOf("--config") + 1];
      secretsPath = args[args.indexOf("--secrets-file") + 1];
      for (const file of [configPath, secretsPath]) {
        assert.equal(fs.statSync(file).mode & 0o777, 0o600);
      }
      const config = JSON.parse(fs.readFileSync(configPath, "utf8"));
      const secrets = JSON.parse(fs.readFileSync(secretsPath, "utf8"));
      const { API_VALIDATED_ENV, ...runtime } = JSON.parse(
        Array.from(
          { length: Number(secrets.API_ENV_JSON_PARTS) },
          (_, i) => secrets[`API_ENV_JSON_${i}`],
        ).join(""),
      );
      assert.deepEqual(JSON.parse(API_VALIDATED_ENV), { DB_POOL_MAX: 10 });
      assert.equal(secrets.API_ENV_JSON_9, "{}");
      upload = { args, config, runtime };
      commands.push("upload");
    }
    return { status: 0 };
  });
  await main(mode);
  assert.deepEqual(
    commands,
    mode === "deploy-production"
      ? ["validate", "apns", "upload", "tasks"]
      : process.env.JOB_REF === "staging"
        ? ["validate", "build", "upload", "tasks"]
        : ["validate", "build", "upload"],
  );
  assert.equal(fs.existsSync(configPath), false);
  assert.equal(fs.existsSync(path.dirname(secretsPath)), false);
  assert.equal(fs.existsSync(path.dirname(validated.file)), false);
  const { DATABASE_URL, AXIOM_TOKEN_TELEMETRY, ...rest } = validated.runtime;
  assert.deepEqual(
    upload.runtime,
    AXIOM_TOKEN_TELEMETRY ? { ...rest, AXIOM_TOKEN_TELEMETRY } : rest,
  );
  assert.ok(
    upload.config.compatibility_flags.includes("global_fetch_strictly_public"),
  );
  return upload;
}

function assertExports(
  { logs, traces, redact_query_string },
  prefix,
  traceRate,
) {
  assert.equal(redact_query_string, true);
  assert.equal(logs.invocation_logs, true);
  assert.equal(logs.enabled, true);
  assert.equal(traces.enabled, true);
  assert.equal(logs.head_sampling_rate, 1);
  assert.equal(traces.head_sampling_rate, traceRate);
  assert.deepEqual(logs.destinations, [`${prefix}-logs`]);
  assert.deepEqual(traces.destinations, [`${prefix}-traces`]);
}

test("preview binds native exports without a destination credential in the Worker", async (t) => {
  const { hyperdrive, outputFile } = deploymentFixture(t);
  const { config, runtime } = await captureDeployment(t, "deploy");
  assert.equal(config.placement, undefined);
  assert.equal(config.services, undefined);
  assert.deepEqual(config.triggers.crons, []);
  assert.deepEqual(config.hyperdrive, [
    { binding: "HYPERDRIVE", id: hyperdrive.id },
  ]);
  assertExports(config.observability, "okou-api-dev", 1);
  assert.equal(config.workers_dev, true);
  assert.equal(runtime.PRIVATE_KEY, "private-runtime-credential");
  assert.equal(JSON.stringify(config).includes(runtime.PRIVATE_KEY), false);
  assert.equal(
    fs.readFileSync(outputFile, "utf8"),
    `worker-url=https://okou-api-preview-pr-123.vm0.workers.dev\nsource-sha=${"3".repeat(40)}\n`,
  );
});

test("preview binds only its same-account application storage", async (t) => {
  const { envFile } = deploymentFixture(t);
  fs.appendFileSync(
    envFile,
    [
      `R2_ACCOUNT_ID=${"a".repeat(32)}`,
      "R2_HOSTED_SITES_BUCKET_NAME=sites-dev",
      "R2_PRIVATE_ARTIFACTS_BUCKET_NAME=private-dev",
      "R2_USER_ARTIFACTS_BUCKET_NAME=public-dev",
      "R2_USER_STORAGES_BUCKET_NAME=storage-dev",
      "R2_PREFILL_BUCKET_NAME=prefill-reader",
      "R2_STATIC_BUCKET_NAME=release-reader",
      "",
    ].join("\n"),
  );
  const { config } = await captureDeployment(t, "deploy");
  assert.deepEqual(config.r2_buckets, [
    { binding: "USER_STORAGES_BUCKET", bucket_name: "storage-dev" },
    { binding: "PUBLIC_ARTIFACTS_BUCKET", bucket_name: "public-dev" },
    { binding: "PRIVATE_ARTIFACTS_BUCKET", bucket_name: "private-dev" },
    { binding: "HOSTED_SITES_BUCKET", bucket_name: "sites-dev" },
  ]);
});

for (const [target, settings] of [
  ["a different account", `R2_ACCOUNT_ID=${"b".repeat(32)}`],
  [
    "a custom endpoint",
    `R2_ACCOUNT_ID=${"a".repeat(32)}\nS3_ENDPOINT=https://storage.example.test`,
  ],
]) {
  test(`preview preserves the configured S3 client for ${target}`, async (t) => {
    const { envFile } = deploymentFixture(t);
    fs.appendFileSync(
      envFile,
      `${settings}\nR2_USER_STORAGES_BUCKET_NAME=storage-dev\n`,
    );
    const { config, runtime } = await captureDeployment(t, "deploy");
    assert.deepEqual(config.r2_buckets, []);
    assert.equal(runtime.R2_USER_STORAGES_BUCKET_NAME, "storage-dev");
  });
}

test("staging deploys its private credential and Google certificate identity", async (t) => {
  const provider =
    "projects/123456789/locations/global/workloadIdentityPools/api-staging/providers/x509";
  const certificateChain = JSON.stringify(["bGVhZg==", "cm9vdA=="]);
  const { envFile } = deploymentFixture(t, {
    JOB_REF: "staging",
    GCP_MTLS_CERTIFICATE_ID: "c".repeat(32),
    GCP_MTLS_CERTIFICATE_CHAIN: certificateChain,
    GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER: provider,
  });
  const sharedEnvironment =
    fs
      .readFileSync(envFile, "utf8")
      .replace(
        "AXIOM_TOKEN_TELEMETRY=\n",
        "AXIOM_TOKEN_TELEMETRY=private-product-token\n",
      ) +
    "GCP_LLM_PROJECT_ID=test-project\n" +
    "GCP_FCM_SERVICE_ACCOUNT_EMAIL=fcm-dev@test-project.iam.gserviceaccount.com\n";
  fs.writeFileSync(envFile, sharedEnvironment);
  const { config, runtime } = await captureDeployment(t, "deploy");
  assert.equal(config.name, "okou-api-preview-staging");
  assert.equal(config.placement, undefined);
  assert.deepEqual(config.triggers.crons, []);
  assertExports(config.observability, "okou-api-dev", 1);
  assert.deepEqual(config.mtls_certificates, [
    { binding: "GCP_MTLS", certificate_id: "c".repeat(32) },
  ]);
  assert.equal(runtime.AXIOM_TOKEN_TELEMETRY, "private-product-token");
  assert.equal(runtime.GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER, provider);
  assert.equal(runtime.GCP_MTLS_CERTIFICATE_CHAIN, certificateChain);
  assert.equal(runtime.GCP_LLM_PROJECT_ID, "test-project");
  assert.equal(
    runtime.GCP_FCM_SERVICE_ACCOUNT_EMAIL,
    "fcm-dev@test-project.iam.gserviceaccount.com",
  );
  assert.equal(fs.readFileSync(envFile, "utf8"), sharedEnvironment);
});

const schedulesUrl = `${cfBase}/workers/scripts/okou-api-production/schedules`;
const schedules = require("../../turbo/apps/api/cron-schedules.json");
const productionCrons = [...new Set(Object.values(schedules))];

function productionFixture(t, environment = {}) {
  server.use(
    http.get(`${apnsService}/subdomain`, () =>
      HttpResponse.json({
        success: true,
        result: { enabled: false, previews_enabled: false },
      }),
    ),
    http.get(`${apnsService}/settings`, () =>
      HttpResponse.json({
        success: true,
        result: { bindings: [], logpush: false, tail_consumers: [] },
      }),
    ),
    http.get(schedulesUrl, () =>
      HttpResponse.json({
        success: true,
        result: {
          schedules: productionCrons.toReversed().map((cron) => ({ cron })),
        },
      }),
    ),
  );
  const provider =
    "projects/123456789/locations/global/workloadIdentityPools/api-production/providers/x509";
  const certificateChain = JSON.stringify(["bGVhZg==", "cm9vdA=="]);
  const { envFile, outputFile, hyperdrive, mutations } = deploymentFixture(
    t,
    {
      JOB_REF: undefined,
      NEON_API_KEY: undefined,
      NEON_PROJECT_ID: undefined,
      GH_TOKEN: undefined,
      GITHUB_REPOSITORY: undefined,
      EXPECTED_PR_HEAD_SHA: undefined,
      CF_API_LOGS_DESTINATION: "okou-api-prod-logs",
      CF_API_TRACES_DESTINATION: "okou-api-prod-traces",
      GCP_MTLS_CERTIFICATE_ID: "d".repeat(32),
      GCP_MTLS_CERTIFICATE_CHAIN: certificateChain,
      GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER: provider,
      ...environment,
    },
    true,
  );
  const releaseRuntime = {
    ENV: "production",
    GIT_COMMIT_SHA: "4".repeat(40),
    CLERK_PUBLISHABLE_KEY: "pk_live_test",
    CLERK_SECRET_KEY: "sk_live_test",
    APP_URL: "https://app.okou.ai",
    OKOU_API_BACKEND_URL: "https://api.okou.ai",
    DATABASE_URL:
      "postgresql://production:password@ep-production-pooler.example.neon.tech/neondb",
    AXIOM_DATASET_SUFFIX: "prod",
    GCP_LLM_PROJECT_ID: "test-project",
    GCP_FCM_SERVICE_ACCOUNT_EMAIL:
      "fcm-production@test-project.iam.gserviceaccount.com",
  };
  const sharedEnvironment = `${Object.entries(releaseRuntime)
    .map(([key, value]) => `${key}=${value}\n`)
    .join(
      "",
    )}API_VALIDATED_ENV={"DATABASE_URL":"${releaseRuntime.DATABASE_URL}"}\n`;
  fs.writeFileSync(envFile, sharedEnvironment);
  const { DATABASE_URL, ...workerSettings } = releaseRuntime;
  const workerRuntime = {
    ...workerSettings,
    GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER: provider,
    GCP_MTLS_CERTIFICATE_CHAIN: certificateChain,
  };
  return {
    envFile,
    outputFile,
    hyperdrive,
    mutations,
    releaseRuntime,
    sharedEnvironment,
    workerRuntime,
  };
}

const versionsUrl = `${cfBase}/workers/scripts/okou-api-production/versions`;

test("production retries the prebuilt Worker upload without changing Hyperdrive", async (t) => {
  const { mutations, outputFile, releaseRuntime } = productionFixture(t);
  server.use(
    http.get(
      cfBase + "/workflows/okou-api-monitor-production",
      () => new HttpResponse(null, { status: 404 }),
      { once: true },
    ),
    http.get(versionsUrl, () =>
      HttpResponse.json({ success: true, result: { items: [] } }),
    ),
  );
  const calls = failUploads(t, 3);
  await main("deploy-production");
  assert.deepEqual(calls, { builds: 0, uploads: 4 });
  assert.deepEqual(mutations, []);
  assert.ok(
    fs
      .readFileSync(outputFile, "utf8")
      .includes(`source-sha=${releaseRuntime.GIT_COMMIT_SHA}`),
  );
});

test("production fails verification if the workers.dev origin is still enabled", async (t) => {
  const { outputFile } = productionFixture(t);
  server.use(
    http.get(`${cfBase}/workers/scripts/okou-api-production/subdomain`, () =>
      HttpResponse.json({
        success: true,
        result: { enabled: true, previews_enabled: false },
      }),
    ),
  );
  const calls = failUploads(t, 0);
  await assert.rejects(main("deploy-production"), /workers.dev/);
  assert.equal(calls.uploads, 1);
  assert.equal(fs.existsSync(outputFile), false);
});

test("production stops before upload when its Hyperdrive enables caching", async (t) => {
  const { hyperdrive, mutations } = productionFixture(t);
  hyperdrive.caching.disabled = false;
  await assertRejectedBeforeBuild(
    t,
    "deploy-production",
    mutations,
    /caching disabled/,
  );
});

test("a conflicting Workflow owner stops production before publishing any Worker", async (t) => {
  const { outputFile } = productionFixture(t);
  server.use(
    http.get(cfBase + "/workflows/okou-api-monitor-production", () =>
      HttpResponse.json({
        success: true,
        result: { script_name: "other-service", class_name: "ApiTaskWorkflow" },
      }),
    ),
  );
  const calls = failUploads(t, 0);
  await assert.rejects(
    main("deploy-production"),
    /Unexpected API task Workflow owner/,
  );
  assert.equal(calls.uploads, 0);
  assert.equal(fs.existsSync(outputFile), false);
});

test("production withholds success if the monitor schedule was not installed", async (t) => {
  const { outputFile } = productionFixture(t);
  server.use(
    http.get(cfBase + "/workflows/okou-api-monitor-production", () =>
      HttpResponse.json({
        success: true,
        result: {
          script_name: "okou-api-tasks-production",
          class_name: "ApiTaskWorkflow",
          schedules: [],
        },
      }),
    ),
  );
  const calls = failUploads(t, 0);
  await assert.rejects(
    main("deploy-production"),
    /did not confirm the private API task Workflow/,
  );
  assert.equal(calls.uploads, 1);
  assert.equal(fs.existsSync(outputFile), false);
});

test("missing production Cron Triggers fail verification without repeating the upload", async (t) => {
  const { outputFile } = productionFixture(t);
  server.use(
    http.get(schedulesUrl, () =>
      HttpResponse.json({ success: true, result: { schedules: [] } }),
    ),
  );
  const calls = failUploads(t, 0);
  await assert.rejects(main("deploy-production"), /Cron Triggers/);
  assert.deepEqual(calls, { builds: 0, uploads: 1 });
  assert.equal(fs.existsSync(outputFile), false);
});

test("a failed upload that created the production tag cannot duplicate rollback history", async (t) => {
  const { releaseRuntime, outputFile } = productionFixture(t);
  server.use(
    http.get(versionsUrl, () =>
      HttpResponse.json({
        success: true,
        result: {
          items: [
            { annotations: { "workers/tag": releaseRuntime.GIT_COMMIT_SHA } },
          ],
        },
      }),
    ),
  );
  const calls = failUploads(t, 1);
  await assert.rejects(main("deploy-production"), /release tag already exists/);
  assert.deepEqual(calls, { builds: 0, uploads: 1 });
  assert.equal(fs.existsSync(outputFile), false);
});

test("production refuses to bind an APNs sender that exports device paths", async (t) => {
  productionFixture(t);
  server.use(
    http.get(`${apnsService}/settings`, () =>
      HttpResponse.json({
        success: true,
        result: { bindings: [], observability: { traces: { enabled: true } } },
      }),
    ),
  );
  const calls = failUploads(t, 0);
  await assert.rejects(
    main("deploy-production"),
    /APNs transport must be private and untraced/,
  );
  assert.equal(calls.uploads, 0);
});

test("production publishes the tagged release with its pinned Hyperdrive and public origin", async (t) => {
  const {
    envFile,
    outputFile,
    hyperdrive,
    mutations,
    releaseRuntime,
    sharedEnvironment,
    workerRuntime,
  } = productionFixture(t);
  const { args, config, runtime } = await captureDeployment(
    t,
    "deploy-production",
  );
  assert.equal(args[args.indexOf("--tag") + 1], releaseRuntime.GIT_COMMIT_SHA);
  assert.equal(config.name, "okou-api-production");
  const transport = require(apnsConfig);
  assert.equal(transport.workers_dev, false);
  assert.equal(transport.preview_urls, false);
  assert.deepEqual(transport.routes, []);
  assert.equal(transport.observability.enabled, false);
  assert.equal(transport.observability.traces.enabled, false);
  assert.equal(transport.observability.logs.enabled, false);
  assert.deepEqual(config.services, [
    { binding: "APNS", service: transport.name },
  ]);
  assert.deepEqual(config.placement, { region: "aws:us-west-2" });
  assert.equal(config.workers_dev, false);
  assert.equal(config.preview_urls, false);
  assert.deepEqual(config.routes, []);
  assert.deepEqual(config.triggers.crons, productionCrons);
  assertExports(config.observability, "okou-api-prod", 0.1);
  assert.deepEqual(config.hyperdrive, [
    { binding: "HYPERDRIVE", id: hyperdrive.id },
  ]);
  assert.deepEqual(config.mtls_certificates, [
    { binding: "GCP_MTLS", certificate_id: "d".repeat(32) },
  ]);
  assert.deepEqual(runtime, workerRuntime);
  assert.deepEqual(mutations, []);
  assert.equal(
    fs.readFileSync(outputFile, "utf8"),
    `worker-url=https://api.okou.ai\nsource-sha=${releaseRuntime.GIT_COMMIT_SHA}\n`,
  );
  assert.equal(fs.readFileSync(envFile, "utf8"), sharedEnvironment);
});

async function assertRejectedBeforeBuild(t, mode, mutations, reason) {
  const commands = t.mock.method(childProcess, "spawnSync", () => {
    throw new Error("Deployment started with unsafe telemetry settings");
  });
  await assert.rejects(main(mode), reason);
  assert.equal(commands.mock.callCount(), 0);
  assert.deepEqual(mutations, []);
}

for (const [target, key, slug] of [
  ["pr-123", "CF_API_LOGS_DESTINATION", undefined],
  ["staging", "CF_API_LOGS_DESTINATION", "okou-api-prod-logs"],
  ["staging", "CF_API_TRACES_DESTINATION", "okou-api-dev-logs"],
  ["production", "CF_API_LOGS_DESTINATION", "okou-api-dev-logs"],
]) {
  test(`${target} rejects ${key}=${slug ?? "(missing)"} before deployment`, async (t) => {
    const production = target === "production";
    const { mutations } = production
      ? productionFixture(t, { [key]: slug })
      : deploymentFixture(t, { JOB_REF: target, [key]: slug });
    await assertRejectedBeforeBuild(
      t,
      production ? "deploy-production" : "deploy",
      mutations,
      new RegExp(`requires a valid ${key} slug`),
    );
  });
}

test("native deployment rejects a non-dev Axiom configuration before changing resources", async (t) => {
  const { envFile, mutations } = deploymentFixture(t);
  fs.writeFileSync(
    envFile,
    `ENV=preview\nGIT_COMMIT_SHA=${"3".repeat(40)}\nAXIOM_DATASET_SUFFIX=prod\n`,
  );
  await assertRejectedBeforeBuild(
    t,
    "deploy",
    mutations,
    /requires an Axiom dev configuration/,
  );
});

test("production reserves a binding for APNs alongside mTLS and all four R2 buckets", () => {
  const runtime = {
    GCP_MTLS_CERTIFICATE_CHAIN: "test-chain",
    KEY: "x".repeat(120 * 4096),
  };
  assert.equal(
    packSecrets({ ...runtime, ENV: "preview" }).API_ENV_JSON_PARTS,
    "121",
  );
  assert.throws(
    () => packSecrets({ ...runtime, ENV: "production" }),
    /Worker binding budget/,
  );
});

test("encrypted environment chunks preserve multibyte values and stay below the per-secret limit", () => {
  const runtime = { ENV: "preview", KEY: "🔐中".repeat(3000), EMPTY: "" };
  const secrets = packSecrets(runtime);
  const count = Number(secrets.API_ENV_JSON_PARTS);
  assert.ok(count > 1);
  const joined = Array.from({ length: count }, (_, index) => {
    const part = secrets[`API_ENV_JSON_${index}`];
    assert.ok(Buffer.byteLength(part) <= 4096);
    return part;
  }).join("");
  assert.deepEqual(JSON.parse(joined), runtime);
  // Simulate retained old Cloudflare secrets after the runtime shrinks.
  Object.assign(secrets, packSecrets({ ENV: "preview" }));
  assert.equal(secrets.API_ENV_JSON_PARTS, "1");
  assert.deepEqual(JSON.parse(secrets.API_ENV_JSON_0), { ENV: "preview" });
});

test("resolver literal environment records preserve multiline credentials and equals signs", () => {
  const values = parseEnvironment(
    "ENV=preview\nPRIVATE_KEY=-----BEGIN KEY-----\nsecret==\n-----END KEY-----\nTOKEN=a=b=c\nEMPTY=\n",
  );
  assert.deepEqual(values, {
    ENV: "preview",
    PRIVATE_KEY: "-----BEGIN KEY-----\nsecret==\n-----END KEY-----",
    TOKEN: "a=b=c",
    EMPTY: "",
  });
});

test("deployment reports only Wrangler's startup measurement alongside the source revision", async (t) => {
  const { outputFile } = deploymentFixture(t);
  const summary = path.join(path.dirname(outputFile), "summary");
  operationEnvironment(t, { GITHUB_STEP_SUMMARY: summary });
  const logs = [];
  t.mock.method(console, "log", (...args) => logs.push(args.join(" ")));
  t.mock.method(childProcess, "spawnSync", (_command, args) => {
    if (args.includes("env:validate")) validateEnvironment(args);
    return {
      status: 0,
      stdout: Buffer.from(
        args.includes("deploy")
          ? "secret-value\nWorker Startup Time: 123 ms secret-value\nWorker Startup Time: \x1b[32m704.5\x1b[0m ms\r\n"
          : "Worker Startup Time: 99 ms\n",
      ),
      stderr: Buffer.from("secret-value"),
    };
  });
  await main("deploy");
  const report = fs.readFileSync(summary, "utf8");
  for (const output of [report, logs.join("\n")]) {
    assert.ok(output.includes("3".repeat(40)));
    assert.match(output, /^Cloudflare Worker startup_time_ms=704\.5$/m);
    assert.doesNotMatch(output, /secret-value|startup_time_ms=(?:99|123)/);
  }
});

test("deployment failures expose numeric diagnostics without printing credentials or provider messages", (t) => {
  const secret = "postgres://secret:password@database";
  t.mock.method(childProcess, "spawnSync", () => ({
    status: 1,
    stdout: Buffer.from(`runtime configuration: ${secret}`),
    stderr: Buffer.from(
      `Uncaught TypeError: ${secret}\n at worker.js:12:345 [code: 10021]\nAuthorization: Bearer secret-value`,
    ),
  }));
  assert.throws(
    () => command("Deploy API Worker preview", [], {}, process.cwd()),
    (error) => {
      assert.equal(
        error.message,
        "Deploy API Worker preview failed (Cloudflare code 10021; startup TypeError; worker.js:12:345) (output withheld to protect credentials)",
      );
      return true;
    },
  );
});

test("startup CPU rejection retains its fixed classification without provider text or credentials", (t) => {
  const secret = "postgres://secret:password@database";
  t.mock.method(childProcess, "spawnSync", () => ({
    status: 1,
    stdout: Buffer.from(`runtime configuration: ${secret}`),
    stderr: Buffer.from(
      `Script startup exceeded CPU time limit. [code: 10021]\nAuthorization: Bearer ${secret}`,
    ),
  }));
  assert.throws(
    () => command("Deploy API Worker preview", [], {}, process.cwd()),
    (error) => {
      assert.equal(
        error.message,
        "Deploy API Worker preview failed (Cloudflare code 10021; Worker startup time limit exceeded) (output withheld to protect credentials)",
      );
      return true;
    },
  );
});

test("control-plane failures withhold credentials and never replay uncertain requests", async () => {
  const secret = "postgres://secret:password@database";
  server.use(
    http.post(
      "https://api.cloudflare.com/client/v4/configs",
      async ({ request: incoming }) => {
        assert.equal(incoming.headers.get("authorization"), `Bearer ${secret}`);
        assert.equal(new URL(incoming.url).searchParams.get("token"), secret);
        assert.deepEqual(await incoming.json(), { password: secret });
        return new HttpResponse(secret, { status: 400 });
      },
    ),
  );
  await assert.rejects(
    request(
      "https://api.cloudflare.com/client/v4",
      secret,
      "POST",
      `/configs?token=${secret}`,
      {
        password: secret,
      },
    ),
    (error) =>
      !error.message.includes(secret) &&
      error.message.includes("api.cloudflare.com POST /configs") &&
      error.message.includes("HTTP 400"),
  );
  let attempts = 0;
  server.use(
    http.post("https://api.cloudflare.com/client/v4/configs", () => {
      attempts += 1;
      return HttpResponse.error();
    }),
  );
  await assert.rejects(
    request("https://api.cloudflare.com/client/v4", secret, "POST", "/configs"),
    (error) =>
      !error.message.includes(secret) && error.message.includes("not retried"),
  );
  assert.equal(attempts, 1);
});

test("Hyperdrive inventory exposes only exact PR identities across all pages", async (t) => {
  operationEnvironment(t, {
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
  });
  const names = [
    "okou-api-preview-staging",
    "okou-api-production",
    "okou-api-preview-pr-0123",
    "okou-api-preview-pr-123-copy",
  ];
  server.use(
    http.get(`${cfBase}/hyperdrive/configs`, ({ request }) => {
      const page = new URL(request.url).searchParams.get("page");
      return HttpResponse.json({
        success: true,
        result:
          page === "1"
            ? Array.from({ length: 100 }, (_, i) => ({
                name: names[i] ?? `other-${i}`,
              }))
            : [
                {
                  name: "okou-api-preview-pr-123",
                  id: "b".repeat(32),
                  origin: { user: "private" },
                },
              ],
      });
    }),
  );
  assert.deepEqual(await main("list-previews"), { 123: "b".repeat(32) });
});

test("scheduled cleanup rechecks bindings and closure and collects orphaned Hyperdrives", async (t) => {
  const id = "b".repeat(32);
  const closedAt = "2026-10-02T00:00:00Z";
  operationEnvironment(t, {
    JOB_REF: "pr-123",
    CLOUDFLARE_ACCOUNT_ID: "a".repeat(32),
    CLOUDFLARE_API_TOKEN: "test-token",
    GH_TOKEN: "test-token",
    GITHUB_REPOSITORY: "example/repository",
    EXPECTED_HYPERDRIVE_ID: id,
    EXPECTED_CLOSED_AT: closedAt,
  });
  const worker = `${cfBase}/workers/scripts/okou-api-preview-pr-123`;
  const deleted = [];
  let binding = "c".repeat(32);
  let closed = true;
  let reopen = false;
  server.use(
    http.get(prUrl, () =>
      HttpResponse.json({
        state: closed ? "closed" : "open",
        closed_at: closed ? closedAt : null,
      }),
    ),
    http.get(`${cfBase}/hyperdrive/configs`, () =>
      HttpResponse.json({
        success: true,
        result: [{ name: "okou-api-preview-pr-123", id }],
      }),
    ),
    http.get(`${worker}/settings`, () => {
      if (reopen) closed = false;
      return binding
        ? HttpResponse.json({
            success: true,
            result: { bindings: [{ type: "hyperdrive", id: binding }] },
          })
        : new HttpResponse(null, { status: 404 });
    }),
    ...[worker, `${cfBase}/hyperdrive/configs/${id}`].map((url) =>
      http.delete(url, () => {
        deleted.push(url);
        return HttpResponse.json({ success: true, result: null });
      }),
    ),
  );
  process.env.EXPECTED_HYPERDRIVE_ID = "d".repeat(32);
  await assert.rejects(main("cleanup"), /Hyperdrive changed/);
  process.env.EXPECTED_HYPERDRIVE_ID = id;
  await assert.rejects(main("cleanup"), /does not bind/);
  binding = id;
  reopen = true;
  await assert.rejects(main("cleanup"), /PR state/);
  assert.deepEqual(deleted, []);
  reopen = false;
  closed = true;
  await main("cleanup");
  assert.deepEqual(deleted, [worker, `${cfBase}/hyperdrive/configs/${id}`]);
  deleted.length = 0;
  binding = null;
  await main("cleanup");
  assert.deepEqual(deleted, [`${cfBase}/hyperdrive/configs/${id}`]);
});
