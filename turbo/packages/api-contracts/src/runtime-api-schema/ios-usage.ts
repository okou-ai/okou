import { mkdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { scanIosConsumption } from "./ios-consumption";
import usage435 from "./ios-build-435-usage.json" with { type: "json" };
import { readIosSubmission } from "./ios-submission";
import { assertUniqueRuntimeApiRoutes } from "./schema";

async function scanBuild(root: string, manifest: string) {
  const { build, snapshot } = await readIosSubmission(manifest);
  assertUniqueRuntimeApiRoutes(snapshot.routes);
  const { findings, routes } = await scanIosConsumption(
    join(root, build.commit),
    snapshot.routes,
  );
  if (findings.length) {
    throw new Error(
      findings
        .map(({ file, line, problem }) => {
          return `${build.commit} ${file}:${line} ${problem}`;
        })
        .join("\n"),
    );
  }

  const referenced = new Map<string, string>();
  const unreferenced = new Set<string>();
  for (const { method, path, locations } of routes) {
    const key = `${method} ${path}`;
    const first = locations[0];
    if (first) referenced.set(key, `${first.file}:${first.line}`);
    else unreferenced.add(key);
  }
  if (!referenced.size) {
    throw new Error(`No Swift API references found at ${build.commit}.`);
  }

  // Check the scanner against the release report without excluding any routes.
  if (
    build.commit === usage435.commit &&
    build.version === usage435.version &&
    build.build === usage435.build
  ) {
    const audit = usage435.unreferencedRoutes;
    const differences = [...new Set([...audit, ...unreferenced])].filter(
      (key) => {
        return audit.includes(key) !== unreferenced.has(key);
      },
    );
    if (differences.length || audit.length !== unreferenced.size) {
      throw new Error(
        `Swift references disagree with the reviewed audit for iOS build ${build.build}. ${differences.join(", ")}`,
      );
    }
  }
  return { build, routes, referenced, unreferenced };
}

function section(
  title: string,
  keys: string[],
  sources?: ReadonlyMap<string, string>,
): string {
  return [
    `### ${title} (${keys.length})`,
    ...keys.map((key) => {
      const source = sources?.get(key);
      return source ? `- \`${key}\` in \`${source}\`` : `- \`${key}\``;
    }),
  ].join("\n");
}

/** Source evidence for review only. The compatibility gate never reads this report. */
export async function reportIosUsage(
  root: string,
  current: string,
  against: string,
  out: string,
) {
  const { build, routes, referenced, unreferenced } = await scanBuild(
    root,
    current,
  );
  const previous = await scanBuild(root, against);
  const added = [...referenced.keys()]
    .filter((key) => {
      return !previous.referenced.has(key) && !previous.unreferenced.has(key);
    })
    .sort();
  const restored = [...referenced.keys()]
    .filter((key) => {
      return previous.unreferenced.has(key);
    })
    .sort();
  const stopped = [...previous.referenced.keys()]
    .filter((key) => {
      return !referenced.has(key);
    })
    .sort();
  const report = {
    build,
    against: previous.build,
    routes,
    changes: { added, restored, stopped },
  };
  const summary = [
    `## iOS API references for ${build.version} (${build.build}) at \`${build.commit}\``,
    `Compared with ${previous.build.version} (${previous.build.build}) at \`${previous.build.commit}\`.`,
    `Swift references ${referenced.size} of ${routes.length} registered routes. Review missing references manually. This report does not change compatibility protection.`,
    section("Newly registered and referenced", added, referenced),
    section("Previously unreferenced, now referenced", restored, referenced),
    section(
      "No longer referenced, showing previous call sites",
      stopped,
      previous.referenced,
    ),
    section(
      "All registrations without a Swift reference",
      [...unreferenced].sort(),
    ),
  ].join("\n\n");
  await mkdir(out, { recursive: true });
  await writeFile(
    join(out, "usage.json"),
    `${JSON.stringify(report, null, 2)}\n`,
  );
  await writeFile(join(out, "summary.md"), `${summary}\n`);
}
