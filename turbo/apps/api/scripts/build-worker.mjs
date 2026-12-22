import { mkdir, rm, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import process from "node:process";
import {
  bundleApnsTransport,
  bundleTaskWorkflow,
  bundleWorker,
} from "./worker-modules.mjs";
import { workerSchemas } from "./worker-schemas.mjs";
import { builtins } from "./worker-build-options.mjs";

const apiRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const outputDirectory = resolve(apiRoot, "dist-worker");

// Replace image, native PostgreSQL and React email operations unsupported by Workers.
// All routes still come from the production app imported by src/worker.ts.
await rm(outputDirectory, { recursive: true, force: true });
await mkdir(outputDirectory, { recursive: true });

try {
  const result = await bundleWorker(apiRoot, [workerSchemas]);

  // A no-bundle deployment cannot resolve third-party packages at runtime.
  // Permit only emitted sibling ESMs, Workers natives and Node builtins.
  const unresolvedDependencies = new Set();
  for (const output of Object.values(result.metafile.outputs)) {
    for (const dependency of output.imports) {
      if (
        dependency.external &&
        !(
          dependency.kind === "require-call" &&
          /^\.\/[\w-]+\.js$/.test(dependency.path) &&
          Object.hasOwn(
            result.metafile.outputs,
            "dist-worker/" + dependency.path.slice(2),
          )
        ) &&
        !dependency.path.startsWith("cloudflare:") &&
        !builtins.has(dependency.path.replace(/^node:/, ""))
      ) {
        unresolvedDependencies.add(dependency.path);
      }
    }
  }
  if (unresolvedDependencies.size > 0) {
    throw new Error(
      `Unbundled dependencies ${[...unresolvedDependencies].join(", ")} are not emitted modules, Workers native modules or Node builtins. Resolve these Worker compatibility blockers before deploying.`,
    );
  }

  const apns = await bundleApnsTransport(apiRoot);
  const tasks = await bundleTaskWorkflow(apiRoot);
  for (const output of [
    ...result.outputFiles,
    ...apns.outputFiles,
    ...tasks.outputFiles,
  ]) {
    await writeFile(output.path, output.contents);
  }
  await writeFile(
    resolve(outputDirectory, "metafile.json"),
    `${JSON.stringify(result.metafile, null, 2)}\n`,
  );
  process.stdout.write("Built full API Worker: dist-worker/worker.js\n");
} catch (error) {
  // Never leave a stale artifact that CI could deploy after a failed build.
  await rm(outputDirectory, { recursive: true, force: true });
  throw error;
}
