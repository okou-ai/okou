// Offline workflow contract checks; no credentials, network, or deploys.
const assert = require("node:assert/strict");
const { spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { test } = require("node:test");
const { runInNewContext } = require("node:vm");

const root = path.resolve(__dirname, "../..");
const read = (name) =>
  fs.readFileSync(path.join(root, ".github/workflows", name), "utf8");
const turbo = read("turbo.yml");
const cleanupWorkflow = read("cleanup.yml");

// Select YAML jobs, steps and fields by indentation, not comments.
function jobs(source) {
  return Object.fromEntries(
    [
      ...source.matchAll(
        /^  ([\w-]+):\n([\s\S]*?)(?=^  [\w-]+:|$(?![\s\S]))/gm,
      ),
    ].map(([, name, body]) => [name, body]),
  );
}
function steps(job) {
  return [
    ...job.matchAll(/^      - ([\s\S]*?)(?=^      - |$(?![\s\S]))/gm),
  ].map(([, body]) => `        ${body}`);
}
function field(source, key, indent = 4) {
  const lines = source.split("\n");
  const prefix = `${" ".repeat(indent)}${key}: `;
  const index = lines.findIndex((line) => line.startsWith(prefix));
  assert.ok(index >= 0, `Missing ${key}`);
  const value = lines[index].slice(prefix.length);
  if (!["|", ">-"].includes(value)) return value;
  const body = [];
  const bodyPrefix = " ".repeat(indent + 2);
  for (const line of lines.slice(index + 1)) {
    if (line.trim() !== "" && !line.startsWith(bodyPrefix)) break;
    body.push(line.slice(indent + 2));
  }
  return body.join("\n");
}
function dependencies(job) {
  const inline = job.match(/^    needs: \[([^\]]+)\]/m);
  if (inline) return inline[1].split(/,\s*/);
  return [
    ...(job.match(/^    needs:\n((?:      - [\w-]+\n)+)/m)?.[1] || "").matchAll(
      /- ([\w-]+)/g,
    ),
  ].map(([, name]) => name);
}
function evaluate(expression, context) {
  // GitHub permits hyphens in property names; JavaScript needs bracket access.
  return runInNewContext(
    expression.replace(/\.([\w]+(?:-[\w]+)+)/g, '["$1"]'),
    context,
  );
}
function render(source, data) {
  return source.replace(/\$\{\{([\s\S]*?)\}\}/g, (_, expression) =>
    String(evaluate(expression, data) ?? ""),
  );
}
const turboJobs = jobs(turbo);
const deploy = turboJobs["deploy-api"];
const deploySteps = steps(deploy);
const cleanupJobs = jobs(cleanupWorkflow);
const cleanup = cleanupJobs["cleanup-api-worker"];
const gate = turboJobs["ci-gate-turbo"];
const contractName = "Check Worker deployment contracts and secret handling";
const workerName =
  "Build and deploy API Worker using the shared preview database";
// Not every setup step has a name.
function stepNamed(name) {
  const matches = deploySteps.filter((step) =>
    step.startsWith(`        name: ${name}\n`),
  );
  assert.equal(matches.length, 1, name);
  return matches[0];
}
function context(event = "pull_request", sameRepo = true) {
  const needs = Object.fromEntries(
    dependencies(gate).map((name) => [
      name,
      { result: "success", outputs: {} },
    ]),
  );
  needs.prepare.outputs["job-ref"] = event === "push" ? "staging" : "pr-123";
  needs["settle-ci"] = { outputs: { ready: "true" } };
  return {
    needs,
    vars: {},
    steps: { "api-worker-checks": { outcome: "success" } },
    github: {
      event_name: event,
      ref: "refs/heads/main",
      repository: "okou-ai/okou",
      actor: "maintainer",
      event: {
        action: "closed",
        pull_request: {
          head: {
            repo: { full_name: sameRepo ? "okou-ai/okou" : "fork/okou" },
          },
        },
      },
    },
  };
}

test("API preview consumers receive the verified Worker deployment", () => {
  const names = [
    contractName,
    workerName,
    "Verify API Worker health and serving revision",
    "Post API preview URL",
  ];
  assert.match(
    deploy,
    /preview-url: \$\{\{ steps.api-worker-deploy.outputs.worker-url \}\}/,
  );
  assert.match(
    stepNamed("Post API preview URL"),
    /API preview: \$\{\{ steps.api-worker-deploy.outputs.worker-url \}\}/,
  );
  const indices = names.map((name) => deploySteps.indexOf(stepNamed(name)));
  assert.deepEqual(
    indices,
    [...indices].sort((a, b) => a - b),
  );
  for (const name of names.slice(0, 3)) {
    const owners = Object.entries(turboJobs).flatMap(([jobName, job]) =>
      steps(job)
        .filter((step) => step.startsWith(`        name: ${name}\n`))
        .map(() => jobName),
    );
    assert.deepEqual(owners, ["deploy-api"], name);
    assert.doesNotMatch(stepNamed(name), /^        (continue-on-error|if):/m);
  }
  assert.doesNotMatch(deploy, /^    continue-on-error: (?!false\s*$)/m);
  assert.match(
    stepNamed(contractName),
    /node --test .*api-worker-workflow\.test\.cjs .*api-worker-preview\.test\.cjs/,
  );
  assert.match(
    stepNamed(contractName),
    /pnpm --dir turbo\/apps\/api test:worker-build/,
  );
  const executionOwners = Object.entries(turboJobs).flatMap(([name, job]) =>
    steps(job)
      .filter((step) =>
        step.includes("node .github/scripts/api-worker-preview.cjs deploy"),
      )
      .map(() => name),
  );
  assert.deepEqual(executionOwners, ["deploy-api"]);
});

test("preview health requires the correct origin and live revision before advertising it", () => {
  const sha = "a".repeat(40);
  const url = "https://okou-api-preview-pr-42.vm0.workers.dev";
  const verify = (overrides = {}) =>
    spawnSync(
      "bash",
      [
        "-c",
        `
      sleep() { :; }
      curl() {
        echo "probe" >&2
        read -r header
        [[ "$header" == "x-vercel-protection-bypass: fixture-only" ]] || return 1
        case "$*" in
          *"$API_PREVIEW_URL/health") echo '{"status":"ok"}' ;;
          *"$API_PREVIEW_URL/api/build-info") printf '{"commitSha":"%s"}' "$SERVED_SHA" ;;
          *) return 1 ;;
        esac
      }
      source .github/scripts/verify-api-worker-preview.sh
    `,
      ],
      {
        encoding: "utf8",
        cwd: root,
        env: {
          PATH: process.env.PATH,
          JOB_REF: "pr-42",
          API_PREVIEW_URL: url,
          WORKER_URL: url,
          GITHUB_SHA: sha,
          WORKER_SOURCE_SHA: sha,
          SERVED_SHA: sha,
          VERCEL_AUTOMATION_BYPASS_SECRET: "fixture-only",
          ...overrides,
        },
      },
    );

  const current = verify();
  assert.equal(current.status, 0, current.stderr);
  const stale = verify({ SERVED_SHA: "b".repeat(40) });
  assert.equal(stale.status, 1);
  assert.match(stale.stdout, /did not serve/);
  const other = url.replace("pr-42", "pr-43");
  const mismatched = verify({ WORKER_URL: other, API_PREVIEW_URL: other });
  assert.equal(mismatched.status, 1);
  assert.doesNotMatch(mismatched.stderr, /probe/);
});

test("production release requires a verified API Worker before reporting success", () => {
  const production = jobs(read("release-please.yml"))["promote-api-production"];
  const productionSteps = steps(production);
  const byId = (id) => {
    const matches = productionSteps.filter((step) =>
      step.includes(`        id: ${id}\n`),
    );
    assert.equal(matches.length, 1, id);
    return matches[0];
  };
  const worker = byId("api-worker-deploy");
  const verify = byId("api-worker-verify");
  const cronCheck = byId("check-vercel-crons");
  assert.ok(
    productionSteps.indexOf(byId("deploy")) <
      productionSteps.indexOf(cronCheck),
  );
  assert.ok(
    productionSteps.indexOf(cronCheck) < productionSteps.indexOf(worker),
  );
  const checkSchedules = (definitions) =>
    spawnSync(
      "bash",
      [
        "-c",
        `
      curl() {
        [[ "$*" != *"$VERCEL_TOKEN"* ]] || return 1
        read -r header || return 1
        [[ "$header" == "Authorization: Bearer $VERCEL_TOKEN" ]] || return 1
        printf '%s\n' "$PROJECT_RESPONSE"
      }
      ${field(cronCheck, "run", 8)}
    `,
      ],
      {
        env: {
          PATH: process.env.PATH,
          VERCEL_TOKEN: "fixture-vercel-secret",
          PROJECT: "api",
          TEAM: "team",
          PROJECT_RESPONSE: JSON.stringify({
            id: "api",
            accountId: "team",
            crons: { definitions },
          }),
        },
      },
    ).status;
  assert.equal(checkSchedules([]), 0);
  assert.equal(checkSchedules([{ path: "/api/cron/process-usage-events" }]), 1);
  const migrations = byId("production-migrations");
  assert.match(
    field(migrations, "run", 8),
    /^pnpm -F @okouai\/db db:migrate$/m,
  );
  assert.ok(
    productionSteps.indexOf(migrations) <
      productionSteps.indexOf(byId("deploy")),
  );
  // Official Runs routed by the promoted API require their managed key.
  const proactiveKey = byId("proactive-model-key");
  assert.match(
    field(proactiveKey, "run", 8),
    /^pnpm -F @okouai\/db db:sync-proactive-model-key$/m,
  );
  assert.equal(
    field(proactiveKey, "OPENROUTER_PROACTIVE_API_KEY", 10),
    "${{ secrets.OPENROUTER_PROACTIVE_API_KEY }}",
  );
  assert.ok(
    productionSteps.indexOf(migrations) < productionSteps.indexOf(proactiveKey),
  );
  assert.ok(
    productionSteps.indexOf(proactiveKey) <
      productionSteps.indexOf(byId("deploy")),
  );
  assert.equal(field(production, "environment"), "production");
  assert.match(
    production,
    /ref: \$\{\{ needs.release-please.outputs.release_target \}\}/,
  );
  assert.doesNotMatch(production, /^    continue-on-error: (?!false\s*$)/m);
  assert.doesNotMatch(byId("deploy"), /^        continue-on-error: true/m);
  for (const step of [byId("api-worker-checks"), cronCheck, worker, verify]) {
    assert.doesNotMatch(step, /^        (continue-on-error|if):/m);
  }
  assert.equal(
    field(worker, "API_ENV_FILE", 10),
    "${{ steps.api-production-env.outputs.file }}",
  );
  for (const name of [
    "CERTIFICATE_ID",
    "CERTIFICATE_CHAIN",
    "WORKLOAD_IDENTITY_PROVIDER",
  ]) {
    const data = {
      vars: {
        [`CF_API_GCP_MTLS_${name}_PRODUCTION`]: `production-${name}`,
        [`CF_API_GCP_MTLS_${name}_PREVIEW`]: `preview-${name}`,
        [`CF_API_GCP_MTLS_${name}_STAGING`]: `staging-${name}`,
      },
    };
    assert.equal(
      render(field(worker, `GCP_MTLS_${name}`, 10), data),
      `production-${name}`,
    );
  }

  const directory = fs.mkdtempSync(
    path.join(os.tmpdir(), "api-worker-release-"),
  );
  try {
    const sha = "4".repeat(40);
    const url = "https://okou-api-production.example.workers.dev";
    // The external HTTP boundary returns a healthy Worker at the uploaded SHA.
    fs.writeFileSync(
      path.join(directory, "curl"),
      `#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "\${!#}" >> "$REQUESTS_FILE"
case "\${!#}" in
  "$WORKER_URL/health") printf '%s\\n' '{"status":"ok"}' ;;
  "$WORKER_URL/api/build-info") printf '{"commitSha":"%s"}\\n' "$FIXTURE_SHA" ;;
  *) exit 1 ;;
esac
`,
      { mode: 0o700 },
    );
    const data = {
      steps: {
        "api-worker-deploy": {
          outputs: { "worker-url": url, "source-sha": sha },
        },
      },
    };
    const requests = path.join(directory, "requests");
    const summary = path.join(directory, "summary");
    const probe = (servedSha) =>
      spawnSync("bash", ["-eu", "-c", field(verify, "run", 8)], {
        encoding: "utf8",
        env: {
          ...process.env,
          PATH: `${directory}${path.delimiter}${process.env.PATH}`,
          WORKER_URL: render(field(verify, "WORKER_URL", 10), data),
          EXPECTED_SOURCE_SHA: render(
            field(verify, "EXPECTED_SOURCE_SHA", 10),
            data,
          ),
          FIXTURE_SHA: servedSha,
          REQUESTS_FILE: requests,
          GITHUB_STEP_SUMMARY: summary,
        },
      });
    const result = probe(sha);
    assert.equal(result.status, 0, result.stderr);
    assert.deepEqual(fs.readFileSync(requests, "utf8").trim().split("\n"), [
      `${url}/health`,
      `${url}/api/build-info`,
    ]);
    assert.ok(fs.readFileSync(summary, "utf8").includes(sha));
    assert.equal(probe("5".repeat(40)).status, 1);
  } finally {
    fs.rmSync(directory, { recursive: true, force: true });
  }
});

test("paired rollback keeps Vercel required and Worker failures non-blocking with visible results", () => {
  const rollbackJobs = jobs(read("rollback-production.yml"));
  const api = rollbackJobs["rollback-api"];
  const apiSteps = steps(api);
  const byId = (id) => {
    const matches = apiSteps.filter((step) =>
      step.includes(`        id: ${id}\n`),
    );
    assert.equal(matches.length, 1, id);
    return matches[0];
  };
  const promote = byId("promote");
  const worker = byId("api-worker-rollback");
  assert.ok(apiSteps.indexOf(worker) > apiSteps.indexOf(promote));
  assert.equal(field(worker, "continue-on-error", 8), "true");
  assert.doesNotMatch(api, /^    continue-on-error: true/m);
  assert.doesNotMatch(promote, /^        continue-on-error: true/m);
  assert.equal(
    field(rollbackJobs["verify-production-domains"], "needs"),
    "rollback-api",
  );
  for (const [outcome, expected] of [
    ["success", true],
    ["failure", false],
    ["skipped", false],
  ]) {
    assert.equal(
      evaluate(field(worker, "if", 8).replace(/^\$\{\{|\}\}$/g, ""), {
        cancelled: () => false,
        steps: { promote: { outcome } },
      }),
      expected,
    );
  }
  const slack = apiSteps.find((step) =>
    step.startsWith("        name: Notify Slack - Success\n"),
  );
  const payload = render(field(slack, "payload", 10), {
    vars: { SLACK_RELEASE_CHANNEL_ID: "release-channel" },
    needs: { "resolve-target": { outputs: { target_commit: "4".repeat(40) } } },
    steps: {
      "slack-start": { outputs: { ts: "123.456" } },
      "api-worker-rollback": {
        outcome: "failure",
        outputs: {
          status: "missing-version",
          detail: "Worker left unchanged.",
        },
      },
    },
    github: {
      server_url: "https://github.com",
      repository: "okou-ai/okou",
      run_id: "123",
    },
  });
  assert.match(payload, /✅ Vercel API rolled back/);
  assert.match(
    payload,
    /API Worker: ⚠️ missing-version — Worker left unchanged/,
  );

  const report = rollbackJobs["report-api-rollback"];
  assert.deepEqual(dependencies(report), [
    "resolve-target",
    "rollback-api",
    "verify-production-domains",
  ]);
  const reportStep = steps(report)[0];
  const directory = fs.mkdtempSync(
    path.join(os.tmpdir(), "paired-rollback-report-"),
  );
  try {
    // Observe the actual dashboard issue comment at the external CLI boundary.
    fs.writeFileSync(
      path.join(directory, "gh"),
      `#!/usr/bin/env bash
set -euo pipefail
[ "$1" = issue ] && [ "$2" = comment ] && [ "$3" = 42 ] && [ "$4" = --body-file ]
cp "$5" "$COMMENT_FILE"
`,
      { mode: 0o700 },
    );
    const summary = path.join(directory, "summary");
    const comment = path.join(directory, "comment");
    const result = spawnSync("bash", ["-c", field(reportStep, "run", 8)], {
      encoding: "utf8",
      env: {
        ...process.env,
        PATH: `${directory}${path.delimiter}${process.env.PATH}`,
        GITHUB_STEP_SUMMARY: summary,
        COMMENT_FILE: comment,
        ISSUE_NUMBER: "42",
        TARGET_COMMIT: "4".repeat(40),
        VERCEL_OUTCOME: "success",
        WORKER_STATUS: "failed",
        WORKER_DETAIL: "Worker build-info did not verify the target SHA.",
        WORKER_VERSION: "33333333-3333-3333-3333-333333333333",
        WORKER_DEPLOYMENT: "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        WORKER_OBSERVED_SHA: "5".repeat(40),
        DOMAINS_RESULT: "success",
        RUN_URL: "https://github.com/okou-ai/okou/actions/runs/123",
      },
    });
    assert.equal(result.status, 0, result.stderr);
    const body = fs.readFileSync(comment, "utf8");
    assert.equal(body, fs.readFileSync(summary, "utf8"));
    assert.match(body, /Canonical Vercel API \| success/);
    assert.match(body, /API Worker \(non-blocking\) \| failed/);
    assert.ok(body.includes("5".repeat(40)));
    assert.equal(
      body.trimEnd().split("\n").at(-1),
      "[Workflow logs](https://github.com/okou-ai/okou/actions/runs/123)",
    );
  } finally {
    fs.rmSync(directory, { recursive: true, force: true });
  }
});

test("the PR signing-secret step rejects a live key before invoking Stripe", () => {
  const script = field(
    stepNamed("Use Stripe CLI webhook secret for PR API preview"),
    "run",
    8,
  );
  const result = spawnSync(
    "bash",
    ["-c", ["bash() { exit 86; }", "stripe() { exit 86; }", script].join("\n")],
    {
      cwd: root,
      encoding: "utf8",
      env: {
        PATH: process.env.PATH,
        HOME: os.tmpdir(),
        STRIPE_SECRET_KEY: "sk_live_fixture",
      },
    },
  );
  assert.equal(result.status, 1, result.stderr);
  assert.match(result.stderr, /test-mode Stripe API key required/);
  assert.doesNotMatch(result.stderr + result.stdout, /sk_live_fixture/);
});

test("API deployments validate their final environment before migrating or deploying", () => {
  const command = 'pnpm --dir turbo/apps/api env:validate "$API_ENV_FILE"';
  const assertOrdered = (list, names) => {
    const indices = names.map((name) => {
      const matches = list.filter((step) =>
        step.startsWith(`        name: ${name}\n`),
      );
      assert.equal(matches.length, 1, name);
      return list.indexOf(matches[0]);
    });
    assert.deepEqual(
      indices,
      [...indices].sort((a, b) => a - b),
    );
  };

  const preview = stepNamed("Validate API runtime environment");
  assert.equal(field(preview, "run", 8), command);
  assert.equal(
    field(preview, "API_ENV_FILE", 10),
    "${{ steps.api-deploy-env.outputs.file }}",
  );
  // The Stripe step is the last writer of the rendered preview file.
  assertOrdered(deploySteps, [
    "Use Stripe CLI webhook secret for PR API preview",
    "Validate API runtime environment",
    workerName,
  ]);

  const productionSteps = steps(
    jobs(read("release-please.yml"))["promote-api-production"],
  );
  const production = productionSteps.find((step) =>
    step.startsWith("        name: Validate API production environment\n"),
  );
  assert.equal(field(production, "run", 8), command);
  assert.equal(
    field(production, "API_ENV_FILE", 10),
    "${{ steps.api-production-env.outputs.file }}",
  );
  assertOrdered(productionSteps, [
    "Resolve API production environment",
    "Validate API production environment",
    "Run Production Migrations",
    "Deploy API Production",
    "Check API Worker production deployment contracts",
    "Build and deploy API Worker production",
    "Verify API Worker production release",
    "Finish GitHub Deployment",
    "Notify Slack - Success",
  ]);
});

test("only same-repo PRs, merge groups and main pushes deploy the preview API", () => {
  const condition = field(deploy, "if");
  for (const [event, sameRepo, branch, expected] of [
    ["pull_request", true, "main", true],
    ["pull_request", false, "main", false],
    ["push", true, "main", true],
    ["push", true, "other", false],
    ["merge_group", true, "main", true],
    ["workflow_dispatch", true, "main", false],
  ]) {
    const data = context(event, sameRepo);
    data.github.ref = `refs/heads/${branch}`;
    data.github.event.head_commit = { message: "feat: change api" };
    data.needs.prepare.outputs["api-changed"] = "true";
    data.startsWith = (value, prefix) => value.startsWith(prefix);
    assert.equal(evaluate(condition, data), expected, event);
  }
});

test("Worker reuses API setup, environment and sole shared database owner", () => {
  for (const action of [
    "actions/checkout@",
    "./.github/actions/toolchain-init",
    "dopplerhq/secrets-fetch-action@",
  ]) {
    assert.equal(
      deploySteps.filter((step) => step.includes(`uses: ${action}`)).length,
      1,
      action,
    );
  }
  const resolvers = deploySteps.filter((step) =>
    step.includes("uses: ./.github/actions/web-api-env"),
  );
  assert.deepEqual(
    resolvers.map((step) => field(step, "id", 8)),
    ["api-seed-env", "api-deploy-env"],
  );
  assert.match(deploy, /ref: \$\{\{ github.sha \}\}/);
  assert.match(deploy, /doppler-project: vm0\n\s+doppler-config: dev/);
  for (const resolver of resolvers) {
    assert.ok(
      resolver.includes(
        "DOPPLER_SECRETS_JSON: ${{ toJSON(steps.doppler-oauth.outputs) }}",
      ),
    );
  }
  const databaseOwners = Object.entries(turboJobs).filter(([, job]) =>
    job.includes('neon-preview-branch.sh branch "preview/'),
  );
  assert.deepEqual(
    databaseOwners.map(([name]) => name),
    ["deploy-api"],
  );
  const databaseStep = stepNamed("Create Neon Branch");
  assert.match(databaseStep, /db:migrate/);
  assert.match(
    databaseStep,
    /ENV=preview DATABASE_URL="\$DATABASE_URL" pnpm -F api db:dev-seed/,
  );
  assert.match(
    resolvers[1],
    /database-url: \$\{\{ steps.neon.outputs.database-url \}\}/,
  );
  const worker = stepNamed(workerName);
  assert.ok(
    worker.includes("API_ENV_FILE: ${{ steps.api-deploy-env.outputs.file }}"),
  );
  for (const binding of [
    "JOB_REF: ${{ needs.prepare.outputs.job-ref }}",
    "EXPECTED_PR_HEAD_SHA: ${{ github.event.pull_request.head.sha }}",
    "PREVIEW_MERGE_REF: ${{ github.event.merge_group.head_ref }}",
    "NEON_API_KEY: ${{ secrets.NEON_API_KEY }}",
    "NEON_PROJECT_ID: ${{ vars.NEON_PROJECT_ID }}",
    "CLOUDFLARE_API_TOKEN: ${{ secrets.CF_API_WORKER_DEPLOY_API_TOKEN }}",
    "CLOUDFLARE_ACCOUNT_ID: ${{ vars.CF_ACCOUNT_ID }}",
    "GH_TOKEN: ${{ github.token }}",
  ])
    assert.ok(worker.includes(binding), binding);
  assert.match(
    worker,
    /run: node \.github\/scripts\/api-worker-preview\.cjs deploy/,
  );
});

test("existing E2E consumers wait for the complete API job", () => {
  assert.deepEqual(dependencies(deploy), ["prepare"]);
  for (const [name, expected] of [
    ["cli-e2e-02-browser", ["prepare", "deploy-api", "deploy-app"]],
    [
      "cli-e2e-02-playwright",
      ["prepare", "deploy-api", "deploy-app", "deploy-runner-start"],
    ],
    [
      "cli-e2e-03-runner-prepare",
      ["prepare", "deploy-api", "deploy-app", "deploy-stripe-listener"],
    ],
  ]) {
    assert.deepEqual(dependencies(turboJobs[name]), expected, name);
    assert.match(turboJobs[name], /needs.deploy-api.result == 'success'/);
  }
});

test("production and non-production API Workers use separate managed OTLP destinations", () => {
  const release = jobs(read("release-please.yml"))["promote-api-production"];
  const production = steps(release).find((step) =>
    step.includes("        id: api-worker-deploy\n"),
  );
  for (const kind of ["LOGS", "TRACES"]) {
    const name = `CF_API_${kind}_DESTINATION`;
    const vars = { [name]: "dev", [`${name}_PRODUCTION`]: "prod" };
    assert.equal(
      render(field(stepNamed(workerName), name, 10), { vars }),
      "dev",
    );
    assert.equal(render(field(production, name, 10), { vars }), "prod");
  }
});

test("PR and staging Workers select their configured Google identities", () => {
  const worker = stepNamed(workerName);
  for (const name of [
    "CERTIFICATE_ID",
    "CERTIFICATE_CHAIN",
    "WORKLOAD_IDENTITY_PROVIDER",
  ]) {
    const expression = field(worker, `GCP_MTLS_${name}`, 10);
    const vars = {
      [`CF_API_GCP_MTLS_${name}_PREVIEW`]: `preview-${name}`,
      [`CF_API_GCP_MTLS_${name}_STAGING`]: `staging-${name}`,
    };
    const data = {
      ...context(),
      vars,
      format: (pattern, target) => pattern.replace("{0}", target),
    };
    assert.equal(render(expression, data), `preview-${name}`);
    data.needs.prepare.outputs["job-ref"] = "staging";
    assert.equal(render(expression, data), `staging-${name}`);
  }
});

test("API temporary environment cleanup always removes both owned files", () => {
  const removal = deploySteps.at(-1);
  assert.equal(field(removal, "if", 8), "always()");
  assert.equal(
    field(removal, "API_ENV_FILE", 10),
    "${{ steps.api-deploy-env.outputs.file }}",
  );
  assert.equal(
    field(removal, "API_SEED_ENV_FILE", 10),
    "${{ steps.api-seed-env.outputs.file }}",
  );
  const directory = fs.mkdtempSync(
    path.join(os.tmpdir(), "api-worker-workflow-"),
  );
  try {
    const env = {
      ...process.env,
      API_ENV_FILE: path.join(directory, "deploy env"),
      API_SEED_ENV_FILE: path.join(directory, "seed env"),
    };
    for (const file of [env.API_ENV_FILE, env.API_SEED_ENV_FILE])
      fs.writeFileSync(file, "temporary");
    const output = spawnSync("bash", ["-eu", "-c", field(removal, "run", 8)], {
      env,
      encoding: "utf8",
    });
    assert.equal(output.status, 0, output.stderr);
    assert.deepEqual(fs.readdirSync(directory), []);
  } finally {
    fs.rmSync(directory, { recursive: true, force: true });
  }
});

test("PR cleanup requires a successful handoff from trusted close code", () => {
  const settle = cleanupJobs["settle-ci"];
  const data = context("pull_request_target");
  data.startsWith = (value, prefix) => value.startsWith(prefix);
  assert.equal(evaluate(field(settle, "if"), data), true);
  assert.match(
    settle,
    /ref: \$\{\{ github.event.repository.default_branch \}\}/,
  );
  assert.match(settle, /persist-credentials: false/);
  assert.match(settle, /actions: write/);
  assert.match(
    settle,
    /run: python3 \.github\/scripts\/runner\/settle-pr-ci\.py/,
  );
  assert.equal(
    render(field(settle, "ready", 6), {
      steps: { settle: { outputs: { ready: "true" } } },
    }),
    "true",
  );
  for (const name of [
    "cleanup-runner",
    "cleanup-api-worker",
    "cleanup-database",
    "cleanup-deployments",
  ]) {
    const job = cleanupJobs[name];
    assert.ok(dependencies(job).includes("settle-ci"));
    assert.doesNotMatch(job, /actions: write/);
    const condition = field(job, "if");
    data.needs["settle-ci"].outputs.ready = "";
    assert.equal(evaluate(condition, data), false, name);
    data.needs["settle-ci"].outputs.ready = "true";
    assert.equal(evaluate(condition, data), true, name);
  }
  data.github.event.action = "reopened";
  assert.equal(evaluate(field(settle, "if"), data), false);
});

test("delayed close removes only previews owned by that PR", async () => {
  const script = field(cleanupJobs["cleanup-deployments"], "script", 10);
  const repository = { full_name: "okou-ai/okou", default_branch: "main" };
  const pull = {
    number: 42,
    head: { ref: "fix/foo", repo: repository },
    state: "closed",
    created_at: "2026-10-01T00:00:00Z",
    closed_at: "2026-10-02T00:00:00Z",
  };
  const preview = {
    ref: "refs/heads/fix/foo",
    environment: "api/preview/fix/foo",
    created_at: "2026-10-01T12:00:00Z",
  };
  const data = [
    { ...preview, id: 1 },
    { ...preview, id: 2, environment: "neon/preview/pr-42" },
    { ...preview, id: 3, environment: "neon/preview/pr-420" },
    { ...preview, id: 4, environment: "api/preview/fix/foobar" },
    { ...preview, id: 5, created_at: "2026-10-03T00:00:00Z" },
    { ...preview, id: 6, environment: "api/production" },
  ];
  async function cleanupIds(current, open) {
    const inactive = [];
    const deleted = [];
    const rest = {
      pulls: {
        list: async ({ head }) => {
          assert.equal(head, "okou-ai:fix/foo");
          return { data: open };
        },
        get: async () => ({ data: current }),
      },
      repos: {
        listDeployments: async () => ({ data }),
        createDeploymentStatus: async (d) => inactive.push(d.deployment_id),
        deleteDeployment: async (d) => deleted.push(d.deployment_id),
      },
    };
    await runInNewContext(`(async () => {\n${script}\n})()`, {
      github: { rest },
      context: {
        repo: { owner: "okou-ai", repo: "okou" },
        payload: { repository, pull_request: pull },
      },
    });
    assert.deepEqual(inactive, deleted);
    return deleted;
  }
  assert.deepEqual(await cleanupIds(pull, []), [1, 2]);
  assert.deepEqual(await cleanupIds(pull, [{ number: 99 }]), [2]);
  assert.deepEqual(await cleanupIds({ ...pull, state: "open" }, []), []);
});

test("trusted closed-PR cleanup shares the API preview lock without database credentials", () => {
  assert.equal(
    field(deploy, "group", 6),
    "deploy-api-${{ needs.prepare.outputs.job-ref }}",
  );
  assert.equal(field(deploy, "cancel-in-progress", 6), "true");
  assert.equal(
    field(cleanup, "group", 6),
    "deploy-api-pr-${{ github.event.pull_request.number }}",
  );
  assert.equal(field(cleanup, "cancel-in-progress", 6), "false");
  assert.match(
    cleanupWorkflow,
    /pull_request_target:\n\s+types: \[closed, reopened\]/,
  );
  const condition = field(cleanup, "if");
  const closed = context("pull_request_target");
  assert.equal(evaluate(condition, closed), true);
  closed.github.event.action = "reopened";
  assert.equal(evaluate(condition, closed), false);
  assert.equal(
    evaluate(condition, context("pull_request_target", false)),
    false,
  );
  assert.equal(evaluate(condition, context("pull_request")), false);
  assert.match(
    cleanup,
    /ref: \$\{\{ github.event.repository.default_branch \}\}/,
  );
  assert.match(cleanup, /persist-credentials: false/);
  const permissionLines = cleanup
    .split("    permissions:\n")[1]
    .split("    concurrency:")[0]
    .trim();
  assert.equal(permissionLines, "contents: read\n      pull-requests: read");
  const cleanupEnv = cleanup
    .split("        env:\n")[1]
    .split("        run:")[0];
  assert.deepEqual(
    [...cleanupEnv.matchAll(/^          (\w+):/gm)]
      .map(([, name]) => name)
      .sort(),
    ["CLOUDFLARE_ACCOUNT_ID", "CLOUDFLARE_API_TOKEN", "GH_TOKEN", "JOB_REF"],
  );
  assert.doesNotMatch(cleanup, /NEON_API_KEY|NEON_PROJECT_ID/);
  assert.match(
    cleanupEnv,
    /JOB_REF: pr-\$\{\{ github.event.pull_request.number \}\}/,
  );
  assert.match(
    cleanup,
    /node \.github\/scripts\/api-worker-preview.cjs cleanup/,
  );
  const databaseCleanupOwners = Object.entries(cleanupJobs).filter(([, job]) =>
    job.includes("uses: ./.github/actions/neon-branch"),
  );
  assert.deepEqual(
    databaseCleanupOwners.map(([name]) => name),
    ["cleanup-database"],
  );
  assert.match(cleanupJobs["cleanup-database"], /action: "cleanup"/);
});

test("actual gate shell propagates API job failure and cancellation, retaining allowed skips", () => {
  assert.match(gate, /^    if: always\(\)/m);
  assert.ok(dependencies(gate).includes("deploy-api"));
  const script = field(gate, "run", 8);
  const envKeys = [...gate.matchAll(/^          (\w+): /gm)].map(
    ([, key]) => key,
  );
  for (const event of ["pull_request", "merge_group", "push"]) {
    for (const [result, expectedStatus] of [
      ["success", 0],
      ["failure", 1],
      ["cancelled", 1],
      ["skipped", 0],
    ]) {
      const data = context(event);
      data.needs["deploy-api"].result = result;
      data.needs["detect-release"].outputs.skip = "false";
      const env = Object.fromEntries(
        envKeys.map((key) => [key, render(field(gate, key, 10), data)]),
      );
      const output = spawnSync("bash", ["-eu", "-c", render(script, data)], {
        encoding: "utf8",
        env: { ...process.env, ...env },
      });
      assert.equal(
        output.status,
        expectedStatus,
        `${event}/${result}\n${output.stdout}\n${output.stderr}`,
      );
      if (expectedStatus !== 0)
        assert.match(output.stdout, /::error::deploy-api:/);
    }
  }
});

test("stale Worker collection shares the deployment lock and runs independently of Neon", () => {
  const stale = jobs(read("cleanup-stale.yml"));
  const plan = stale["find-api-previews"];
  const sweep = stale["cleanup-api-worker"];
  assert.equal(field(sweep, "needs"), "find-api-previews");
  const number = 123;
  const lock = render(field(sweep, "group", 6), {
    matrix: { preview: { number } },
  });
  assert.equal(lock, render(field(deploy, "group", 6), context()));
  assert.equal(field(sweep, "cancel-in-progress", 6), "false");
  assert.equal(
    evaluate(field(plan, "if"), { inputs: { "runner-pr-numbers": "123" } }),
    false,
  );
  for (const job of [plan, sweep]) {
    assert.match(
      job,
      /ref: \$\{\{ github.event.repository.default_branch \}\}/,
    );
    assert.doesNotMatch(job, /NEON_API_KEY|NEON_PROJECT_ID/);
  }
});
