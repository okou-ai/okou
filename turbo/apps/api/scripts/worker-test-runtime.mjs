import { resolve } from "node:path";
import { build } from "esbuild";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { workerBuildOptions } from "./worker-build-options.mjs";

export async function compileTestWorker(contents) {
  const apiRoot = resolve(import.meta.dirname, "..");
  const { outputFiles } = await build({
    ...workerBuildOptions(apiRoot),
    outfile: resolve(apiRoot, "dist-worker/worker.js"),
    write: false,
    stdin: { resolveDir: apiRoot, contents },
  });
  const modules = workerModules(outputFiles);
  return function createTestWorker(options) {
    return new Miniflare(
      convertV4MiniflareOptions({
        name: "user-export",
        compatibilityDate: "2026-09-02",
        compatibilityFlags: ["nodejs_compat", "global_fetch_strictly_public"],
        cf: false,
        telemetry: { enabled: false },
        modulesRoot: resolve(apiRoot, "dist-worker"),
        modules,
        ...options,
      }),
    );
  };
}

function workerModules(files) {
  const scripts = [];
  const wasm = [];
  for (const { path, contents } of files) {
    if (path.endsWith(".js")) {
      scripts.push({ type: "ESModule", path, contents });
    } else if (path.endsWith(".wasm")) {
      wasm.push({ type: "CompiledWasm", path, contents });
    }
  }
  // Miniflare treats the first module as the entry point.
  return [...scripts, ...wasm];
}
