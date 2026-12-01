import { createReadStream } from "node:fs";
import { readFile, readdir } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import type { Plugin } from "vite";

// Deployment publishes dist/assets only; version the unhashed upstream font names.
export const WHITEBOARD_ASSET_DIRECTORY = "assets/whiteboard-assets-v0.18.1";
const FONT_ASSET_PREFIX = `${WHITEBOARD_ASSET_DIRECTORY}/fonts/`;
const FONT_DIRECTORY = fileURLToPath(
  new URL("fonts/", import.meta.resolve("@excalidraw/excalidraw")),
);

async function drawingFontFiles(): Promise<ReadonlyMap<string, string>> {
  const files = (await readdir(FONT_DIRECTORY, { recursive: true }))
    .filter((fileName) => {
      return fileName.endsWith(".woff2");
    })
    .sort();
  if (files.length === 0) {
    throw new Error("Excalidraw drawing fonts are missing from the package");
  }
  return new Map(
    files.map((fileName) => {
      return [
        `${FONT_ASSET_PREFIX}${fileName.replaceAll(path.sep, "/")}`,
        path.join(FONT_DIRECTORY, fileName),
      ];
    }),
  );
}

// Excalidraw's drawing fonts are raw relative strings, not Vite URL imports.
// Preserve every upstream filename so EXCALIDRAW_ASSET_PATH can self-host them.
export function whiteboardAssetsPlugin(): Plugin {
  let productionBuild = false;
  return {
    name: "platform-whiteboard-assets",
    configResolved(config) {
      productionBuild = config.command === "build";
    },
    async buildStart() {
      if (!productionBuild) {
        return;
      }
      for (const [fileName, sourcePath] of await drawingFontFiles()) {
        this.emitFile({
          type: "asset",
          fileName,
          source: await readFile(sourcePath),
        });
      }
    },
    async configureServer(server) {
      const files = await drawingFontFiles();
      server.middlewares.use((request, response, next) => {
        if (request.method !== "GET" && request.method !== "HEAD") {
          next();
          return;
        }
        const pathname = new URL(request.url ?? "/", "http://vite.local")
          .pathname;
        const sourcePath = files.get(pathname.slice(1));
        if (!sourcePath) {
          next();
          return;
        }
        response.setHeader("Content-Type", "font/woff2");
        if (request.method === "HEAD") {
          response.end();
          return;
        }
        createReadStream(sourcePath).on("error", next).pipe(response);
      });
    },
  };
}
