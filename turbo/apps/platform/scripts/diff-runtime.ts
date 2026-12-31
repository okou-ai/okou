import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import type { Plugin } from "vite";

const entry = fileURLToPath(import.meta.resolve("@pierre/diffs"));

// Keep Pierre's internal dynamic imports in one on-demand module, outside
// the startup vendor groups. Our viewer uses only the Highlights backend.
export function diffRuntimePlugin(): Plugin {
  return {
    name: "platform-diff-runtime",
    apply: "build",
    load: {
      filter: { id: /@pierre\/diffs\/dist\/index\.js$/u },
      async handler(id) {
        if (id !== entry) {
          return;
        }
        const result = await build({
          stdin: {
            contents:
              'export { DEFAULT_THEMES, FileDiff, parsePatchFiles, preloadHighlighter, registerCustomCSSVariableTheme } from "@pierre/diffs";',
            resolveDir: import.meta.dirname,
          },
          bundle: true,
          write: false,
          format: "esm",
          target: "es2022",
          minify: true,
          plugins: [
            {
              name: "highlights-only",
              setup(builder) {
                // These dynamic imports belong to the alternate Shiki backend.
                // Fail explicitly if a future viewer accidentally requests it.
                builder.onResolve(
                  {
                    filter:
                      /^(?:shiki\/.*|@pierre\/theming\/themes|\.\/backends\/shiki\.js)$/,
                  },
                  (args) => {
                    if (args.kind === "dynamic-import") {
                      return { path: args.path, namespace: "unused-shiki" };
                    }
                    return undefined;
                  },
                );
                builder.onLoad(
                  { filter: /.*/, namespace: "unused-shiki" },
                  () => {
                    return {
                      contents:
                        'throw new Error("Diff previews require Highlights");',
                    };
                  },
                );
              },
            },
          ],
        });
        const [output] = result.outputFiles;
        if (
          result.outputFiles.length !== 1 ||
          !output ||
          output.contents.length > 1_500_000
        ) {
          throw new Error(
            "The diff runtime must fit in one 1.5 MB lazy module",
          );
        }
        return output.text;
      },
    },
  };
}
