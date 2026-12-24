import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import test from "node:test";

const strapi = {
  firewall_name: "strapi",
  host: "example.org",
  method: "GET",
  url: "https://example.org/api/e2e",
  action: "ALLOW",
  auth_resolved_secrets: ["STRAPI_TOKEN"],
};

function batch(...events) {
  return { matches: events.map((data) => ({ data })) };
}

function runWithAxiom(replies, ...command) {
  // Supply one curl reply per line. Advance Bash's clock on sleep so the last
  // query and sleep have just one second left, without waiting in real time.
  const result = spawnSync(
    "bash",
    [
      "--norc",
      "-c",
      `set -euo pipefail
source ./runner-chat.bash
source ./runner-api.bash
unset SECONDS
SECONDS=0
sleep() { SECONDS=$((SECONDS + $1)); }
curl() {
    # Keep request arguments separate from helper output and diagnostics.
    printf '%s\\0' "$@" >&3
    local reply
    IFS= read -r reply || return 99
    if [[ "$reply" == timeout ]]; then
        echo "curl: (28) Connection timed out private-detail" >&2
        return 28
    fi
    printf '%s\\n' "$reply"
}
"$@"`,
      "runner-axiom",
      ...command,
    ],
    {
      cwd: new URL("../helpers/", import.meta.url),
      env: { PATH: process.env.PATH, AXIOM_TOKEN_TELEMETRY: "private-token" },
      stdio: ["pipe", "pipe", "pipe", "pipe"],
      input: replies
        .map(
          (reply) =>
            (typeof reply === "string" ? reply : JSON.stringify(reply)) + "\n",
        )
        .join(""),
      encoding: "utf8",
      timeout: 5_000,
    },
  );
  assert.ifError(result.error);
  assert.doesNotMatch(result.stderr, /private-/);
  return result;
}

function waitForFirewall(replies, rewrite = "ignore") {
  return runWithAxiom(
    replies,
    "runner_e2e_wait_for_firewall_log",
    "run-id",
    "strapi",
    "example.org",
    '["STRAPI_TOKEN"]',
    rewrite,
    String(2 * replies.length - 1),
    ...(rewrite === "ignore" ? [strapi.method, strapi.url] : []),
  );
}

function assertEdgeQuery(result, dataset, maxTime) {
  assert.equal(result.status, 0, result.stderr);
  const args = result.output[3].split("\0");
  assert.equal(args[args.indexOf("-X") + 1], "POST");
  assert.ok(args.includes("Authorization: Bearer private-token"));
  assert.equal(args[args.indexOf("--max-time") + 1], maxTime);
  const url = new URL(args.find((arg) => arg.startsWith("https://")));
  assert.equal(url.origin, "https://us-east-1.aws.edge.axiom.co");
  assert.equal(url.pathname, "/v1/query/_apl");
  assert.equal(url.searchParams.get("format"), "legacy");
  assert.equal(url.searchParams.get("nocache"), "true");
  const { apl } = JSON.parse(args[args.indexOf("-d") + 1]);
  assert.ok(apl.includes(`['${dataset}']`));
}

test("ordinary runs require traffic evidence and reject request details or incomplete reads", () => {
  const summary = { op_type: "sandbox_network_summary", conn_count: 2 };
  const check = (...replies) =>
    runWithAxiom(
      replies,
      "runner_e2e_assert_ordinary_run_traffic",
      "run-id",
      "3",
    );
  const success = check(batch(), batch(summary), {
    status: { rowsMatched: 0 },
  });
  assertEdgeQuery(success, "vm0-sandbox-op-log-dev", "3");
  assert.match(success.output[3], /vm0-sandbox-telemetry-network-dev/);
  for (const result of [
    check(batch(), batch()),
    check(batch(summary, summary)),
    check(batch({ ...summary, conn_count: 0 })),
    check(batch(summary, { op_type: "model_provider_request" })),
    check(batch(summary), batch({ url: "private-path" })),
    check(batch(summary), { status: { isPartial: true }, matches: [] }),
    check(batch(summary), "timeout"),
  ]) {
    assert.equal(result.status, 1);
    assert.equal(result.stdout, "");
  }
});

test("completion and network evidence use uncached legacy queries on Axiom Edge", () => {
  const completion = runWithAxiom(
    [batch({ status: "completed" })],
    "runner_e2e_run_completion_summary",
    "run-id",
  );
  assertEdgeQuery(completion, "vm0-run-context-dev", "30");
  assert.equal(JSON.parse(completion.stdout).status, "completed");

  const network = waitForFirewall([batch(strapi)]);
  assertEdgeQuery(network, "vm0-sandbox-telemetry-network-dev", "1");
  assert.equal(JSON.parse(network.stdout)[0].host, strapi.host);
});

function failure(replies) {
  const result = waitForFirewall(replies);
  assert.equal(result.status, 1, result.stderr);
  assert.equal(result.stdout, "");
  return result.stderr;
}

test("a connection timeout reports the read failure without curl output", () => {
  const stderr = failure(["timeout"]);
  assert.match(stderr, /Axiom read failed/);
  assert.match(stderr, /elapsed=1s attempts=1/);
  assert.match(stderr, /read_errors=1 timeouts=1 last_read_exit=28/);
});

test("malformed or incomplete responses are not empty results", () => {
  const stderr = failure([
    "private-invalid-json",
    { error: "private-body" },
    { status: { isPartial: true }, ...batch(strapi) },
  ]);
  assert.match(stderr, /Axiom read failed/);
  assert.match(stderr, /read_errors=3/);
});

test("readable empty queries fail with missing evidence", () => {
  const stderr = failure([batch(), { status: { rowsMatched: 0 } }]);
  assert.match(stderr, /no matching event/);
  assert.match(stderr, /read_errors=0 .*empty=2/);
});

test("a final timeout preserves empty and nonmatching attempts without leaking rows", () => {
  const stderr = failure([
    batch(),
    batch(
      { ...strapi, host: "other.example", firewall_error: "private-error" },
      { ...strapi, firewall_name: "other" },
      { ...strapi, method: "POST" },
      { ...strapi, url: strapi.url + "?private-query" },
      { ...strapi, action: "BLOCK" },
      { ...strapi, auth_resolved_secrets: ["STRAPI_TOKEN", "private-key"] },
    ),
    "timeout",
  ]);
  assert.match(stderr, /no matching event/);
  assert.match(stderr, /attempts=3 read_errors=1 timeouts=1/);
  assert.match(stderr, /empty=1 nonmatching=1/);
});

test("the exact request can arrive after a timeout, an empty read and a different GET", () => {
  const other = { ...strapi, url: "https://example.org/other" };
  const result = waitForFirewall([
    "timeout",
    batch(),
    batch(other),
    batch(other, strapi),
  ]);
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  assert.deepEqual(JSON.parse(result.stdout), [
    { ...other, timestamp: null },
    { ...strapi, timestamp: null },
  ]);
});

test("an explicit firewall error fails immediately without dumping telemetry", () => {
  const stderr = failure([
    batch(
      { ...strapi, firewall_error: "private-credential" },
      { url: "private-url" },
    ),
    batch(strapi),
  ]);
  assert.match(stderr, /firewall error/);
  assert.match(stderr, /elapsed=0s attempts=1/);
});

test("callers without request filters still enforce URL rewriting", () => {
  const event = { ...strapi, method: "POST", url: "https://example.org/hook" };
  const result = waitForFirewall(
    [batch(event), batch({ ...event, auth_url_rewrite: true })],
    "true",
  );
  assert.equal(result.status, 0, result.stderr);
  assert.equal(JSON.parse(result.stdout)[0].auth_url_rewrite, true);
});

test("no-auth MCP firewall logs match empty auth_resolved_secrets with POST and URL filters", () => {
  const mcpEvent = {
    firewall_name: "taaft-mcp",
    host: "theresanaiforthat.com",
    method: "POST",
    url: "https://theresanaiforthat.com/mcp/",
    action: "ALLOW",
    auth_resolved_secrets: [],
  };
  const result = runWithAxiom(
    [
      batch({ ...mcpEvent, method: "GET" }),
      batch({ ...mcpEvent, auth_resolved_secrets: ["UNEXPECTED_SECRET"] }),
      batch(mcpEvent),
    ],
    "runner_e2e_wait_for_firewall_log",
    "run-id",
    "taaft-mcp",
    "theresanaiforthat.com",
    "[]",
    "ignore",
    "5",
    "POST",
    mcpEvent.url,
  );
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  assert.deepEqual(JSON.parse(result.stdout), [
    { ...mcpEvent, timestamp: null },
  ]);
});
