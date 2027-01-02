import { execFileSync } from "node:child_process";

// Use the same compiler and glob rules as the checks that follow.
function project(config) {
  return JSON.parse(
    execFileSync("tsc", ["-p", config, "--showConfig"], { encoding: "utf8" }),
  );
}

// Signals own the shared declarations, the picker dependency cycle and the
// math renderer that needs the Markdown pipeline's hast augmentation.
// The remaining views and the routes that mount them consume declarations.
function checkTypecheckRoots() {
  const expected = new Set(project("tsconfig.json").files);
  expected.add("./src/i18n/locales/en-US/common.json");

  const signals = project("tsconfig.signals.json");
  const production = project("tsconfig.production.json");
  const tests = project("tsconfig.tests.json");

  for (const { files } of [signals, production, tests]) {
    for (const file of files) {
      if (!expected.delete(file)) {
        throw new Error(`Duplicate or unexpected type-check root: ${file}`);
      }
    }
  }
  if (expected.size > 0) {
    throw new Error(`Missing type-check roots: ${[...expected].join(", ")}`);
  }

  for (const file of signals.files) {
    if (file.endsWith(".d.ts")) {
      for (const { compilerOptions } of [production, tests]) {
        if (!compilerOptions.types.includes(file)) {
          throw new Error(`Missing shared declaration: ${file}`);
        }
      }
    }
  }
}

checkTypecheckRoots();
