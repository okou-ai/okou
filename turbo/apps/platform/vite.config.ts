import { sentryVitePlugin } from "@sentry/vite-plugin";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig, type Plugin } from "vite";

import { devArtifactFetchProxy } from "./dev-artifact-fetch-proxy.ts";
import platformPackage from "./package.json";
import { applicationResourcePriorityHtmlPlugin } from "./scripts/app-resource-priority-html.ts";
import { clientDescriptorsPlugin } from "./scripts/check-client-descriptors.ts";
import { clerkCoreHtmlPlugin } from "./scripts/clerk-html.ts";
import { diffRuntimePlugin } from "./scripts/diff-runtime.ts";
import { clerkUiAssetPlugin } from "./scripts/clerk-ui.ts";
import {
  MESSAGE_PDF_WORKER_FILE_PATTERN,
  sameOriginAssetPath,
} from "./scripts/message-pdf-worker.ts";
import {
  DESKTOP_WORKER_FILE_PATTERN,
  applicationJavaScriptBundlePlugin,
  singleWorkerJavaScriptBundlePlugin,
} from "./scripts/single-bundle.ts";
import {
  dependencyVendorChunks,
  VENDOR_GROUP_IDS,
} from "./scripts/vendor-chunks.ts";
import { workerDomGlobalsPlugin } from "./scripts/worker-dom-globals.ts";
import { SENTRY_APPLICATION_KEY } from "./src/lib/sentry-application-key.ts";

const APP_ASSET_BASE = "https://static.okou.io/okou-app/";
const APP_GIT_COMMIT_SHA = process.env.OKOU_APP_GIT_COMMIT_SHA ?? "";
const APP_VERSION = process.env.OKOU_APP_VERSION ?? platformPackage.version;
const vendor = dependencyVendorChunks();

const runtimeBuildInfoHtmlPlugin = {
  name: "platform-runtime-build-info-html",
  transformIndexHtml() {
    return [
      {
        tag: "meta",
        attrs: {
          name: "okou-app-git-commit-sha",
          content: APP_GIT_COMMIT_SHA,
        },
        injectTo: "head-prepend",
      },
      {
        tag: "meta",
        attrs: { name: "okou-app-version", content: APP_VERSION },
        injectTo: "head-prepend",
      },
    ];
  },
} satisfies Plugin;

export default defineConfig(({ command }) => ({
  base: command === "build" ? APP_ASSET_BASE : "/",
  define: {
    __OKOU_APP_VERSION__: JSON.stringify(APP_VERSION),
  },
  experimental: {
    renderBuiltUrl(filename, { hostType, type }) {
      if (
        hostType === "js" &&
        type === "asset" &&
        (MESSAGE_PDF_WORKER_FILE_PATTERN.test(filename) ||
          DESKTOP_WORKER_FILE_PATTERN.test(filename) ||
          /^assets\/pandoc-[^/]+\.wasm$/u.test(filename) ||
          /^assets\/okou_tunnel_wasm_bg\.wasm-[^/]+\.gz$/u.test(filename) ||
          // These are fetched during bootstrap, so preview must use its app
          // origin rather than relying on the production CDN's CORS policy.
          /^assets\/(?:common|de-DE|es-ES|fr-FR|hi-IN|id-ID|it-IT|ja-JP|ko-KR|pt-BR|zh-Hans|zh-Hant)-[\w-]+\.json$/u.test(
            filename,
          ))
      ) {
        const assetPath = sameOriginAssetPath(filename, APP_ASSET_BASE);
        return { runtime: `location.origin + ${JSON.stringify(assetPath)}` };
      }
      return undefined;
    },
  },
  envPrefix: ["VITE_", "PUBLIC_"],
  worker: {
    // The old eight-character keys contain JS rewritten after hashing by sentry-cli.
    rolldownOptions: {
      output: { entryFileNames: "assets/[name]-[hash:16].js" },
    },
    plugins: () => {
      return [
        workerDomGlobalsPlugin(),
        singleWorkerJavaScriptBundlePlugin(),
        clientDescriptorsPlugin({ requireDescriptor: false }),
      ];
    },
  },
  plugins: [
    tailwindcss(),
    react(),
    devArtifactFetchProxy(),
    clerkCoreHtmlPlugin(),
    clerkUiAssetPlugin(),
    diffRuntimePlugin(),
    runtimeBuildInfoHtmlPlugin,
    vendor.plugin,
    applicationJavaScriptBundlePlugin(VENDOR_GROUP_IDS.length),
    clientDescriptorsPlugin(),
    applicationResourcePriorityHtmlPlugin(),
    // Tags bundles with the application key for the runtime third-party filter.
    // Vite emits the public maps. Keep Sentry's Debug ID injection and upload off.
    sentryVitePlugin({
      applicationKey: SENTRY_APPLICATION_KEY,
      telemetry: false,
      release: { create: false },
      sourcemaps: { disable: true },
    }),
  ],
  server: {
    port: 3002,
    strictPort: true,
    host: true,
    allowedHosts: ["app.vm7.ai", "vm7.ai", "www.vm7.ai"],
  },
  build: {
    outDir: "dist",
    // Keep the relative sourceMappingURL next to each production chunk.
    sourcemap: true,
    rolldownOptions: {
      preserveEntrySignatures: false,
      output: {
        strictExecutionOrder: true,
        // Keep optional runtimes out of the fixed vendor groups.
        codeSplitting: {
          includeDependenciesRecursively: false,
          groups: vendor.groups,
        },
      },
    },
  },
}));
