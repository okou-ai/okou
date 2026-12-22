import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";

import {
  isWaitUntilSource,
  type WaitUntilSites,
} from "../packages/eslint-rules/src/api/wait-until-policy.ts";
import { scanWaitUntilSources } from "../packages/eslint-rules/src/api/wait-until-scan.ts";

const repo = execFileSync("git", ["rev-parse", "--show-toplevel"], {
  encoding: "utf8",
}).trim();
const api = "turbo/apps/api/";
const root = resolve(repo, api);
const ledger = "turbo/wait-until-baseline.json";

function git(...args: string[]): string {
  return execFileSync("git", args, {
    cwd: repo,
    encoding: "utf8",
    maxBuffer: 32 * 1024 * 1024,
  });
}

function parseBaseline(text: string): WaitUntilSites {
  const data = JSON.parse(text);
  if (
    data?.version !== 1 ||
    !data.sites ||
    typeof data.sites !== "object" ||
    Array.isArray(data.sites) ||
    Object.keys(data).length !== 2
  )
    throw new Error(`Invalid ${ledger}`);
  for (const [file, entries] of Object.entries(data.sites)) {
    if (
      !Array.isArray(entries) ||
      !entries.length ||
      entries.some((entry) => typeof entry !== "string") ||
      new Set(entries).size !== entries.length
    )
      throw new Error(`Invalid or duplicate waitUntil entries in ${file}`);
  }
  return data.sites;
}

function requireSubset(
  sites: WaitUntilSites,
  allowed: WaitUntilSites,
  error: string,
): void {
  for (const [file, keys] of Object.entries(sites)) {
    const remaining = new Set(allowed[file]);
    for (const key of keys) {
      if (!remaining.delete(key)) throw new Error(`${error}: ${file} (${key})`);
    }
  }
}

const [base, ...extra] = process.argv.slice(2);
if (!base || extra.length || !/^[a-f0-9]{40}$/u.test(base))
  throw new Error(
    "Usage: tsx scripts/check-wait-until.mts <full-base-main-sha>",
  );
git("cat-file", "-e", `${base}^{commit}`);
const current = parseBaseline(readFileSync(resolve(repo, ledger), "utf8"));
const files = git(
  "ls-files",
  "-z",
  "--cached",
  "--others",
  "--exclude-standard",
  "--",
  api,
)
  .split("\0")
  .map((path) => path.slice(api.length))
  .filter((file) => isWaitUntilSource(file) && existsSync(resolve(root, file)));
const actual = await scanWaitUntilSources(root, [...new Set(files)], (file) =>
  readFileSync(resolve(root, file), "utf8"),
);
requireSubset(actual, current, "Unregistered or repeated waitUntil usage");
requireSubset(current, actual, "Remove obsolete waitUntil entry");

let original: WaitUntilSites;
if (git("ls-tree", "--name-only", base, "--", ledger).trim() === ledger) {
  original = parseBaseline(git("show", `${base}:${ledger}`));
} else {
  if (
    git(
      "ls-tree",
      "--name-only",
      base,
      "--",
      "turbo/scripts/check-wait-until.mts",
    ).trim()
  )
    throw new Error("Missing waitUntil baseline on enforced base/main");
  // On activation, only files still claiming an exemption can need a match.
  // Read those paths from the base commit, never from the proposed ledger.
  const paths = new Set(
    git("ls-tree", "-rz", "--name-only", base, "--", api).split("\0"),
  );
  const retained = Object.keys(actual).filter((file) => paths.has(api + file));
  original = await scanWaitUntilSources(root, retained, (file) =>
    git("show", `${base}:${api}${file}`),
  );
}
requireSubset(current, original, "The waitUntil baseline is deletion-only");
console.log(
  `API waitUntil policy passed: ${Object.values(current).flat().length} legacy sites in ${Object.keys(current).length} files.`,
);
