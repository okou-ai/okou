import { execFileSync } from "node:child_process";
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";
import {
  availabilityScope,
  testFlightGroups,
} from "../../.github/scripts/checks/read-ios-availability.mjs";
import { appleClientFromEnvironment, required } from "./testflight.mjs";

const appId = "6815550027";
const bundleId = "ai.okou.ios";

function one(resources, description) {
  if (resources.length !== 1)
    throw new Error(`Expected exactly one ${description}`);
  return resources[0];
}

function releasePushes(read, head) {
  const { workflow_runs: runs } = read(
    `actions/workflows/release-please.yml/runs?branch=main&event=push&head_sha=${head}&per_page=100`,
  );
  return runs.filter(
    (run) =>
      run.head_branch === "main" &&
      run.event === "push" &&
      run.head_sha === head,
  );
}

// A merge queue push can end after the release commit. The archive mapping
// locates that push, but it is written before upload and cannot prove success.
function publishingRuns(read, sha) {
  const runs = releasePushes(read, sha);
  if (runs.length) return runs;

  const name = `ios-release-mapping-${sha}`;
  const { artifacts } = read(`actions/artifacts?name=${name}&per_page=100`);
  for (const artifact of artifacts) {
    const source = artifact.workflow_run;
    if (
      artifact.name !== name ||
      artifact.expired ||
      source?.head_branch !== "main"
    )
      continue;
    const run = releasePushes(read, source.head_sha).find(
      (candidate) => candidate.id === source.id,
    );
    if (run) runs.push(run);
  }
  return runs;
}

// A tag alone cannot distinguish multiple uploads of one version.
export function releaseCommit(read, version, build) {
  const tag = read(`git/ref/tags/ios-v${version}`).object;
  if (tag.type !== "commit" || !/^[0-9a-f]{40}$/u.test(tag.sha)) {
    throw new Error("Expected an iOS release tag pointing to a commit");
  }
  const marker = `Verified iOS ${version} (${build}) at ${tag.sha}`;
  for (const run of publishingRuns(read, tag.sha)) {
    const jobs = read(
      `actions/runs/${run.id}/jobs?filter=all&per_page=100`,
      true,
    );
    if (
      jobs.some(
        (job) =>
          job.name === "publish-ios-testflight" &&
          job.head_sha === run.head_sha &&
          job.steps?.some(
            (step) => step.name === marker && step.conclusion === "success",
          ),
      )
    ) {
      return tag.sha;
    }
  }
  throw new Error(
    "No protected release verification matches this exact version and build",
  );
}

function publishedReleaseCommit(version, build) {
  const prefix = `repos/${required("GITHUB_REPOSITORY")}/`;
  const read = (path, paginate) => {
    const raw = execFileSync(
      "gh",
      ["api", ...(paginate ? ["--paginate", "--slurp"] : []), prefix + path],
      { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 },
    );
    const data = JSON.parse(raw);
    return paginate ? data.flatMap((page) => page.jobs) : data;
  };
  return releaseCommit(read, version, build);
}

export function storefronts(value) {
  const countries = value
    .split(",")
    .map((country) => country.trim().toUpperCase())
    .sort();
  if (
    countries.some((country) => !/^[A-Z]{2}$/u.test(country)) ||
    new Set(countries).size !== countries.length
  ) {
    throw new Error(
      "Configure IOS_APP_STORE_STOREFRONTS with unique two-letter countries",
    );
  }
  return countries;
}

async function catalog(country) {
  const url = new URL("https://itunes.apple.com/lookup");
  url.search = new URLSearchParams({ id: appId, country, entity: "software" });
  const response = await fetch(url, {
    signal: AbortSignal.timeout(30_000),
  });
  if (!response.ok)
    throw new Error(`App Store lookup for ${country}: HTTP ${response.status}`);
  return response.json();
}

const marketingVersion = /^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}$/u;
function checkBuild(version, build) {
  if (
    typeof version !== "string" ||
    !marketingVersion.test(version) ||
    typeof build !== "string" ||
    !/^[1-9]\d{0,3}$/u.test(build)
  ) {
    throw new Error(
      "Supply a stable marketing version and an integer Apple build number",
    );
  }
}
const numericVersions = new Intl.Collator("en", { numeric: true });

// App Store Connect uses three-letter territory IDs, the public catalog uses two.
function appleTerritoryCodes() {
  const countries = JSON.parse(
    readFileSync("/usr/share/iso-codes/json/iso_3166-1.json", "utf8"),
  )["3166-1"];
  return new Map(countries.map((entry) => [entry.alpha_2, entry.alpha_3]));
}

async function publicVersion(
  client,
  regions,
  codes,
  lookup,
  version,
  replaced,
) {
  const availability = (
    await client.request(`/v1/apps/${appId}/appAvailabilityV2`)
  ).data;
  const territories = await client.list(
    `/v2/appAvailabilities/${availability.id}/territoryAvailabilities?${new URLSearchParams({ include: "territory", "fields[territoryAvailabilities]": "territory,available,contentStatuses", limit: "200" })}`,
  );
  let published;
  for (const country of regions) {
    // Kosovo's Apple codes are outside ISO 3166-1.
    const id = country === "XK" ? "XKS" : codes.get(country);
    const status =
      id &&
      territories.find((item) => item.relationships?.territory?.data?.id === id)
        ?.attributes;
    if (
      status?.available !== true ||
      status.contentStatuses?.length !== 1 ||
      status.contentStatuses[0] !== "AVAILABLE"
    ) {
      throw new Error(
        `Storefront ${country} is not available for download in App Store Connect`,
      );
    }
    const product = (await lookup(country)).results.find(
      (entry) =>
        String(entry.trackId) === appId &&
        entry.bundleId === bundleId &&
        entry.kind === "software",
    );
    const live = product?.version;
    if (
      !marketingVersion.test(live ?? "") ||
      (replaced
        ? numericVersions.compare(live, version) <= 0
        : live !== version) ||
      (published !== undefined && live !== published)
    ) {
      throw new Error(
        `Storefront ${country} serves ${live ?? "no Okou app"}; expected a consistent public replacement for ${version}`,
      );
    }
    published = live;
  }
  return published;
}

export async function verifyDistribution(
  client,
  {
    channel,
    version,
    build,
    countries,
    territoryCodes,
    internalGroup,
    externalGroups,
  },
  lookup = catalog,
) {
  const app = one(
    await client.list(
      `/v1/apps?${new URLSearchParams({ "filter[bundleId]": bundleId })}`,
    ),
    "Okou app",
  );
  if (app.id !== appId) throw new Error("Unexpected App Store Connect app ID");
  if (channel === "app-store") {
    const release = one(
      await client.list(
        `/v1/apps/${appId}/appStoreVersions?${new URLSearchParams({ "filter[versionString]": version, "filter[platform]": "IOS" })}`,
      ),
      "iOS App Store version",
    );
    const state =
      release.attributes.appVersionState ?? release.attributes.appStoreState;
    const replaced = state === "REPLACED_WITH_NEW_VERSION";
    if (
      !replaced &&
      !["READY_FOR_DISTRIBUTION", "READY_FOR_SALE"].includes(state)
    ) {
      throw new Error(`App Store version is not publicly released: ${state}`);
    }
    const selected = (
      await client.request(`/v1/appStoreVersions/${release.id}/build`)
    ).data;
    if (
      selected?.attributes.version !== build ||
      selected.attributes.processingState !== "VALID"
    ) {
      throw new Error("App Store release does not use this valid build");
    }
    const regions = storefronts(countries);
    const publishedVersion = await publicVersion(
      client,
      regions,
      territoryCodes ?? appleTerritoryCodes(),
      lookup,
      version,
      replaced,
    );
    return {
      storefronts: regions,
      appleBuildId: selected.id,
      publishedVersion,
    };
  }

  const supported = testFlightGroups(externalGroups);
  if (channel !== "testflight" || internalGroup !== supported[0])
    throw new Error(
      `A TestFlight check requires the internal group ${supported[0]}`,
    );
  const uploaded = one(
    await client.list(
      `/v1/builds?${new URLSearchParams({ "filter[app]": appId, "filter[version]": build, "filter[preReleaseVersion.version]": version, "filter[preReleaseVersion.platform]": "IOS", "fields[builds]": "version,expired,expirationDate,processingState,buildAudienceType" })}`,
    ),
    "iOS TestFlight build",
  );
  const {
    version: buildNumber,
    processingState,
    expired,
    expirationDate,
  } = uploaded.attributes;
  if (
    buildNumber !== build ||
    expired !== false ||
    processingState !== "VALID" ||
    !(Date.parse(expirationDate) > Date.now())
  ) {
    throw new Error("TestFlight build is invalid or expired");
  }
  if (uploaded.attributes.buildAudienceType !== "APP_STORE_ELIGIBLE") {
    throw new Error("TestFlight build is not eligible for external testing");
  }
  const detail = (
    await client.request(`/v1/builds/${uploaded.id}/buildBetaDetail`)
  ).data.attributes;
  const groups = await client.list(`/v1/apps/${appId}/betaGroups?limit=200`);
  for (const [index, name] of supported.entries()) {
    const group = one(
      groups.filter((entry) => entry.attributes.name === name),
      `TestFlight group named ${name}`,
    );
    const internal = index === 0;
    const state = internal
      ? detail.internalBuildState
      : detail.externalBuildState;
    if (
      group.attributes.isInternalGroup !== internal ||
      state !== "IN_BETA_TESTING"
    ) {
      throw new Error(`Build is not in testing for group ${name}`);
    }
    const members = await client.list(
      `/v1/betaGroups/${group.id}/relationships/builds?limit=200`,
    );
    if (!members.some((entry) => entry.id === uploaded.id))
      throw new Error(`Build is unavailable to ${name}`);
  }
  return {
    expiresAt: expirationDate,
    appleBuildId: uploaded.id,
    groups: supported,
  };
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    const version = required("IOS_VERSION");
    const build = required("IOS_BUILD_NUMBER");
    const channel = required("IOS_CHANNEL");
    checkBuild(version, build);
    const commit = publishedReleaseCommit(version, build);
    const availability = await verifyDistribution(
      appleClientFromEnvironment(),
      {
        channel,
        version,
        build,
        countries: process.env.IOS_APP_STORE_STOREFRONTS ?? "",
        internalGroup: process.env.IOS_INTERNAL_GROUP_NAME,
        externalGroups: process.env.IOS_EXTERNAL_GROUP_NAMES,
      },
    );
    const receipt = {
      appId,
      platform: "IOS",
      channel,
      version,
      build,
      commit,
      ...availability,
      verifiedAt: new Date().toISOString(),
    };
    writeFileSync(
      required("IOS_AVAILABILITY_OUTPUT"),
      JSON.stringify(receipt) + "\n",
    );
    const scope = availabilityScope(availability);
    const expiry =
      channel === "testflight" ? Date.parse(availability.expiresAt) : 0;
    appendFileSync(
      required("GITHUB_OUTPUT"),
      `identity=${channel} ${version} ${build} ${commit} ${scope} ${expiry} ${availability.publishedVersion ?? "-"}\n`,
    );
    console.log(JSON.stringify(receipt));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
