import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { setTimeout as sleep } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { isDeepStrictEqual } from "node:util";
import { nativeConnectorAuthorizationResponse } from "../../turbo/apps/app-worker/src/native-connector-authorization.js";
import { required } from "./testflight.mjs";

const association =
  "https://app.okou.ai/.well-known/apple-app-site-association";
const apple = "https://app-site-association.cdn-apple.com/a/v1/app.okou.ai";
const api = "https://api.okou.ai/api/build-info";
const commit = /^[a-f0-9]{40}$/u;

async function get(url, headers, redirect = "error") {
  const response = await fetch(url, {
    headers,
    redirect,
    signal: AbortSignal.timeout(30_000),
  });
  if (!response.ok) throw new Error(`GET ${url}: HTTP ${response.status}`);
  return response;
}

// The production schema is a mutable release. Only trust its contracts for
// the revision actually serving requests, and pin the download to that asset.
async function supportsIOS(serving, candidate, github) {
  const releases = `https://api.github.com/repos/${github.repository}/releases`;
  const authorization = `Bearer ${github.token}`;
  const metadata = await get(`${releases}/tags/runtime-api-schema-prod`, {
    authorization,
  });
  const { body, assets } = await metadata.json();
  if (!body.split(/\r?\n/u).includes(`Commit: ${serving}`)) return false;
  const asset = assets.find(({ name }) => name === "current.json");
  if (!Number.isSafeInteger(asset?.id)) return false;
  const response = await get(
    `${releases}/assets/${asset.id}`,
    { authorization, accept: "application/octet-stream" },
    "follow",
  );
  const bytes = Buffer.from(await response.arrayBuffer());
  if (
    asset.digest !==
    `sha256:${createHash("sha256").update(bytes).digest("hex")}`
  )
    throw new Error("Production API schema digest mismatch");
  const current = JSON.parse(bytes);
  return (
    current.schemaFormatVersion === candidate.schemaFormatVersion &&
    isDeepStrictEqual(
      current.routes.filter((route) => route.owner === "ios"),
      candidate.routes.filter((route) => route.owner === "ios"),
    )
  );
}

export async function waitForReadiness(
  candidate,
  target,
  github,
  { pollMs = 20_000, timeoutMs = 20 * 60_000 } = {},
) {
  if (
    !commit.test(target) ||
    !candidate.routes.some((route) => route.owner === "ios")
  )
    throw new Error("Missing iOS release target or API contracts");

  // Use the release's actual Worker response, including path and query rules.
  const expected = await nativeConnectorAuthorizationResponse(
    new Request(association),
    new URL(association),
  ).json();
  const deadline = Date.now() + timeoutMs;
  let checked;
  let compatible;
  while (true) {
    const [info, origin, cdn] = await Promise.all(
      [api, association, apple].map(async (url) =>
        (await get(url, { "cache-control": "no-cache" })).json(),
      ),
    );
    const serving = info.commitSha;
    if (!commit.test(serving)) throw new Error("Missing production API commit");
    if (serving !== checked) {
      compatible =
        serving === target || (await supportsIOS(serving, candidate, github));
      checked = serving;
    }
    const pending = [];
    if (!compatible) pending.push("iOS API contracts");
    if (!isDeepStrictEqual(origin, expected))
      pending.push("App Worker association");
    if (!isDeepStrictEqual(cdn, expected))
      pending.push("Apple CDN association");
    if (!pending.length) {
      console.log(`iOS release ${target} ready with serving API ${serving}`);
      return;
    }
    const remaining = deadline - Date.now();
    if (remaining <= 0)
      throw new Error(`Timed out waiting for ${pending.join(", ")}`);
    console.log(`Waiting for ${pending.join(", ")}`);
    await sleep(Math.min(pollMs, remaining));
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  await waitForReadiness(
    JSON.parse(readFileSync(process.argv[2], "utf8")),
    required("RELEASE_TARGET"),
    { repository: required("GITHUB_REPOSITORY"), token: required("GH_TOKEN") },
  );
}
