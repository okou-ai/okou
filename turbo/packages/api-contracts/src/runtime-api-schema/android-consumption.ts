import { readdir, readFile } from "node:fs/promises";
import { join, relative } from "node:path";
import {
  checkGeneratedKotlin,
  generatedKotlinRelativeDirectory,
  renderKotlinProductionFiles,
} from "../kotlin-bindings/generate";
import { kotlinTokens } from "../kotlin-bindings/source-tokens";

const ALWAYS_SKIPPED_ANDROID_DIRECTORIES = new Set(["build", "node_modules"]);
const ROOT_SKIPPED_ANDROID_DIRECTORIES = new Set([
  "design",
  "gradle",
  "screenshots",
  "scripts",
]);

interface AndroidConsumptionFinding {
  readonly file: string;
  readonly line: number;
  readonly problem: string;
}

export async function checkAndroidConsumption(
  root: string,
): Promise<readonly AndroidConsumptionFinding[]> {
  const production = renderKotlinProductionFiles();
  const findings: AndroidConsumptionFinding[] = (
    await checkGeneratedKotlin(root)
  ).map((problem) => {
    const reportedPath = problem.split(": ", 1)[0];
    return {
      file:
        reportedPath && production.has(reportedPath)
          ? reportedPath
          : generatedKotlinRelativeDirectory,
      line: 1,
      problem,
    };
  });
  const generated = new Set(
    [...production.keys()].filter((file) => {
      return file.endsWith(".kt");
    }),
  );
  const files: string[] = [];
  for (const moduleSources of await androidModuleSourceDirectories(
    join(root, "android"),
  )) {
    for (const sourceSet of await readdir(moduleSources, {
      withFileTypes: true,
    })) {
      if (
        !sourceSet.isDirectory() ||
        // Gradle registers sharedTest/kotlin and testFixtures/kotlin only for tests.
        ["test", "androidTest", "sharedTest", "testFixtures"].includes(
          sourceSet.name,
        )
      )
        continue;
      const directory = join(moduleSources, sourceSet.name);
      for (const source of await readdir(directory, { withFileTypes: true })) {
        if (source.isDirectory() && ["kotlin", "java"].includes(source.name)) {
          files.push(...(await kotlinFiles(join(directory, source.name))));
        }
      }
    }
  }
  files.sort();
  for (const path of files) {
    const file = relative(root, path).replaceAll("\\", "/");
    if (generated.has(file)) continue;
    const source = await readFile(path, "utf8");
    const tokens = kotlinTokens(source);
    for (const [index, token] of tokens.entries()) {
      const qualified = tokens
        .slice(index, index + 4)
        .map((item) => {
          return item.text;
        })
        .join("");
      if (
        qualified === "retrofit2.http." ||
        (token.string && /^"(?:""|)\/api\//u.test(token.text))
      ) {
        findings.push({
          file,
          line: source.slice(0, token.offset).split("\n").length,
          problem:
            "Declare first-party API methods/paths in kotlin-bindings/bindings.ts and regenerate; manual Retrofit declarations/raw API paths are not inventoried.",
        });
      }
    }
  }
  return findings;
}

async function androidModuleSourceDirectories(
  directory: string,
  isAndroidRoot = true,
): Promise<string[]> {
  const directories: string[] = [];
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    if (
      !entry.isDirectory() ||
      entry.name.startsWith(".") ||
      ALWAYS_SKIPPED_ANDROID_DIRECTORIES.has(entry.name) ||
      (isAndroidRoot && ROOT_SKIPPED_ANDROID_DIRECTORIES.has(entry.name))
    ) {
      continue;
    }
    const path = join(directory, entry.name);
    if (entry.name === "src") {
      directories.push(path);
    } else {
      directories.push(...(await androidModuleSourceDirectories(path, false)));
    }
  }
  return directories.sort();
}

async function kotlinFiles(directory: string): Promise<string[]> {
  const files: string[] = [];
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      files.push(...(await kotlinFiles(path)));
    } else if (entry.name.endsWith(".kt")) files.push(path);
  }
  return files.sort();
}
