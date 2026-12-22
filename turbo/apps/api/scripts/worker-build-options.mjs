import { Buffer } from "node:buffer";
import { readFile } from "node:fs/promises";
import { builtinModules } from "node:module";
import { resolve } from "node:path";
import { workerRequireBanner } from "./worker-bundle-banner.mjs";

export const builtins = new Set(
  builtinModules.map((name) => {
    return name.replace(/^node:/, "");
  }),
);

// Workers allow imported Wasm modules but forbid compiling bytes at runtime.
// Keep hash-wasm's own binary and save/load code for persisted export checkpoints.
function workerHashWasm(builder) {
  builder.onLoad(
    { filter: /\/hash-wasm\/dist\/index\.esm\.js$/ },
    async ({ path }) => {
      const source = await readFile(path, "utf8");
      const binary = / = "sha256";\s*var ([\w$]+) = "([A-Za-z0-9+/=]+)";/;
      const compile =
        /const asm = decodeBase64\(binary\.data\);\s*const promise = WebAssembly\.compile\(asm\);/g;
      const match = binary.exec(source);
      if (!match || source.match(compile)?.length !== 1) {
        throw new Error(
          "Review the pinned hash-wasm SHA-256 loader in " + path,
        );
      }
      return {
        contents: source
          .replace(binary, ' = "sha256";\nimport $1 from "hash-wasm:sha256";')
          .replace(compile, "const promise = Promise.resolve(binary.data);"),
        pluginData: Buffer.from(match[2], "base64"),
      };
    },
  );
  builder.onResolve({ filter: /^hash-wasm:sha256$/ }, ({ pluginData }) => {
    return { path: "sha256.wasm", namespace: "hash-wasm", pluginData };
  });
  builder.onLoad({ filter: /.*/, namespace: "hash-wasm" }, ({ pluginData }) => {
    return { contents: pluginData, loader: "copy" };
  });
}

/**
 * esbuild options shared by the production Worker build and the Worker
 * contract boundary check, so the check sees the same module graph.
 */
export function workerBuildOptions(apiRoot) {
  return {
    bundle: true,
    platform: "node",
    // Prefer tree-shakeable ESM for dual-entry packages such as hash-wasm
    // and the AWS SDK. Keep Node's builtins and conditional exports.
    mainFields: ["module", "main"],
    format: "esm",
    target: "es2022",
    minify: true,
    keepNames: true,
    // Keep Cloudflare's native modules intact; Wrangler must not rebundle this.
    external: ["cloudflare:*"],
    // Custom conditions drop esbuild's default `module` condition. Keep it so
    // packages' ESM builds (for example OpenTelemetry's) are tree-shaken
    // instead of CommonJS aggregates that initialize every export at startup.
    conditions: ["workerd", "worker", "module"],
    banner: {
      js: workerRequireBanner,
    },
    plugins: [
      { name: "worker-hash-wasm", setup: workerHashWasm },
      {
        name: "worker-compatibility",
        setup(builder) {
          // --no-bundle skips Wrangler's normal builtin normalization. Workers
          // native imports require node: even when a dependency uses bare names.
          builder.onResolve({ filter: /^[^./]/ }, ({ path }) => {
            const name = path.replace(/^node:/, "");
            if (builtins.has(name)) {
              return { path: `node:${name}`, external: true };
            }
          });
          const unsupportedPackages = new Map([
            ["pg-native", "pg-native"],
            ["@react-email/render", "react-email"],
          ]);
          builder.onResolve(
            {
              filter: /^(pg-native|@react-email\/render)$/,
            },
            ({ path }) => {
              return {
                path: resolve(
                  apiRoot,
                  `src/worker-unsupported-${unsupportedPackages.get(path)}.ts`,
                ),
              };
            },
          );
          builder.onLoad({ filter: /\.node$/ }, ({ path }) => {
            return {
              errors: [
                {
                  text: `Native addon ${path} cannot run on Cloudflare Workers. Provide a reviewed Worker-compatible implementation; do not externalize or silently stub it.`,
                },
              ],
            };
          });
        },
      },
    ],
  };
}
