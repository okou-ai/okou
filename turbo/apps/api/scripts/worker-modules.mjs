import { relative } from "node:path";
import { build } from "esbuild";
import { workerBuildOptions } from "./worker-build-options.mjs";

const modules = new Map([
  ["@slack/web-api", ["slack.js", "{ WebClient }"]],
  ["yjs", ["yjs.js", "*"]],
  ["archiver", ["archiver.js", "{ ZipArchive }"]],
]);

// Keep stack-capturing SDK initializers in smaller scripts. These are static
// imports in the same isolate, including during startup. Resolve from each
// actual importer (in particular, core owns the yjs dependency).
export async function bundleWorker(apiRoot, plugins = []) {
  const entries = new Map();
  const options = {
    absWorkingDir: apiRoot,
    ...workerBuildOptions(apiRoot),
    sourcemap: true,
    metafile: true,
    write: false,
  };
  const sdk = {
    name: "worker-sdk",
    setup(builder) {
      builder.onResolve(
        { filter: /^(@slack\/web-api|yjs|archiver)$/ },
        async (args) => {
          if (args.pluginData === sdk) {
            return;
          }
          const [name] = modules.get(args.path);
          const { path, errors } = await builder.resolve(args.path, {
            kind: args.kind,
            resolveDir: args.resolveDir,
            pluginData: sdk,
          });
          if (errors.length) {
            return { errors };
          }
          if (
            args.kind !== "import-statement" ||
            (entries.has(name) && entries.get(name) !== path)
          ) {
            throw new Error(`Expected one static resolution for ${args.path}`);
          }
          entries.set(name, path);
          return { path: "./" + name, external: true };
        },
      );
    },
  };
  const main = await build({
    ...options,
    entryPoints: ["src/worker.ts"],
    outfile: "dist-worker/worker.js",
    plugins: [...options.plugins, ...plugins, sdk],
  });
  for (const [name, bindings] of modules.values()) {
    const path = entries.get(name);
    if (!path) {
      throw new Error(`Missing Worker import for ${name}`);
    }
    const specifier = "./" + relative(apiRoot, path).replaceAll("\\", "/");
    const part = await build({
      ...options,
      stdin: {
        sourcefile: "entry-" + name,
        resolveDir: apiRoot,
        contents: `export ${bindings} from ${JSON.stringify(specifier)};`,
      },
      outfile: "dist-worker/" + name,
    });
    main.outputFiles.push(...part.outputFiles);
    Object.assign(main.metafile.inputs, part.metafile.inputs);
    Object.assign(main.metafile.outputs, part.metafile.outputs);
  }
  return main;
}
