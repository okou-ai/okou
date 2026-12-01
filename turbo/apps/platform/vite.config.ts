import { sentryVitePlugin } from "@sentry/vite-plugin";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig, type Plugin } from "vite";

import { devArtifactFetchProxy } from "./dev-artifact-fetch-proxy.ts";
import platformPackage from "./package.json";
import { applicationResourcePriorityHtmlPlugin } from "./scripts/app-resource-priority-html.ts";
import { clientDescriptorsPlugin } from "./scripts/check-client-descriptors.ts";
import { clerkCoreHtmlPlugin } from "./scripts/clerk-html.ts";
import { clerkUiAssetPlugin } from "./scripts/clerk-ui.ts";
import {
  MESSAGE_PDF_WORKER_FILE_PATTERN,
  sameOriginAssetPath,
} from "./scripts/message-pdf-worker.ts";
import {
  APPLICATION_LAZY_CHUNK,
  applicationJavaScriptBundlePlugin,
  singleWorkerJavaScriptBundlePlugin,
} from "./scripts/single-bundle.ts";
import {
  dependencyVendorChunks,
  VENDOR_GROUP_IDS,
} from "./scripts/vendor-chunks.ts";
import { whiteboardAssetsPlugin } from "./scripts/whiteboard-assets.ts";
import {
  isWhiteboardModule,
  WHITEBOARD_CHUNK,
} from "./scripts/whiteboard-chunk.ts";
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
        hostType === "css" &&
        /^assets\/Assistant-(?:Regular|Medium|SemiBold|Bold)-[^/]+\.woff2$/u.test(
          filename,
        )
      ) {
        return { relative: true };
      }
      if (
        hostType === "js" &&
        type === "asset" &&
        (MESSAGE_PDF_WORKER_FILE_PATTERN.test(filename) ||
          /^assets\/pandoc-[^/]+\.wasm$/u.test(filename) ||
          /^assets\/(?:whiteboard-editor-[^/]+\.(?:js|css)|(?:vendor|rolldown-runtime)-[^/]+\.js)$/u.test(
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
    whiteboardAssetsPlugin(),
    runtimeBuildInfoHtmlPlugin,
    vendor.plugin,
    applicationJavaScriptBundlePlugin(VENDOR_GROUP_IDS.length),
    clientDescriptorsPlugin(),
    applicationResourcePriorityHtmlPlugin(),
    // Tags bundles with the application key for the runtime third-party filter.
    // Uploads happen only in release-please.yml, so the build never uploads.
    sentryVitePlugin({
      applicationKey: SENTRY_APPLICATION_KEY,
      telemetry: false,
      release: { create: false },
      sourcemaps: { disable: "disable-upload" },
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
    // Source maps feed `sentry-cli sourcemaps inject` and the release upload.
    sourcemap: true,
    rolldownOptions: {
      preserveEntrySignatures: false,
      output: {
        strictExecutionOrder: true,
        // Keep KaTeX and the whiteboard wrapper/exclusive dependencies lazy.
        // Shared packages stay in the reviewed eager vendor graph.
        codeSplitting: {
          includeDependenciesRecursively: false,
          groups: [
            {
              name: APPLICATION_LAZY_CHUNK.name,
              test: APPLICATION_LAZY_CHUNK.modulePattern,
            },
            {
              name: WHITEBOARD_CHUNK.name,
              test: isWhiteboardModule,
            },
            ...vendor.groups,
          ],
        },
      },
    },
  },
}));
