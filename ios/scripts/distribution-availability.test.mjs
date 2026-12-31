import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { test } from "node:test";
import {
  releaseCommit,
  verifyDistribution,
} from "./distribution-availability.mjs";
import { readAvailability } from "../../.github/scripts/checks/read-ios-availability.mjs";

const appId = "6815550027";
const sha = "a".repeat(40);
const version = "1.2.0";
const build = "51";
const testable = {
  version: build,
  expired: false,
  processingState: "VALID",
  expirationDate: "2099-01-01T00:00:00Z",
};
function apple(options = {}) {
  const territoryIds = options.territoryIds ?? ["USA", "JPN"];
  const resources = {
    "/v1/apps": [{ id: appId }],
    [`/v1/apps/${appId}/appStoreVersions`]: [
      {
        id: "release",
        attributes: {
          appVersionState: options.state ?? "READY_FOR_DISTRIBUTION",
        },
      },
    ],
    "/v1/appStoreVersions/release/build": {
      data: {
        id: "b",
        attributes: { ...testable, version: options.storeBuild ?? build },
      },
    },
    [`/v1/apps/${appId}/appAvailabilityV2`]: { data: { id: "availability" } },
    "/v2/appAvailabilities/availability/territoryAvailabilities":
      territoryIds.map((id) => ({
        attributes: {
          available: true,
          contentStatuses:
            id === "JPN"
              ? (options.japanStatuses ?? ["AVAILABLE"])
              : ["AVAILABLE"],
        },
        relationships: { territory: { data: { id } } },
      })),
    "/v1/builds": [
      {
        id: "b",
        attributes: {
          ...testable,
          buildAudienceType: "APP_STORE_ELIGIBLE",
          ...options.buildAttrs,
        },
      },
    ],
    "/v1/builds/b/buildBetaDetail": {
      data: {
        attributes: {
          internalBuildState: options.internalState ?? "IN_BETA_TESTING",
          externalBuildState: options.externalState ?? "IN_BETA_TESTING",
        },
      },
    },
    [`/v1/apps/${appId}/betaGroups`]: [
      { id: "i", attributes: { name: "Internal", isInternalGroup: true } },
      { id: "e", attributes: { name: "Public Beta", isInternalGroup: false } },
      { id: "p", attributes: { name: "Partners", isInternalGroup: false } },
    ],
    "/v1/betaGroups/i/relationships/builds": options.internalBuilds ?? [
      { id: "b" },
    ],
    "/v1/betaGroups/e/relationships/builds": options.externalBuilds ?? [
      { id: "b" },
    ],
    "/v1/betaGroups/p/relationships/builds": [{ id: "b" }],
  };
  const read = async (path) => {
    const result = resources[path.split("?")[0]];
    assert.ok(result, path);
    return result;
  };
  return { list: read, request: read };
}

const store = {
  channel: "app-store",
  version,
  build,
  countries: "US,JP",
  territoryCodes: new Map([
    ["US", "USA"],
    ["JP", "JPN"],
  ]),
};
const beta = {
  channel: "testflight",
  version,
  build,
  internalGroup: "Internal",
};
const product = {
  trackId: Number(appId),
  bundleId: "ai.okou.ios",
  kind: "software",
  version,
};
const lookup = async () => ({ results: [product] });

test("public release requires the selected build and matching public listings in every storefront", async () => {
  assert.deepEqual(
    (await verifyDistribution(apple(), store, lookup)).storefronts,
    ["JP", "US"],
  );
  await assert.rejects(
    verifyDistribution(
      apple({ state: "PENDING_DEVELOPER_RELEASE" }),
      store,
      lookup,
    ),
    /not publicly released/,
  );
  await assert.rejects(
    verifyDistribution(apple({ storeBuild: "52" }), store, lookup),
    /valid build/,
  );
  await assert.rejects(
    verifyDistribution(apple(), { ...store, countries: "" }, lookup),
    /STOREFRONTS/,
  );
  await assert.rejects(
    verifyDistribution(apple(), store, async (country) => ({
      results:
        country === "JP" ? [{ ...product, version: "1.1.0" }] : [product],
    })),
    /Storefront JP/,
  );
});

test("verifies Kosovo using XKS in App Store Connect and XK in the public catalog", async () => {
  const kosovo = { ...store, countries: "XK" };
  const listing = async (country) => ({
    results: country === "XK" ? [product] : [],
  });
  const result = await verifyDistribution(
    apple({ territoryIds: ["XKS"] }),
    kosovo,
    listing,
  );
  assert.deepEqual(result.storefronts, ["XK"]);
  await assert.rejects(
    verifyDistribution(apple(), kosovo, listing),
    /XK is not available for download/,
  );
});

test("verifies a previously public minimum against a newer live replacement and excludes preorders", async () => {
  const historical = apple({ state: "REPLACED_WITH_NEW_VERSION" });
  const newer = async () => ({ results: [{ ...product, version: "1.10.0" }] });
  assert.equal(
    (await verifyDistribution(historical, store, newer)).publishedVersion,
    "1.10.0",
  );
  await assert.rejects(
    verifyDistribution(historical, store, lookup),
    /Storefront JP/,
  );
  await assert.rejects(
    verifyDistribution(
      apple({ japanStatuses: ["AVAILABLE_FOR_PREORDER"] }),
      store,
      lookup,
    ),
    /JP is not available for download/,
  );
});

test("TestFlight requires a currently valid build assigned to each supported group", async () => {
  assert.deepEqual((await verifyDistribution(apple(), beta)).groups, [
    "Internal",
    "Public Beta",
  ]);
  await assert.rejects(
    verifyDistribution(
      apple({ internalState: "READY_FOR_BETA_TESTING" }),
      beta,
    ),
    /not in testing for group Internal/,
  );
  await assert.rejects(
    verifyDistribution(apple({ internalBuilds: [] }), beta),
    /unavailable to Internal/,
  );
  await assert.rejects(
    verifyDistribution(apple({ externalBuilds: [] }), beta),
    /unavailable to Public Beta/,
  );
  await assert.rejects(
    verifyDistribution(
      apple({ buildAttrs: { expirationDate: "2020-01-01" } }),
      beta,
    ),
    /expired/,
  );
  await assert.rejects(
    verifyDistribution(apple({ buildAttrs: { expired: true } }), beta),
    /expired/,
  );
});

test("an assigned build waiting for external review cannot authorize a TestFlight upgrade", async () => {
  await assert.rejects(
    verifyDistribution(apple({ externalState: "WAITING_FOR_BETA_REVIEW" }), {
      ...beta,
      externalGroups: "",
    }),
    /not in testing for group Public Beta/,
  );
});

test("configured groups extend the required TestFlight audience", async () => {
  const options = { ...beta, externalGroups: "Partners" };
  await assert.rejects(
    verifyDistribution(apple({ externalBuilds: [{ id: "older" }] }), options),
    /unavailable to Public Beta/,
  );
  assert.deepEqual((await verifyDistribution(apple(), options)).groups, [
    "Internal",
    "Partners",
    "Public Beta",
  ]);
});

function publisher(head, overrides = {}) {
  const run = {
    id: 7,
    head_branch: "main",
    head_sha: head,
    event: "push",
    ...overrides.run,
  };
  const mapping = {
    name: `ios-release-mapping-${sha}`,
    expired: false,
    workflow_run: { id: 7, head_branch: "main", head_sha: head },
    ...overrides.mapping,
  };
  const upload = {
    name: `Verified iOS ${version} (${build}) at ${sha}`,
    conclusion: "success",
    ...overrides.upload,
  };
  const job = {
    name: "publish-ios-testflight",
    head_sha: head,
    steps: [upload],
    ...overrides.job,
  };
  return (path) => {
    const [route, query] = path.split("?");
    const params = new URLSearchParams(query);
    if (route === `git/ref/tags/ios-v${version}`)
      return { object: { type: "commit", sha } };
    if (route === "actions/workflows/release-please.yml/runs")
      return { workflow_runs: params.get("head_sha") === head ? [run] : [] };
    if (route === "actions/artifacts")
      return {
        artifacts:
          head !== sha && params.get("name") === mapping.name ? [mapping] : [],
      };
    if (route === `actions/runs/${run.id}/jobs`) return [job];
    assert.fail(path);
  };
}

test("verify a release at the push head without an archive mapping", () => {
  assert.equal(releaseCommit(publisher(sha), version, build), sha);
});

test("a batched push verifies the upload at the tag and returns its source", () => {
  const read = publisher("b".repeat(40));
  assert.equal(releaseCommit(read, version, build), sha);
});

test("a mapping cannot substitute for the matching main push and successful upload", () => {
  const head = "b".repeat(40);
  for (const change of [
    { mapping: { name: `ios-release-mapping-${head}` } },
    { mapping: { expired: true } },
    { run: { id: 8 } },
    { run: { head_sha: sha } },
    { run: { head_branch: "feature" } },
    { run: { event: "pull_request" } },
    { job: { head_sha: sha } },
    { job: { name: "build-archive" } },
    { upload: { name: `Verified iOS 1.2.1 (${build}) at ${sha}` } },
    { upload: { name: `Verified iOS ${version} (52) at ${sha}` } },
    { upload: { name: `Verified iOS ${version} (${build}) at ${head}` } },
    { upload: { conclusion: "skipped" } },
  ]) {
    assert.throws(
      () => releaseCommit(publisher(head, change), version, build),
      /No protected release/,
      JSON.stringify(change),
    );
  }
});

test("PRs accept only fresh, scope-matched receipts from the latest main dispatch and exact attempt", async () => {
  const repo = "okou-ai/okou";
  const now = Date.parse("2026-11-23T00:00:00Z");
  const scope = createHash("sha256").update("JP,US").digest("hex");
  const run = {
    id: 9,
    run_attempt: 2,
    head_branch: "main",
    head_sha: sha,
    event: "workflow_dispatch",
    head_repository: { full_name: repo },
    status: "completed",
    conclusion: "success",
    display_title: "Verify iOS app-store availability",
  };
  const read =
    (runs, age = 1) =>
    async (path) => {
      if (path.includes("workflows/")) return { workflow_runs: runs };
      assert.equal(path, "actions/runs/9/attempts/2/jobs?per_page=100");
      return {
        jobs: [
          {
            name: "verify",
            head_sha: sha,
            conclusion: "success",
            steps: [
              {
                name: `iOS availability receipt app-store ${version} ${build} ${sha} ${scope} 0 ${version}`,
                conclusion: "success",
                completed_at: new Date(now - age).toISOString(),
              },
            ],
          },
        ],
      };
    };
  assert.equal(
    (await readAvailability(read([run]), repo, { countries: "US,JP" }, now))[
      "app-store"
    ].commit,
    sha,
  );
  for (const [reader, regions] of [
    [read([{ ...run, conclusion: "failure" }, run]), "US,JP"],
    [read([{ ...run, status: "in_progress" }, run]), "US,JP"],
    [read([run]), "US"],
    [read([run], 86400000), "US,JP"],
    [read([{ ...run, head_branch: "feature" }]), "US,JP"],
  ])
    assert.deepEqual(
      await readAvailability(reader, repo, { countries: regions }, now),
      {},
    );
});

test("a TestFlight raise requires a live receipt for the full supported audience", async () => {
  const now = Date.parse("2026-11-23T12:00:00Z");
  const repository = "okou-ai/okou";
  const read = (expiry, audience) => async (path) =>
    path.includes("workflows/")
      ? {
          workflow_runs: [
            {
              id: 25,
              run_attempt: 1,
              head_branch: "main",
              event: "workflow_dispatch",
              head_sha: sha,
              head_repository: { full_name: repository },
              display_title: "Verify iOS testflight availability",
              conclusion: "success",
              status: "completed",
            },
          ],
        }
      : {
          jobs: [
            {
              name: "verify",
              head_sha: sha,
              conclusion: "success",
              steps: [
                {
                  name: `iOS availability receipt testflight ${version} ${build} ${sha} ${createHash("sha256").update(audience).digest("hex")} ${expiry} -`,
                  conclusion: "success",
                  completed_at: new Date(now - 1000).toISOString(),
                },
              ],
            },
          ],
        };
  const audience = JSON.stringify(["Internal", "Public Beta"]);
  const receipt = read(now + 1, audience);
  const expected = { testflight: { version, build, commit: sha } };
  assert.deepEqual(
    await readAvailability(receipt, repository, {}, now),
    expected,
  );
  assert.deepEqual(
    await readAvailability(read(now, audience), repository, {}, now),
    {},
  );
  for (const incomplete of [
    "Internal",
    JSON.stringify(["Internal", "Partners"]),
  ]) {
    assert.deepEqual(
      await readAvailability(read(now + 1, incomplete), repository, {}, now),
      {},
    );
  }
  const config = { externalGroups: "Public Beta\nPartners" };
  assert.deepEqual(
    await readAvailability(receipt, repository, config, now),
    {},
  );
  const extended = JSON.stringify(["Internal", "Partners", "Public Beta"]);
  assert.deepEqual(
    await readAvailability(read(now + 1, extended), repository, config, now),
    expected,
  );
});

test("internal-only builds cannot authorize a TestFlight upgrade", async () => {
  const internal = apple({
    buildAttrs: { buildAudienceType: "INTERNAL_ONLY" },
  });
  await assert.rejects(verifyDistribution(internal, beta), /external testing/);
});
