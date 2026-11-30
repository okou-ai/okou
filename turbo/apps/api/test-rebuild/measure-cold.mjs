// Measures each Run case of one API test file in isolation, as Ethan's
// 2026-11-30 tier rule requires: a fresh Vitest process per sample, only that
// case selected with -t, cold start included. Optionally adds a warm median
// from whole-file runs. Prints one TSV row per case with a suggested tier.
//
// Usage (from turbo/apps/api, PostgreSQL reachable through DATABASE_URL):
//   node test-rebuild/measure-cold.mjs <test file> [--runs N] [--hot N] [--only ID,...]
//
// Samples run with local timeout tiers. Use the 1000 ms tier for initial
// measurements; a local timeout indicates that the case needs a smaller Given.
import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join, relative, resolve } from "node:path";
import process from "node:process";

const apiDir = resolve(import.meta.dirname, "..");
const turboDir = resolve(apiDir, "../..");
const ts = createRequire(join(apiDir, "package.json"))("typescript");
const tiers = new Map([
  ["TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE", 400],
  ["TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE", 600],
  ["TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE", 800],
  ["TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE", 1000],
]);

const args = process.argv.slice(2);
const option = (name, fallback) => {
  const index = args.indexOf(name);
  if (index === -1) {
    return fallback;
  }
  const [value] = args.splice(index, 2).slice(1);
  return value;
};
const runs = Number(option("--runs", "3"));
const hot = Number(option("--hot", "0"));
const only = option("--only", "").split(",").filter(Boolean);
const [file] = args;
if (!file || !Number.isInteger(runs) || runs < 1) {
  process.stderr.write(
    "Usage: node test-rebuild/measure-cold.mjs <test file> [--runs N] [--hot N] [--only ID,...]\n",
  );
  process.exit(2);
}
const absolute = resolve(apiDir, file);
const fromTurbo = relative(turboDir, absolute);

/** Run cases: it()/test() whose options name one of the four legacy tiers. */
function runCases() {
  const text = readFileSync(absolute, "utf8");
  const source = ts.createSourceFile(
    absolute,
    text,
    ts.ScriptTarget.Latest,
    true,
  );
  const cases = [];
  const visit = (node) => {
    if (
      ts.isCallExpression(node) &&
      ["it", "test"].includes(node.expression.getText(source))
    ) {
      const [title, options] = node.arguments;
      const timeout =
        options && ts.isObjectLiteralExpression(options)
          ? options.properties.find((property) => {
              return property.name?.getText(source) === "timeout";
            })
          : undefined;
      const constant = timeout?.initializer?.getText(source);
      if (
        title &&
        (ts.isStringLiteral(title) ||
          ts.isNoSubstitutionTemplateLiteral(title)) &&
        tiers.has(constant)
      ) {
        cases.push({ title: title.text, tier: tiers.get(constant) });
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(source);
  return cases.filter((entry) => {
    return only.length === 0 || only.includes(entry.title.split(" ")[0]);
  });
}

const escape = (value) => {
  return value.replaceAll(/[$()*+.?[\\\]^{|}]/gu, String.raw`\$&`);
};

/** One fresh Vitest process; returns [{ title, status, duration }] in order. */
function vitest(extra) {
  const directory = mkdtempSync(join(tmpdir(), "measure-cold-"));
  const output = join(directory, "report.json");
  const env = { ...process.env };
  delete env.CI;
  try {
    spawnSync(
      "pnpm",
      [
        "vitest",
        "run",
        "--project=api",
        "--maxWorkers=1",
        "--reporter=json",
        `--outputFile=${output}`,
        fromTurbo,
        ...extra,
      ],
      {
        cwd: turboDir,
        env,
        stdio: "ignore",
      },
    );
    const report = JSON.parse(readFileSync(output, "utf8"));
    return report.testResults.flatMap((result) => {
      return result.assertionResults
        .filter((entry) => {
          return entry.status !== "skipped" && entry.status !== "pending";
        })
        .map((entry) => {
          return {
            title: entry.title,
            status: entry.status,
            duration: entry.duration ?? 0,
          };
        });
    });
  } catch {
    return [];
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

const median = (values) => {
  if (values.length === 0) {
    return Number.NaN;
  }
  const sorted = [...values].sort((a, b) => {
    return a - b;
  });
  const middle = Math.floor(sorted.length / 2);
  return sorted.length % 2
    ? sorted[middle]
    : (sorted[middle - 1] + sorted[middle]) / 2;
};
const ms = (value) => {
  return Number.isNaN(value) ? "-" : value.toFixed(1);
};

const cases = runCases();
const warm = new Map();
for (let round = 0; round < hot; round += 1) {
  const results = vitest([]);
  for (const entry of results.slice(1)) {
    warm.set(entry.title, [...(warm.get(entry.title) ?? []), entry.duration]);
  }
}

process.stdout.write(
  `case\tcurrent_tier\tcold_samples\tcold_median\tcold_max\twarm_median\tsuggested\tfailures\n`,
);
for (const entry of cases) {
  const samples = [];
  let failures = 0;
  for (let round = 0; round < runs; round += 1) {
    const [result] = vitest(["-t", escape(entry.title)]).filter((row) => {
      return row.title === entry.title;
    });
    if (!result || result.status !== "passed") {
      failures += 1;
    }
    if (result) {
      samples.push(result.duration);
    }
  }
  const cold = median(samples);
  const coldMax = samples.length ? Math.max(...samples) : Number.NaN;
  const fittingTier = [...tiers.values()].find((tier) => {
    return coldMax <= tier;
  });
  const suggested =
    failures > 0 ? "check-failures" : (fittingTier ?? "split-or-slow-setup");
  process.stdout.write(
    [
      entry.title.split(" ")[0] +
        (entry.title.match(/ \(\d+\/\d+\)/u)?.[0] ?? ""),
      entry.tier,
      samples.map(ms).join(","),
      ms(cold),
      ms(coldMax),
      ms(median(warm.get(entry.title) ?? [])),
      suggested,
      failures,
    ].join("\t") + "\n",
  );
}
