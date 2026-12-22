import { relative } from "node:path";
import { build } from "esbuild";
import { workerBuildOptions } from "./worker-build-options.mjs";

const modules = new Map([
  ["@slack/web-api", ["slack.js", "{ WebClient }"]],
  ["yjs", ["yjs.js", "*"]],
  ["archiver", ["archiver.js", "{ ZipArchive }"]],
]);

// esbuild keeps named and namespace imports live when it wraps these
// CommonJS getters. Require the sibling ESM only on first property access.
// This preserves synchronous Slack client construction and draft editing.
function lazyExports(name, keys) {
  return `
    let sdk;
    for (const key of ${JSON.stringify(keys)}) {
      Object.defineProperty(exports, key, {
        enumerable: true,
        get() { return (sdk ??= require("./${name}"))[key]; },
      });
    }
  `;
}

export async function bundleWorker(apiRoot, plugins = []) {
  const entries = new Map();
  const parts = new Map();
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
          // Resolve from the actual importer. Core owns the yjs dependency.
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
            (entries.has(args.path) && entries.get(args.path) !== path)
          ) {
            throw new Error(`Expected one static resolution for ${args.path}`);
          }
          entries.set(args.path, path);
          return { path: args.path, namespace: "worker-sdk" };
        },
      );
      builder.onResolve(
        { filter: /^\.\//, namespace: "worker-sdk" },
        ({ path }) => {
          return { path, external: true };
        },
      );
      builder.onLoad(
        { filter: /.*/, namespace: "worker-sdk" },
        async ({ path: id }) => {
          const path = entries.get(id);
          const [name, bindings] = modules.get(id);
          const specifier =
            "./" + relative(apiRoot, path).replaceAll("\\", "/");
          const outfile = "dist-worker/" + name;
          const part = await build({
            ...options,
            stdin: {
              sourcefile: "entry-" + name,
              resolveDir: apiRoot,
              contents: `export ${bindings} from ${JSON.stringify(specifier)};`,
            },
            outfile,
          });
          parts.set(name, part);
          return {
            contents: lazyExports(name, part.metafile.outputs[outfile].exports),
          };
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
  for (const [name] of modules.values()) {
    const part = parts.get(name);
    if (!part) {
      throw new Error(`Missing Worker import for ${name}`);
    }
    main.outputFiles.push(...part.outputFiles);
    Object.assign(main.metafile.inputs, part.metafile.inputs);
    Object.assign(main.metafile.outputs, part.metafile.outputs);
  }
  return main;
}

// Build a separate, self-contained RPC module with no API runtime dependencies.
// Wrangler identifies module Workers by the default export of their entry file.
export function bundleApnsTransport(apiRoot) {
  return build({
    absWorkingDir: apiRoot,
    stdin: {
      resolveDir: apiRoot,
      contents: 'export { ApnsTransport as default } from "./src/apns-worker";',
    },
    bundle: true,
    external: ["cloudflare:workers"],
    format: "esm",
    outfile: "dist-worker/apns-worker.js",
    write: false,
  });
}

// The workflow holds no API secrets and imports the RPC contract as a type.
export function bundleTaskWorkflow(apiRoot) {
  return build({
    absWorkingDir: apiRoot,
    stdin: {
      resolveDir: apiRoot,
      contents:
        'export { ApiTaskWorkflow, taskOrigin as default } from "./src/task-workflow";',
    },
    bundle: true,
    external: ["cloudflare:workers"],
    format: "esm",
    outfile: "dist-worker/task-workflow.js",
    write: false,
  });
}
