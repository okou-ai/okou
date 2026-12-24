import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { runInNewContext } from "node:vm";

const workflowPath = fileURLToPath(
  new URL("../../workflows/cleanup-stale.yml", import.meta.url),
);
const workflowText = readFileSync(workflowPath, "utf8");

function parseJobs(yaml) {
  const start = yaml.indexOf("\njobs:\n");
  assert.notEqual(start, -1, "missing jobs section");
  const lines = yaml.slice(start + 7).split("\n");
  const out = {};
  let current = null;
  for (const line of lines) {
    const match = line.match(/^  ([a-z0-9-]+):$/);
    if (match) {
      current = match[1];
      out[current] = [];
      continue;
    }
    if (current) {
      out[current].push(line);
    }
  }
  return Object.fromEntries(
    Object.entries(out).map(([name, body]) => [name, body.join("\n")]),
  );
}

function jobIf(jobBody) {
  const match = jobBody.match(/^    if:\s+(.+)$/m);
  assert.ok(match, "expected job if expression");
  return match[1].trim();
}

function inlineScript(jobBody) {
  const lines = jobBody.split("\n");
  const start = lines.findIndex((line) => line.trim() === "script: |");
  assert.notEqual(start, -1, "expected inline script block");
  const body = [];
  for (let i = start + 1; i < lines.length; i++) {
    const line = lines[i];
    if (line === "") {
      body.push("");
      continue;
    }
    if (!line.startsWith("            ")) {
      break;
    }
    body.push(line.slice(12));
  }
  return body.join("\n");
}

function evaluateIf(expression, context) {
  return Boolean(
    runInNewContext(
      expression.replace(/\.([\w]+(?:-[\w]+)+)/g, '["$1"]'),
      context,
    ),
  );
}

function runInlineScript(script, { dryRun = false, github, now } = {}) {
  const rendered = script.replaceAll(
    "${{ env.DRY_RUN }}",
    dryRun ? "true" : "false",
  );
  const logs = [];
  const errors = [];
  const warnings = [];
  const failures = [];
  const FakeDate =
    now === undefined
      ? Date
      : class extends Date {
          static now() {
            return now;
          }
        };

  return runInNewContext(`(async () => {\n${rendered}\n})()`, {
    github,
    context: { repo: { owner: "okou-ai", repo: "okou" } },
    core: {
      warning: (msg) => warnings.push(String(msg)),
      setFailed: (msg) => failures.push(String(msg)),
    },
    console: {
      log: (...args) => logs.push(args.join(" ")),
      error: (...args) => errors.push(args.join(" ")),
    },
    Date: FakeDate,
    setTimeout: (fn) => {
      fn();
      return 0;
    },
  }).then(() => ({ logs, errors, warnings, failures }));
}

const staleJobs = parseJobs(workflowText);

test("schedule routes GitHub branch and deployment cleanup to the daily off-peak cron", () => {
  const everyTwoHours = {
    inputs: { "runner-pr-numbers": "" },
    github: { event_name: "schedule", event: { schedule: "0 */2 * * *" } },
  };
  const dailyOffPeak = {
    inputs: { "runner-pr-numbers": "" },
    github: { event_name: "schedule", event: { schedule: "23 20 * * *" } },
  };
  const manualAll = {
    inputs: { "runner-pr-numbers": "" },
    github: { event_name: "workflow_dispatch", event: { schedule: "" } },
  };
  const manualRunnersOnly = {
    inputs: { "runner-pr-numbers": "42" },
    github: { event_name: "workflow_dispatch", event: { schedule: "" } },
  };

  for (const name of [
    "cleanup-neon-branches",
    "find-api-previews",
    "cleanup-metal-runners",
  ]) {
    const cond = jobIf(staleJobs[name]);
    assert.equal(evaluateIf(cond, everyTwoHours), true, `${name} every 2h`);
    assert.equal(evaluateIf(cond, dailyOffPeak), false, `${name} daily`);
    assert.equal(evaluateIf(cond, manualAll), true, `${name} manual all`);
  }
  assert.equal(
    evaluateIf(jobIf(staleJobs["cleanup-metal-runners"]), manualRunnersOnly),
    true,
  );
  assert.equal(
    evaluateIf(jobIf(staleJobs["cleanup-neon-branches"]), manualRunnersOnly),
    false,
  );

  for (const name of ["cleanup-github-deployments", "cleanup-git-branches"]) {
    const cond = jobIf(staleJobs[name]);
    assert.equal(evaluateIf(cond, everyTwoHours), false, `${name} every 2h`);
    assert.equal(evaluateIf(cond, dailyOffPeak), true, `${name} daily`);
    assert.equal(evaluateIf(cond, manualAll), true, `${name} manual all`);
    assert.equal(
      evaluateIf(cond, manualRunnersOnly),
      false,
      `${name} manual runners`,
    );
  }
});

test("cleanup-git-branches batches branch/PR lookup in GraphQL and rechecks before deleting", async () => {
  const script = inlineScript(staleJobs["cleanup-git-branches"]);
  const deletedRefs = [];
  const graphqlCalls = [];
  let page2Attempts = 0;

  const github = {
    graphql: async (query, vars) => {
      graphqlCalls.push({ query, vars });
      if (query.includes("refs(refPrefix:")) {
        if (vars.cursor === null) {
          return {
            repository: {
              refs: {
                pageInfo: { hasNextPage: true, endCursor: "c1" },
                nodes: [
                  {
                    name: "main",
                    openPRs: { totalCount: 0 },
                    closedPRs: { nodes: [{ number: 1 }] },
                  },
                  {
                    name: "feat/open-pr",
                    openPRs: { totalCount: 1 },
                    closedPRs: { nodes: [{ number: 10 }] },
                  },
                  {
                    name: "direct/no-pr",
                    openPRs: { totalCount: 0 },
                    closedPRs: { nodes: [] },
                  },
                  {
                    name: "fix/closed-pr",
                    openPRs: { totalCount: 0 },
                    closedPRs: { nodes: [{ number: 101 }] },
                  },
                ],
              },
            },
          };
        }
        page2Attempts++;
        if (page2Attempts === 1) {
          const err = new Error("Bad Gateway");
          err.status = 502;
          throw err;
        }
        return {
          repository: {
            refs: {
              pageInfo: { hasNextPage: false, endCursor: null },
              nodes: [
                {
                  name: "fix/reopened-race",
                  openPRs: { totalCount: 0 },
                  closedPRs: { nodes: [{ number: 102 }] },
                },
                {
                  name: "fix/already-gone-422",
                  openPRs: { totalCount: 0 },
                  closedPRs: { nodes: [{ number: 103 }] },
                },
                {
                  name: "fix/delete-boom",
                  openPRs: { totalCount: 0 },
                  closedPRs: { nodes: [{ number: 104 }] },
                },
              ],
            },
          },
        };
      }

      if (query.includes("ref(qualifiedName:")) {
        if (vars.qualifiedName === "refs/heads/fix/reopened-race") {
          return {
            repository: { ref: { openPRs: { totalCount: 1 } } },
          };
        }
        return {
          repository: { ref: { openPRs: { totalCount: 0 } } },
        };
      }
      throw new Error(`Unexpected GraphQL query: ${query}`);
    },
    rest: {
      git: {
        deleteRef: async ({ ref }) => {
          if (ref === "heads/fix/already-gone-422") {
            const err = new Error("Reference does not exist - https://docs");
            err.status = 422;
            throw err;
          }
          if (ref === "heads/fix/delete-boom") {
            const err = new Error("Protected branch");
            err.status = 403;
            throw err;
          }
          deletedRefs.push(ref);
        },
      },
    },
  };

  const result = await runInlineScript(script, { dryRun: false, github });
  assert.deepEqual(deletedRefs, ["heads/fix/closed-pr"]);
  assert.equal(page2Attempts, 2);
  assert.equal(result.warnings.length, 1);
  assert.deepEqual(result.failures, ["Failed to clean up 1 git branch(es)"]);
  assert.ok(result.logs.includes("Deleted: 1"));
  assert.ok(result.logs.includes("Skipped: 4"));
  assert.ok(result.logs.includes("Failed: 1"));
  // Inventory (2 pages + 1 retry) + 4 candidate rechecks = 7 GraphQL calls, 0 REST reads
  assert.equal(graphqlCalls.length, 7);
});

test("cleanup-git-branches dry-run does not recheck or delete branches", async () => {
  const script = inlineScript(staleJobs["cleanup-git-branches"]);
  let graphqlCount = 0;
  let deleteCalled = false;

  const github = {
    graphql: async () => {
      graphqlCount++;
      return {
        repository: {
          refs: {
            pageInfo: { hasNextPage: false, endCursor: null },
            nodes: [
              {
                name: "fix/stale",
                openPRs: { totalCount: 0 },
                closedPRs: { nodes: [{ number: 55 }] },
              },
            ],
          },
        },
      };
    },
    rest: {
      git: {
        deleteRef: async () => {
          deleteCalled = true;
        },
      },
    },
  };

  const result = await runInlineScript(script, { dryRun: true, github });
  assert.equal(graphqlCount, 1);
  assert.equal(deleteCalled, false);
  assert.ok(
    result.logs.includes(
      "[DRY-RUN] Would delete branch fix/stale (closed PR #55)",
    ),
  );
  assert.deepEqual(result.failures, []);
});

test("cleanup-github-deployments bounds page scan, filters main/staging by environment, and cleans stale previews", async () => {
  const script = inlineScript(staleJobs["cleanup-github-deployments"]);
  const now = Date.parse("2026-12-24T12:00:00Z");
  const inactiveIds = [];
  const deletedIds = [];
  let recentScanPages = 0;
  let envFilteredCalls = 0;

  const github = {
    graphql: async (query, vars) => {
      if (query.includes("pullRequests(states: [OPEN]")) {
        return {
          repository: {
            pullRequests: {
              pageInfo: { hasNextPage: false, endCursor: null },
              nodes: [{ number: 42, headRefName: "feat/active" }],
            },
          },
        };
      }
      if (query.includes("environments: $environments")) {
        envFilteredCalls++;
        assert.deepEqual(Array.from(vars.environments), ["api/preview/main"]);
        return {
          repository: {
            deployments: {
              pageInfo: { hasNextPage: false, endCursor: null },
              nodes: [
                {
                  databaseId: 9001,
                  environment: "api/preview/main",
                  createdAt: "2026-12-23T10:00:00Z",
                },
                {
                  databaseId: 5001,
                  environment: "api/preview/main",
                  createdAt: "2026-09-01T10:00:00Z",
                },
              ],
            },
          },
        };
      }
      if (query.includes("deployments(")) {
        recentScanPages++;
        if (recentScanPages === 1) {
          return {
            repository: {
              deployments: {
                pageInfo: { hasNextPage: true, endCursor: "d1" },
                nodes: [
                  {
                    databaseId: 1,
                    environment: "production",
                    createdAt: "2026-12-24T11:00:00Z",
                  },
                  {
                    databaseId: 2,
                    environment: "neon/preview/pr-42",
                    createdAt: "2026-12-24T10:00:00Z",
                  },
                  {
                    databaseId: 3,
                    environment: "neon/preview/pr-99",
                    createdAt: "2026-12-24T09:00:00Z",
                  },
                  {
                    databaseId: 4,
                    environment: "api/preview/feat/active",
                    createdAt: "2026-12-24T08:00:00Z",
                  },
                  {
                    databaseId: 5,
                    environment: "api/preview/fix/closed",
                    createdAt: "2026-12-24T07:00:00Z",
                  },
                  {
                    databaseId: 6,
                    environment: "api/preview/fix/gone-404",
                    createdAt: "2026-12-24T06:00:00Z",
                  },
                  {
                    databaseId: 9001,
                    environment: "api/preview/main",
                    createdAt: "2026-12-23T10:00:00Z",
                  },
                ],
              },
            },
          };
        }
        return {
          repository: {
            deployments: {
              pageInfo: { hasNextPage: true, endCursor: `d${recentScanPages}` },
              nodes: [
                {
                  databaseId: 1000 + recentScanPages,
                  environment: "production",
                  createdAt: "2026-12-22T10:00:00Z",
                },
              ],
            },
          },
        };
      }
      throw new Error(`Unexpected GraphQL query: ${query}`);
    },
    rest: {
      repos: {
        createDeploymentStatus: async ({ deployment_id }) => {
          if (deployment_id === 6) {
            const err = new Error("Not Found");
            err.status = 404;
            throw err;
          }
          inactiveIds.push(deployment_id);
        },
        deleteDeployment: async ({ deployment_id }) => {
          deletedIds.push(deployment_id);
        },
      },
    },
  };

  const result = await runInlineScript(script, { dryRun: false, github, now });
  // Hard cap stops scan at 10 pages even when hasNextPage remains true
  assert.equal(recentScanPages, 10);
  assert.equal(envFilteredCalls, 1);
  assert.deepEqual(inactiveIds, [3, 5, 5001]);
  assert.deepEqual(deletedIds, [3, 5, 5001]);
  assert.ok(result.logs.includes("Scanned pages: 10"));
  assert.ok(result.logs.includes("Deleted: 3"));
  assert.ok(result.logs.includes("Skipped: 4"));
});

test("cleanup-github-deployments stops early when deployments are older than 14 days", async () => {
  const script = inlineScript(staleJobs["cleanup-github-deployments"]);
  const now = Date.parse("2026-12-24T12:00:00Z");
  let recentScanPages = 0;
  let deleteCalled = false;

  const github = {
    graphql: async (query) => {
      if (query.includes("pullRequests(states: [OPEN]")) {
        return {
          repository: {
            pullRequests: {
              pageInfo: { hasNextPage: false, endCursor: null },
              nodes: [],
            },
          },
        };
      }
      recentScanPages++;
      return {
        repository: {
          deployments: {
            pageInfo: { hasNextPage: true, endCursor: `d${recentScanPages}` },
            nodes: [
              {
                databaseId: 10,
                environment: "production",
                createdAt: "2026-12-20T00:00:00Z",
              },
              {
                databaseId: 11,
                environment: "neon/preview/pr-1",
                createdAt: "2026-12-01T00:00:00Z",
              },
            ],
          },
        },
      };
    },
    rest: {
      repos: {
        createDeploymentStatus: async () => {
          deleteCalled = true;
        },
        deleteDeployment: async () => {
          deleteCalled = true;
        },
      },
    },
  };

  const result = await runInlineScript(script, { dryRun: false, github, now });
  assert.equal(recentScanPages, 1);
  assert.equal(deleteCalled, false);
  assert.ok(result.logs.includes("Scanned pages: 1"));
  assert.ok(result.logs.includes("Deleted: 0"));
});
