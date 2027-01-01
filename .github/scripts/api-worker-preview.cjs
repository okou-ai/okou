#!/usr/bin/env node
// Run from the repository root with Node 24 and the installed toolchain.
// deploy: JOB_REF, API_ENV_FILE, NEON_API_KEY, NEON_PROJECT_ID,
// CLOUDFLARE_API_TOKEN, CLOUDFLARE_ACCOUNT_ID, GH_TOKEN, GITHUB_REPOSITORY.
// PR deploys pin EXPECTED_PR_HEAD_SHA. Merge groups pin PREVIEW_MERGE_REF
// and GITHUB_SHA because a queue commit differs from the PR's branch head.
// Google operations require GCP_MTLS_CERTIFICATE_ID, GCP_MTLS_CERTIFICATE_CHAIN
// (JSON, base64 DER leaf first), and GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER from the
// target's own certificate federation configuration. The shared API env file
// supplies GCP_LLM_PROJECT_ID and GCP_FCM_SERVICE_ACCOUNT_EMAIL.
// Worker logs and traces stay in Cloudflare Workers Observability.
// deploy reads the branch prepared by deploy-api; it never creates or migrates it.
// deploy-production uploads the Worker built before migrations and binds the
// pinned production Hyperdrive. It requires ENV=production,
// live Clerk keys and production Google certificate federation inputs. It publishes
// the private APNs and chat tail Workers before the API and its Cron Triggers.
// PR previews do not install recurring work.
// The preview Host Worker also needs Zone Read and Workers Routes Edit on
// vm7.io. Production routing stays separate.
// Validate the exact runtime before uploading its decoded record.
// list-previews reads only Cloudflare and emits PR numbers and config IDs.
// cleanup needs only JOB_REF, Cloudflare and GitHub credentials; PR refs only.
// Credentials stay in memory/environment or private temporary files, never argv.
// Only control-plane APIs are called: never the deployed Worker.
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { createRequire } = require("node:module");
const { stripVTControlCharacters } = require("node:util");
const childProcess = require("node:child_process");
const timers = require("node:timers/promises");
const {
  hostPreview,
  hostConfig,
  deployHost,
} = require("./host-worker-preview.cjs");

// Locally created errors carry only reviewed diagnostics; native failures do not.
class Error extends globalThis.Error {}

function required(name) {
  if (!process.env[name]) throw new Error(`Missing ${name}`);
  return process.env[name];
}

function identities(ref) {
  if (typeof ref !== "string" || !/^(pr-[1-9][0-9]{0,42}|staging)$/.test(ref)) {
    throw new Error("Invalid Worker preview job reference");
  }
  return {
    worker: `okou-api-preview-${ref}`,
    origin: `https://${ref}-api.omby.ai`,
    branch: `preview/${ref}`,
  };
}

// Keep the published origin and Worker name bound to one validated job reference.
function previewOrigin(ref) {
  return identities(ref).origin;
}

function workerObservability(base, ref) {
  const shared =
    ref === "production"
      ? base
      : { ...base, traces: { ...base.traces, head_sampling_rate: 1 } };
  // Staging shares the preview deployment path. Keep it and private tails out of Issues.
  return {
    api:
      ref === "production" || ref.startsWith("pr-")
        ? { ...shared, issues: { enabled: true } }
        : shared,
    tail: {
      ...shared,
      logs: { ...shared.logs, invocation_logs: false },
    },
  };
}

// The shared resolver writes literal key=value records, including multiline PEMs.
function parseEnvironment(text) {
  const values = {};
  let key;
  for (const line of text.replace(/\n$/, "").split("\n")) {
    const inPem =
      key &&
      values[key].includes("-----BEGIN ") &&
      !values[key].includes("-----END ");
    const match = inPem ? null : /^([A-Za-z_][A-Za-z0-9_]*)=(.*)$/.exec(line);
    if (match) {
      key = match[1];
      if (Object.hasOwn(values, key))
        throw new Error("Duplicate runtime environment key");
      values[key] = match[2];
    } else if (key) {
      values[key] += `\n${line}`;
    } else {
      throw new Error("Malformed runtime environment file");
    }
  }
  return values;
}

// Cloudflare limits each secret value to 5 KiB. Stay below that limit in UTF-8,
// not JS character count, while preserving Unicode code points across chunks.
function packSecrets(runtime) {
  const json = JSON.stringify(runtime);
  // Always publish a count, even for one part: Wrangler retains old secrets,
  // so shrinking a configuration must not leave an old count authoritative.
  const parts = [];
  let part = "";
  let bytes = 0;
  for (const character of json) {
    const size = Buffer.byteLength(character);
    if (bytes + size > 4096) {
      parts.push(part);
      part = "";
      bytes = 0;
    }
    part += character;
    bytes += size;
  }
  if (part) parts.push(part);
  // Reserve Hyperdrive, the part count, four R2 buckets, optional mTLS and
  // the private APNS service binding in production.
  const partLimit =
    122 -
    Number(Boolean(runtime.GCP_MTLS_CERTIFICATE_CHAIN)) -
    Number(runtime.ENV === "production");
  if (parts.length > partLimit)
    throw new Error("Runtime configuration exceeds the Worker binding budget");
  return {
    API_ENV_JSON_PARTS: String(parts.length),
    ...Object.fromEntries(
      parts.map((value, index) => [`API_ENV_JSON_${index}`, value]),
    ),
  };
}

// Bind only the four read/write stores owned by this environment. Keep
// read-only clients on their narrower credentials.
function storageBindings(runtime, account) {
  if (runtime.R2_ACCOUNT_ID !== account || runtime.S3_ENDPOINT) return [];
  const stores = [
    ["USER_STORAGES_BUCKET", runtime.R2_USER_STORAGES_BUCKET_NAME],
    ["PUBLIC_ARTIFACTS_BUCKET", runtime.R2_USER_ARTIFACTS_BUCKET_NAME],
    ["PRIVATE_ARTIFACTS_BUCKET", runtime.R2_PRIVATE_ARTIFACTS_BUCKET_NAME],
    ["HOSTED_SITES_BUCKET", runtime.R2_HOSTED_SITES_BUCKET_NAME],
  ];
  return stores
    .filter(([, name]) => name)
    .map(([binding, bucket_name]) => ({ binding, bucket_name }));
}

function googleCertificateBinding(runtime) {
  const certificateId = process.env.GCP_MTLS_CERTIFICATE_ID;
  const certificateChain = process.env.GCP_MTLS_CERTIFICATE_CHAIN;
  const provider = process.env.GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER;
  const configured = [
    certificateId,
    certificateChain,
    provider,
    runtime.GCP_LLM_PROJECT_ID,
    runtime.GCP_FCM_SERVICE_ACCOUNT_EMAIL,
  ].some(Boolean);
  if (!configured) return [];
  if (
    !certificateId ||
    !/^(?:[a-f0-9]{32}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})$/.test(
      certificateId,
    ) ||
    !certificateChain ||
    !provider ||
    !/^projects\/\d+\/locations\/global\/workloadIdentityPools\/[a-z0-9-]+\/providers\/[a-z0-9-]+$/.test(
      provider,
    ) ||
    !runtime.GCP_LLM_PROJECT_ID ||
    !runtime.GCP_FCM_SERVICE_ACCOUNT_EMAIL
  )
    throw new Error(
      "Google operations require complete GCP mTLS configuration for this Worker target",
    );
  let chain;
  try {
    chain = JSON.parse(certificateChain);
  } catch {
    throw new Error("Invalid GCP_MTLS_CERTIFICATE_CHAIN");
  }
  if (
    !Array.isArray(chain) ||
    chain.length < 1 ||
    chain.length > 5 ||
    chain.some(
      (certificate) =>
        typeof certificate !== "string" ||
        !/^[A-Za-z0-9+/]+={0,2}$/.test(certificate),
    )
  )
    throw new Error("Invalid GCP_MTLS_CERTIFICATE_CHAIN");
  runtime.GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER = provider;
  runtime.GCP_MTLS_CERTIFICATE_CHAIN = JSON.stringify(chain);
  return [{ binding: "GCP_MTLS", certificate_id: certificateId }];
}

async function request(base, token, method, route, body, allowMissing = false) {
  // Routes are internally constructed resource paths. Exclude query strings,
  // bodies, headers and provider messages while preserving the failed operation.
  const operation = `${new URL(base).hostname} ${method} ${route.split(/[?#]/u)[0]}`;
  let response;
  try {
    response = await fetch(`${base}${route}`, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      signal: AbortSignal.timeout(60000),
    });
  } catch {
    // Native fetch errors and provider responses may contain request credentials.
    throw new Error(
      `Control-plane ${operation} failed; outcome may be uncertain, not retried`,
    );
  }
  if (allowMissing && response.status === 404) return null;
  if (!response.ok)
    throw new Error(
      `Control-plane ${operation} failed (HTTP ${response.status})`,
    );
  try {
    return await response.json();
  } catch {
    throw new Error("Invalid control-plane response");
  }
}

// Emit only fixed classifications and bounded numeric metadata. Raw diagnostics
// can include database URLs, SQL, runtime secrets, or provider response bodies.
function commandDiagnostics(result) {
  const output = `${result.stdout ?? ""}\n${result.stderr ?? ""}`;
  const details = new Set();
  for (const match of output.matchAll(/\[code:\s*(\d{1,8})\]/g)) {
    details.add(`Cloudflare code ${match[1]}`);
    if (details.size === 3) break;
  }
  const exception = output.match(
    /\bUncaught (TypeError|ReferenceError|SyntaxError|RangeError|Error)\b/,
  );
  if (exception) details.add(`startup ${exception[1]}`);
  for (const match of output.matchAll(/\bworker\.js:(\d{1,8}):(\d{1,8})\b/g)) {
    details.add(`worker.js:${match[1]}:${match[2]}`);
    if (details.size >= 8) break;
  }
  if (output.includes("exceeded the size limit"))
    details.add("Worker size limit exceeded");
  if (
    output.includes("startup time limit") ||
    output.includes("Script startup exceeded CPU time limit")
  )
    details.add("Worker startup time limit exceeded");
  return [...details].join("; ");
}

function command(label, args, env, cwd) {
  console.log(label);
  const result = childProcess.spawnSync("pnpm", args, {
    cwd,
    env: { ...process.env, ...env },
    stdio: ["ignore", "pipe", "pipe"],
    timeout: 600000,
    maxBuffer: 16 * 1024 * 1024,
  });
  // Migration/Wrangler diagnostics can echo URLs, SQL parameters or secret files.
  // Do not print raw subprocess diagnostics, including on failure.
  if (result.error || result.status !== 0) {
    const diagnostics = commandDiagnostics(result);
    throw new Error(
      `${label} failed${diagnostics ? ` (${diagnostics})` : ""} (output withheld to protect credentials)`,
    );
  }
  // Wrangler reports Cloudflare's measurement after upload. Only allow the
  // numeric field through, and tolerate versions that omit this line.
  if (args.includes("wrangler")) {
    const stdout = stripVTControlCharacters(String(result.stdout ?? ""));
    return /^[ \t]*Worker Startup Time:[ \t]+(\d{1,6}(?:\.\d{1,6})?)[ \t]+ms[ \t]*$/m.exec(
      stdout,
    )?.[1];
  }
}

// Retry only the Wrangler upload, using the same build and private files.
async function deployWorker(upload, beforeRetry) {
  const maxRetries = 3;
  for (let retry = 0; ; retry++) {
    try {
      return upload();
    } catch (error) {
      if (!(error instanceof Error) || retry === maxRetries) throw error;
      console.warn(
        `::warning::${error.message}. Retry ${retry + 1}/${maxRetries}`,
      );
      await timers.setTimeout(2000);
      await beforeRetry();
    }
  }
}

// The workflow validated the shared file, but Workers override some of its
// values. Validate the exact runtime uploaded here so the API's published
// decoded record matches it; the API owns that schema and record.
function validateRuntime(runtime, root) {
  const values = { ...runtime };
  delete values.API_VALIDATED_ENV;
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "api-worker-env-"));
  try {
    const file = path.join(temporary, "runtime.env");
    fs.writeFileSync(
      file,
      Object.entries(values)
        .map(([key, value]) => `${key}=${value}\n`)
        .join(""),
      { mode: 0o600 },
    );
    command(
      "Validate API Worker environment",
      ["--dir", "turbo/apps/api", "env:validate", file],
      {},
      root,
    );
    const validated = parseEnvironment(fs.readFileSync(file, "utf8"));
    // Only Node and the migration job need a database URL. Hyperdrive owns
    // both credentials and connections for the Worker.
    const decoded = JSON.parse(validated.API_VALIDATED_ENV);
    delete decoded.DATABASE_URL;
    delete values.DATABASE_URL;
    // Keep raw values for optionalEnv. Only defaults and transformed values
    // need a second representation for the typed env() accessor.
    for (const [key, value] of Object.entries(values)) {
      if (value.trimEnd() === "") delete values[key];
      else if (decoded[key] === value) delete decoded[key];
    }
    return { ...values, API_VALIDATED_ENV: JSON.stringify(decoded) };
  } finally {
    fs.rmSync(temporary, { recursive: true, force: true });
  }
}

// The existing API release/preview lane owns branch creation and migrations.
// Workers uses a direct connection to that exact existing branch, never a second
// compute/branch or a hostname derived by rewriting the pooled database URL.
async function sharedDatabase(neon, branchName) {
  const branches = (
    await neon(
      "GET",
      `/branches?search=${encodeURIComponent(branchName)}&limit=100`,
    )
  ).branches;
  if (!Array.isArray(branches) || branches.length >= 100)
    throw new Error("Incomplete Neon branch inventory");
  const matches = branches.filter((branch) => branch.name === branchName);
  if (matches.length !== 1 || !/^br-[a-z0-9-]+$/.test(matches[0].id))
    throw new Error("Expected one existing shared API database branch");
  const branch = (await neon("GET", `/branches/${matches[0].id}`)).branch;
  if (
    branch?.id !== matches[0].id ||
    branch.name !== branchName ||
    branch.current_state !== "ready"
  )
    throw new Error("Shared API database branch is not ready");
  const connection = await neon(
    "GET",
    `/connection_uri?branch_id=${encodeURIComponent(branch.id)}&database_name=neondb&role_name=neondb_owner&pooled=false`,
  );
  let database;
  try {
    database = new URL(connection.uri);
  } catch {
    throw new Error("Invalid Neon connection URI");
  }
  if (
    !["postgres:", "postgresql:"].includes(database.protocol) ||
    !database.hostname.endsWith(".neon.tech") ||
    database.hostname.includes("-pooler.") ||
    !database.username ||
    !database.password
  )
    throw new Error("Expected a direct Neon database endpoint");
  database.searchParams.set("sslmode", "verify-full");
  console.log(
    `Reuse prepared API database branch ${branchName} (${branch.id})`,
  );
  return database;
}

function cloudflare(account) {
  if (!/^[a-f0-9]{32}$/.test(account))
    throw new Error("Invalid Cloudflare account identity");
  const cfToken = required("CLOUDFLARE_API_TOKEN");
  return async (method, route, body, missing = false) => {
    const response = await request(
      `https://api.cloudflare.com/client/v4/accounts/${account}`,
      cfToken,
      method,
      route,
      body,
      missing,
    );
    if (response === null) return null;
    if (response.success !== true)
      throw new Error("Cloudflare control-plane operation rejected");
    return response.result;
  };
}

async function listHyperdrives(cf) {
  const hyperdrives = [];
  for (let page = 1; ; page++) {
    const pageConfigs = await cf(
      "GET",
      `/hyperdrive/configs?per_page=100&page=${page}`,
    );
    if (!Array.isArray(pageConfigs))
      throw new Error("Invalid Hyperdrive inventory");
    hyperdrives.push(...pageConfigs);
    if (pageConfigs.length < 100) break;
  }
  return hyperdrives;
}

async function listPreviews(cf) {
  const previews = {};
  for (const { name, id } of await listHyperdrives(cf)) {
    const match = /^okou-api-preview-pr-([1-9][0-9]*)$/.exec(name);
    if (!match) continue;
    const number = match[1];
    if (Object.hasOwn(previews, number) || !/^[a-f0-9]{32}$/.test(id))
      throw new Error("Invalid or ambiguous preview Hyperdrive");
    previews[number] = id;
  }
  return previews;
}

async function previewDatabase(cf, names, existing, assertCurrentPreview) {
  const project = required("NEON_PROJECT_ID");
  if (!/^[a-z0-9-]+$/.test(project))
    throw new Error("Invalid Neon project identity");
  const neonToken = required("NEON_API_KEY");
  const neon = (method, route) => {
    if (method !== "GET")
      throw new Error("Worker deployment may only read shared Neon resources");
    return request(
      `https://console.neon.tech/api/v2/projects/${project}`,
      neonToken,
      method,
      route,
    );
  };
  const database = await sharedDatabase(neon, names.branch);
  const origin = {
    scheme: "postgres",
    host: database.hostname,
    port: Number(database.port || 5432),
    database: decodeURIComponent(database.pathname.slice(1)),
    user: decodeURIComponent(database.username),
    password: decodeURIComponent(database.password),
  };
  const body = { name: names.worker, origin, caching: { disabled: true } };
  await assertCurrentPreview();
  const hyperdrive = existing
    ? await cf("PUT", `/hyperdrive/configs/${existing.id}`, body)
    : await cf("POST", "/hyperdrive/configs", body);
  if (
    !/^[a-f0-9]{32}$/.test(hyperdrive?.id) ||
    hyperdrive.name !== names.worker ||
    hyperdrive.caching?.disabled !== true
  )
    throw new Error("Hyperdrive reconciliation was not confirmed");

  return hyperdrive.id;
}

// Only this binding can construct the Apple URL. Automatic fetch spans would
// otherwise export the device token in url.path even with query redaction.
async function deployApnsTransport(cf, root) {
  const config = path.join(root, "turbo/apps/api/wrangler.apns.json");
  const transport = require(config);
  const { name } = transport;
  if (
    name !== "okou-apns-transport-v1" ||
    transport.main !== "dist-worker/apns-worker.js" ||
    transport.workers_dev !== false ||
    transport.preview_urls !== false ||
    transport.routes?.length !== 0 ||
    transport.observability?.enabled !== false ||
    transport.observability?.traces?.enabled !== false ||
    transport.observability?.logs?.enabled !== false
  ) {
    throw new Error("Invalid private APNs Worker configuration");
  }
  command(
    "Deploy private APNs transport",
    [
      "--dir",
      "turbo/apps/app-worker",
      "exec",
      "wrangler",
      "deploy",
      "--config",
      config,
    ],
    { WRANGLER_SEND_METRICS: "false", CI: "true" },
    root,
  );
  const pathPrefix = `/workers/scripts/${name}`;
  const [origin, settings] = await Promise.all([
    cf("GET", `${pathPrefix}/subdomain`),
    cf("GET", `${pathPrefix}/settings`),
  ]);
  const telemetry = settings.observability;
  if (
    origin.enabled !== false ||
    origin.previews_enabled !== false ||
    settings.bindings?.length !== 0 ||
    telemetry?.enabled ||
    telemetry?.traces?.enabled ||
    telemetry?.logs?.enabled ||
    settings.logpush ||
    settings.tail_consumers?.length
  ) {
    throw new Error("APNs transport must be private and untraced");
  }
  return { binding: "APNS", service: name };
}

async function main(mode) {
  if (mode === "list-previews")
    return listPreviews(cloudflare(required("CLOUDFLARE_ACCOUNT_ID")));
  if (!["deploy", "deploy-production", "cleanup"].includes(mode))
    throw new Error(
      "Usage: api-worker-preview.cjs deploy|deploy-production|cleanup|list-previews",
    );
  const production = mode === "deploy-production";
  const ref = production ? "production" : required("JOB_REF");
  const names = production
    ? { worker: "okou-api-production" }
    : identities(ref);
  const tailName = `${names.worker}-chat-tail`;
  if (mode === "cleanup" && ref === "staging")
    throw new Error("Cleanup requires a PR reference");
  const account = required("CLOUDFLARE_ACCOUNT_ID");
  const cf = cloudflare(account);
  // Turbo may cancel a superseded preview run. Reconcile exact resource names
  // on the next run, reject stale PR revisions and never replay uncertain writes.
  // Cleanup executes trusted default-branch code and never owns the shared DB.
  const assertCurrentPreview = async () => {
    if (!ref.startsWith("pr-")) return;
    const repository = required("GITHUB_REPOSITORY");
    if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repository))
      throw new Error("Invalid repository identity");
    const pr = await request(
      "https://api.github.com",
      required("GH_TOKEN"),
      "GET",
      `/repos/${repository}/pulls/${ref.slice(3)}`,
    );
    if (pr.state !== (mode === "cleanup" ? "closed" : "open"))
      throw new Error("PR state does not authorize Worker preview operation");
    if (mode !== "cleanup" && pr.head?.repo?.full_name !== repository)
      throw new Error("Fork PR cannot deploy a Worker preview");
    if (mode === "cleanup") {
      if (
        process.env.EXPECTED_CLOSED_AT &&
        pr.closed_at !== process.env.EXPECTED_CLOSED_AT
      )
        throw new Error("PR closure changed during cleanup");
      return;
    }
    if (process.env.PREVIEW_MERGE_REF) {
      const branch = process.env.PREVIEW_MERGE_REF.replace(
        /^refs\/heads\//u,
        "",
      );
      const prefix = `gh-readonly-queue/main/${ref}-`;
      if (
        !branch.startsWith(prefix) ||
        !/^[a-f0-9]{40}$/.test(branch.slice(prefix.length))
      )
        throw new Error("Invalid merge queue preview reference");
      const queue = await request(
        "https://api.github.com",
        required("GH_TOKEN"),
        "GET",
        `/repos/${repository}/git/ref/heads/${branch}`,
      );
      if (queue.object?.sha !== required("GITHUB_SHA"))
        throw new Error(
          "Superseded queue revision cannot deploy a Worker preview",
        );
    } else if (pr.head?.sha !== required("EXPECTED_PR_HEAD_SHA")) {
      throw new Error("Superseded PR revision cannot deploy a Worker preview");
    }
  };
  await assertCurrentPreview();
  const hyperdrives = production ? [] : await listHyperdrives(cf);
  const configs = hyperdrives.filter((config) => config.name === names.worker);
  if (configs.length > 1) throw new Error("Ambiguous Hyperdrive identity");
  const hyperdrive = configs[0];
  if (hyperdrive && !/^[a-f0-9]{32}$/.test(hyperdrive.id))
    throw new Error("Invalid Hyperdrive ID");

  if (mode === "cleanup") {
    // A scheduled sweep may have waited for a deployment or close job.
    // Never apply its decision to a replacement preview.
    const workers = [names.worker, tailName];
    const present = [];
    if (process.env.EXPECTED_HYPERDRIVE_ID) {
      if (!hyperdrive) return;
      if (hyperdrive.id !== process.env.EXPECTED_HYPERDRIVE_ID)
        throw new Error("Preview Hyperdrive changed during cleanup");
      for (const worker of workers) {
        const settings = await cf(
          "GET",
          `/workers/scripts/${worker}/settings`,
          undefined,
          true,
        );
        if (!settings) continue;
        const links = settings.bindings.filter(
          (binding) => binding.type === "hyperdrive",
        );
        if (links.length !== 1 || links[0].id !== hyperdrive.id)
          throw new Error("Worker does not bind the selected Hyperdrive");
        present.push(worker);
      }
      await assertCurrentPreview();
    } else {
      present.push(...workers);
    }
    // Host Workers have no Hyperdrive. Only retire a preview that identifies
    // this exact PR and authority, including when a previous upload failed.
    const host = hostPreview(ref);
    const hostPath = `/workers/scripts/${host.name}`;
    const settings = await cf("GET", `${hostPath}/settings`, undefined, true);
    if (settings) {
      const vars = Object.fromEntries(
        settings.bindings
          .filter((item) => item.type === "plain_text")
          .map((item) => [item.name, item.text]),
      );
      if (
        vars.OKOU_PREVIEW_JOB_REF !== ref ||
        // Previously deployed Host Workers retain the direct API origin.
        (vars.HOSTED_SITE_API_ORIGIN !== names.origin &&
          vars.HOSTED_SITE_API_ORIGIN !==
            `https://${names.worker}.vm0.workers.dev`)
      )
        throw new Error("Host Worker does not belong to this preview");
      await assertCurrentPreview();
      await cf("DELETE", hostPath, undefined, true);
    }
    // Drop the producer first so there is no live reference to its consumer.
    for (const worker of present)
      await cf("DELETE", `/workers/scripts/${worker}`, undefined, true);
    // Shared Neon branch cleanup belongs exclusively to the existing DB owner.
    if (hyperdrive) await cf("DELETE", `/hyperdrive/configs/${hyperdrive.id}`);
    console.log(`Removed Worker preview resources for ${ref}`);
    return;
  }

  fs.chmodSync(required("API_ENV_FILE"), 0o600);
  const runtime = parseEnvironment(
    fs.readFileSync(required("API_ENV_FILE"), "utf8"),
  );
  // Keep Node-only telemetry settings and build credentials out of the Worker.
  delete runtime.SENTRY_AUTH_TOKEN;
  delete runtime.SENTRY_DSN;
  delete runtime.SENTRY_DSN_API;
  delete runtime.SENTRY_DSN_WEB;
  delete runtime.SENTRY_PROJECT;
  delete runtime.SENTRY_ORG;
  if (production) delete runtime.VERCEL_AUTOMATION_BYPASS_SECRET;
  if (runtime.ENV !== (production ? "production" : "preview"))
    throw new Error(
      `Expected ${production ? "production" : "preview"} runtime configuration`,
    );
  if (
    production &&
    (!runtime.CLERK_SECRET_KEY?.startsWith("sk_live_") ||
      !runtime.CLERK_PUBLISHABLE_KEY?.startsWith("pk_live_"))
  )
    throw new Error("Production Worker requires live Clerk keys");
  // The suffix selects the Axiom datasets the API still reads and writes.
  const suffix = production ? "prod" : "dev";
  if (runtime.AXIOM_DATASET_SUFFIX !== suffix)
    throw new Error(`Worker requires an Axiom ${suffix} configuration`);
  const googleCertificates = googleCertificateBinding(runtime);
  if (production && googleCertificates.length !== 1)
    throw new Error("Production Worker requires Google certificate federation");
  const url = production ? "https://api.okou.ai" : names.origin;
  if (!production && runtime.APP_URL !== `https://${ref}-app.omby.ai`)
    throw new Error("App and API preview job references must match");
  if (runtime.OKOU_API_BACKEND_URL !== url)
    throw new Error("API runtime and Worker origin must match");
  if (
    !production &&
    (await cf("GET", "/workers/subdomain"))?.subdomain !== "vm0"
  )
    throw new Error("Invalid Workers subdomain");
  if (!/^[a-f0-9]{40}$/.test(runtime.GIT_COMMIT_SHA))
    throw new Error("Invalid Worker source revision");
  const root = process.cwd();
  const requireWorker = createRequire(
    path.join(root, "turbo/apps/app-worker/package.json"),
  );
  // Wrangler has no supported config-file `extends`. Use its pinned JSONC parser
  // and write beside the source config to preserve all relative build paths.
  const { experimental_readRawConfig } = requireWorker("wrangler");
  const configPath = path.join(root, "turbo/apps/api/wrangler.jsonc");
  const { rawConfig } = experimental_readRawConfig({ config: configPath });
  if (
    rawConfig.main !== "dist-worker/worker.js" ||
    rawConfig.no_bundle !== true
  )
    throw new Error("Unexpected API Worker entrypoint");
  const { env: targets, ...base } = rawConfig;
  const target = production
    ? targets.production
    : { name: names.worker, workers_dev: true };
  if (production) {
    const id = target.hyperdrive[0].id;
    if (
      target.name !== names.worker ||
      base.workers_dev !== false ||
      base.preview_urls !== false ||
      !/^[a-f0-9]{32}$/.test(id)
    )
      throw new Error("Invalid production Worker configuration");
    const current = await cf("GET", `/hyperdrive/configs/${id}`);
    if (
      current.id !== id ||
      current.name !== names.worker ||
      current.caching?.disabled !== true
    )
      throw new Error(
        "Expected the production Hyperdrive with caching disabled",
      );
  }
  const host = production
    ? null
    : hostConfig(
        ref,
        runtime,
        experimental_readRawConfig({
          config: path.join(root, "turbo/apps/host-worker/wrangler.jsonc"),
        }).rawConfig,
        account,
        url,
      );
  const validated = validateRuntime(runtime, root);
  if (!production) {
    command("Build API Worker", ["--dir", "turbo/apps/api", "build"], {}, root);
    target.hyperdrive = [
      {
        binding: "HYPERDRIVE",
        id: await previewDatabase(cf, names, hyperdrive, assertCurrentPreview),
      },
    ];
  }

  const schedules = require("../../turbo/apps/api/cron-schedules.json");
  const crons = production ? [...new Set(Object.values(schedules))] : [];
  const observability = workerObservability(base.observability, ref);
  const generated = {
    ...base,
    ...target,
    observability: observability.api,
    account_id: account,
    routes: [],
    triggers: { crons },
    mtls_certificates: googleCertificates,
    r2_buckets: storageBindings(runtime, account),
    durable_objects: {
      bindings: [{ name: "VOICE_UPLOADS", class_name: "VoiceUpload" }],
    },
    migrations: [
      { tag: "voice-v1", new_sqlite_classes: ["VoiceUpload"] },
      { tag: "agent-catalog-v1", new_sqlite_classes: ["AgentCatalogRelay"] },
      { tag: "agent-catalog-v2", deleted_classes: ["AgentCatalogRelay"] },
    ],
  };
  const packed = packSecrets(validated);
  console.log(
    `Worker configuration: ${Object.keys(validated).length - 1} raw keys, ${packed.API_ENV_JSON_PARTS} active parts`,
  );
  if (production) {
    generated.services = [await deployApnsTransport(cf, root)];
  }

  // Both deployments use the same immutable bundle and secret inventory. The
  // private consumer needs the same push transports, but no public URL,
  // schedules or tail of its own.
  const consumer = {
    ...base,
    name: tailName,
    account_id: account,
    workers_dev: false,
    preview_urls: false,
    routes: [],
    triggers: { crons: [] },
    hyperdrive: target.hyperdrive,
    placement: target.placement,
    r2_buckets: generated.r2_buckets,
    media: { binding: "MEDIA" },
    services: generated.services,
    mtls_certificates: googleCertificates,
    vars: { CHAT_LAUNCH_PRODUCER: names.worker },
    observability: observability.tail,
  };
  const deployment = {
    cf,
    configPath,
    root,
    packed,
    production,
    sha: runtime.GIT_COMMIT_SHA,
    assertCurrentPreview,
  };
  if (host) {
    await assertCurrentPreview();
    deployHost(host, runtime.VERCEL_AUTOMATION_BYPASS_SECRET, root, command);
    await verifyPrivateOrigin(host.name);
  }
  await deployBundle(consumer, deployment);
  await verifyPrivateOrigin(tailName);
  const startupMs = await deployBundle(
    {
      ...generated,
      vars: { CHAT_LAUNCH_CONSUMER: tailName },
      tail_consumers: [{ service: tailName }],
    },
    deployment,
  );
  if (production) {
    await verifyPrivateOrigin(names.worker);
    const current = await cf(
      "GET",
      `/workers/scripts/${names.worker}/schedules`,
    );
    if (
      !Array.isArray(current?.schedules) ||
      current.schedules.length !== crons.length ||
      !crons.every((cron) =>
        current.schedules.some((item) => item.cron === cron),
      )
    ) {
      throw new Error(
        "Cloudflare did not confirm the production Cron Triggers",
      );
    }
  }
  console.log(
    `Deployed ${names.worker}; no Worker HTTP/health/E2E requests were made`,
  );
  console.log(`API Worker ${production ? "production" : "preview"}: ${url}`);
  console.log(`API Worker source revision: ${runtime.GIT_COMMIT_SHA}`);
  const timing = startupMs
    ? `Cloudflare Worker startup_time_ms=${startupMs}`
    : "";
  if (timing) console.log(timing);
  if (process.env.GITHUB_OUTPUT)
    fs.appendFileSync(
      process.env.GITHUB_OUTPUT,
      `worker-url=${url}\nsource-sha=${runtime.GIT_COMMIT_SHA}\n`,
    );
  if (process.env.GITHUB_STEP_SUMMARY)
    fs.appendFileSync(
      process.env.GITHUB_STEP_SUMMARY,
      `API Worker ${production ? "production" : "preview"}: ${url}\n\nSource: \`${runtime.GIT_COMMIT_SHA}\`\n` +
        (timing ? `\n${timing}\n` : ""),
    );

  async function verifyPrivateOrigin(name) {
    const subdomain = await cf("GET", `/workers/scripts/${name}/subdomain`);
    if (subdomain.enabled !== false || subdomain.previews_enabled !== false)
      throw new Error("Private workers.dev and preview URLs must be disabled");
  }
}

async function deployBundle(
  config,
  { cf, configPath, root, packed, production, sha, assertCurrentPreview },
) {
  const tail = Boolean(config.vars.CHAT_LAUNCH_PRODUCER);
  const secrets = { ...packed };
  // Wrangler retains omitted secrets on deploy. Overwrite surplus parts in
  // the same upload so even unused bindings cannot expose earlier credentials.
  const previous = await cf(
    "GET",
    `/workers/scripts/${config.name}/settings`,
    undefined,
    !production || tail,
  );
  if (previous !== null && !Array.isArray(previous.bindings))
    throw new Error("Invalid Worker binding inventory");
  for (const { name, type } of previous?.bindings ?? []) {
    if (
      type === "secret_text" &&
      /^API_ENV_JSON_\d+$/.test(name) &&
      !Object.hasOwn(secrets, name)
    ) {
      secrets[name] = "{}";
    }
  }
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "api-worker-"));
  const generatedPath = path.join(
    path.dirname(configPath),
    `.${path.basename(temporary)}.json`,
  );
  try {
    fs.writeFileSync(generatedPath, JSON.stringify(config), {
      mode: 0o600,
      flag: "wx",
    });
    const secretPath = path.join(temporary, "secrets.json");
    fs.writeFileSync(secretPath, JSON.stringify(secrets), {
      mode: 0o600,
    });
    const upload = () =>
      command(
        `Deploy API Worker ${production ? "production" : "preview"}${tail ? " chat tail" : ""}`,
        [
          "--dir",
          "turbo/apps/app-worker",
          "exec",
          "wrangler",
          "deploy",
          // Rollbacks select immutable history by the full release source SHA.
          ...(production ? ["--tag", sha] : []),
          "--config",
          generatedPath,
          "--secrets-file",
          secretPath,
        ],
        {
          WRANGLER_SEND_METRICS: "false",
          CI: "true",
        },
        root,
      );
    await assertCurrentPreview();
    return await deployWorker(upload, async () => {
      if (!production) return assertCurrentPreview();
      // A failed Wrangler invocation can still create a version. Duplicate
      // SHA tags would make the release ambiguous for rollback.
      const versions = await cf(
        "GET",
        `/workers/scripts/${config.name}/versions?deployable=true`,
      );
      if (!Array.isArray(versions?.items))
        throw new Error("Cannot verify production Worker version history");
      if (
        versions.items.some(
          (version) => version.annotations?.["workers/tag"] === sha,
        )
      )
        throw new Error(
          "Production Worker release tag already exists after failed upload; inspect before retrying",
        );
    });
  } finally {
    fs.rmSync(generatedPath, { force: true });
    fs.rmSync(temporary, { recursive: true, force: true });
  }
}

module.exports = {
  identities,
  previewOrigin,
  workerObservability,
  parseEnvironment,
  packSecrets,
  request,
  command,
  sharedDatabase,
  main,
};
if (require.main === module) {
  main(process.argv[2])
    .then((result) => {
      if (process.argv[2] === "list-previews")
        console.log(JSON.stringify(result));
    })
    .catch((error) => {
      // All errors intentionally created above are credential-free. Never print
      // native exception text, which may embed source/config/credential content.
      console.error(
        error instanceof Error
          ? error.message
          : "Worker operation failed; details withheld to protect credentials",
      );
      process.exitCode = 1;
    })
    .finally(() => {
      if (process.argv[2] !== "list-previews" && process.env.API_ENV_FILE)
        fs.rmSync(process.env.API_ENV_FILE, { force: true });
    });
}
