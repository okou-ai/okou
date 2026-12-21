import build from "@hono/vite-build/vercel";
import { defineConfig } from "vite";

import { API_INVOCATION_MAX_DURATION_SECONDS } from "./src/lib/invocation-budget";

export default defineConfig({
  build: {
    copyPublicDir: false,
    rollupOptions: {
      output: {
        // Vercel only packages files inside the .func directory for a function.
        codeSplitting: false,
      },
    },
  },
  plugins: [
    build({
      emptyOutDir: true,
      entry: "./src/index.ts",
      // Keep the prebuilt Vercel function's Node req/res entry on the same
      // adapter as the standalone server; v2 removed the /vercel export.
      entryContentAfterHooks: [
        () => {
          return "import { getRequestListener } from '@hono/node-server'";
        },
      ],
      entryContentDefaultExportHook: (appName) => {
        return `export default getRequestListener(${appName}.fetch)`;
      },
      vercel: {
        function: { maxDuration: API_INVOCATION_MAX_DURATION_SECONDS },
      },
    }),
  ],
});
