// Run from a full checkout after pnpm install --frozen-lockfile in turbo.
// Xcode builds (including sparse iOS checkouts) require neither Node nor network.
import { createRequire } from "node:module";
import { readFile, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { gunzipSync } from "node:zlib";

const here = dirname(fileURLToPath(import.meta.url));
const turbo = resolve(here, "../../../turbo");
const app = resolve(turbo, "apps/platform");
const resources = resolve(here, "../../Okou/Resources");
const { build } = createRequire(resolve(turbo, "package.json"))("esbuild");

const options = {
  absWorkingDir: turbo,
  bundle: true,
  target: "safari26",
  platform: "browser",
  format: "iife",
  write: false,
  minify: true,
  legalComments: "inline",
  define: { "import.meta.url": "location.href", "import.meta.env": "{}" },
  nodePaths: [resolve(app, "node_modules")],
};

const worker = await build({
  ...options,
  entryPoints: ["apps/platform/src/lib/desktop/desktop-video-worker.ts"],
});

// Inline the same worker Vite resolves on web. A file worker cannot load in
// the opaque, navigation-free document used by the phone.
const result = await build({
  ...options,
  entryPoints: [resolve(here, "client.ts")],
  metafile: true,
  plugins: [
    {
      name: "desktop-worker",
      setup(plugin) {
        plugin.onLoad(
          { filter: /remote-desktop-client\.ts$/ },
          async ({ path }) => {
            const source = await readFile(path, "utf8");
            const specifier =
              /new URL\("\.\.\/lib\/desktop\/desktop-video-worker\.ts",\s*import\.meta\.url\)/u;
            if (!specifier.test(source))
              throw new Error("Unexpected desktop worker URL");
            const code = JSON.stringify(worker.outputFiles[0].text);
            return {
              contents: source.replace(
                specifier,
                () =>
                  "URL.createObjectURL(new Blob([" +
                  code +
                  '], {type:"text/javascript"}))',
              ),
              loader: "ts",
            };
          },
        );
      },
    },
  ],
});
// A build against the pre-cutover web client could silently bundle the
// previous transport even though iOS can only pair an iroh stream.
const legacyTransport = Object.keys(result.metafile.inputs).find((file) =>
  /(?:@libp2p\/|node-tunnel\/(?:webrtc|trickle|links)\.ts$)/u.test(file),
);
if (legacyTransport) {
  throw new Error("Expected the V3-only web client, found " + legacyTransport);
}
const modules = new Set();
for (const file of Object.keys(result.metafile.outputs).flatMap((key) =>
  Object.keys(result.metafile.outputs[key].inputs),
)) {
  if (!file.includes("node_modules/")) continue;
  const name = file
    .split("node_modules/")
    .at(-1)
    .match(/^(?:@[^/]+\/)?[^/]+/u)[0];
  modules.add(
    resolve(
      turbo,
      file.slice(0, file.lastIndexOf("node_modules/")),
      "node_modules",
      name,
    ),
  );
}
const licenses = [];
for (const root of modules) {
  const pkg = JSON.parse(await readFile(resolve(root, "package.json"), "utf8"));
  const license = await Promise.any(
    ["LICENSE", "LICENSE.md", "LICENSE.txt", "license", "License"].map((name) =>
      readFile(resolve(root, name), "utf8"),
    ),
  ).catch(() => null);
  if (!license && pkg.license !== "Apache-2.0 OR MIT") {
    throw new Error("Missing license for " + pkg.name);
  }
  licenses.push(
    pkg.name +
      " " +
      pkg.version +
      "\n" +
      (license ?? "Apache-2.0").trim().replace(/[ \t]+$/gm, ""),
  );
}
await writeFile(
  resolve(resources, "ComputerNotices.txt"),
  licenses.sort().join("\n\n") +
    "\n\n" +
    (await readFile(resolve(here, "Apache-2.0.txt"), "utf8")),
);
await writeFile(
  resolve(resources, "ComputerClient.js"),
  result.outputFiles[0].contents,
);
// WebKit's isolated content world can reject the Blob stream during gzip
// decoding. The shared loader accepts raw WebAssembly bytes directly.
const compressed = resolve(
  turbo,
  "packages/tunnel-wasm/dist/okou_tunnel_wasm_bg.wasm.gz",
);
await writeFile(
  resolve(resources, "ComputerTunnel.wasm"),
  gunzipSync(await readFile(compressed)),
);
console.log("ComputerClient.js", result.outputFiles[0].contents.byteLength);
