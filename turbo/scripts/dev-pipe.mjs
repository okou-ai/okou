import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";

// Run separately because Miniflare installs process-wide signal handlers.
const entry = new URL("../apps/pipe-worker/src/index.ts", import.meta.url);
const { outputFiles } = await build({
  entryPoints: [fileURLToPath(entry)],
  bundle: true,
  write: false,
  format: "esm",
  external: ["cloudflare:workers"],
});
const runtime = new Miniflare(
  convertV4MiniflareOptions({
    host: "127.0.0.1",
    port: 8788,
    modules: true,
    script: outputFiles[0].text,
    compatibilityDate: "2026-09-03",
    cf: false,
    telemetry: { enabled: false },
    bindings: { PIPE_SIGNING_SECRET: process.env.PIPE_SIGNING_SECRET },
    durableObjects: {
      NODE_RENDEZVOUS: { className: "NodeRendezvous", useSQLite: true },
      PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
    },
  }),
);
await runtime.ready;
process.send("ready");
process.on("disconnect", () => runtime.dispose());
