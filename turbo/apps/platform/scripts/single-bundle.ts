import type { Plugin } from "vite";
import { CLERK_UI_ASSET_PATTERN } from "./clerk-ui.ts";
import {
  MESSAGE_PDF_WORKER_FILE_PATTERN,
  MESSAGE_PDF_WORKER_LIMIT_BYTES,
} from "./message-pdf-worker.ts";

export const DESKTOP_WORKER_FILE_PATTERN =
  /^assets\/desktop-video-worker-[^/]+\.js$/u;
const VENDOR_FILE_PATTERN = /^assets\/vendor-[^/]+\.js$/u;
const ROLLDOWN_RUNTIME_FILE_PATTERN = /^assets\/rolldown-runtime-[^/]+\.js$/u;

const MERMAID_LITE_MODULE_PATH =
  "/packages/mermaid-lite/dist/mermaid.esm.min.mjs";

const GIT_PREVIEW = "@pierre/diffs";
const LAZY_PACKAGES = ["katex", "ghostty-web", GIT_PREVIEW] as const;
// The preview loads its tokenizer, themes and individual grammars on demand.
// Keep these dependencies out of the five eager vendor groups.
const PREVIEW_PACKAGES = [
  "@pierre",
  "@shikijs",
  "shiki",
  "lru_map",
  "oniguruma-parser",
  "oniguruma-to-es",
  "regex",
  "regex-recursion",
  "regex-utilities",
  "ccount",
  "character-entities-html4",
  "hast-util-to-html",
  "stringify-entities",
] as const;

function isPreviewModule(id: string) {
  const normalized = normalizeModuleId(id);
  return PREVIEW_PACKAGES.some((name) => {
    return belongsToPackage(normalized, name);
  });
}

function belongsToPackage(normalizedId: string, name: string): boolean {
  return normalizedId.includes(`/node_modules/${name}/`);
}

const VENDOR_MODULE_PATTERN =
  /(?:[\\/]node_modules[\\/]|[\\/]packages[\\/]mermaid-lite[\\/]dist[\\/]mermaid\.esm\.min\.mjs$)/u;

export function isVendorModule(moduleId: string): boolean {
  const normalized = normalizeModuleId(moduleId);
  return (
    (VENDOR_MODULE_PATTERN.test(moduleId) ||
      moduleId === "\u0000vite/preload-helper.js") &&
    !isPreviewModule(normalized) &&
    !LAZY_PACKAGES.some((name) => {
      return belongsToPackage(normalized, name);
    })
  );
}

const FORBIDDEN_BUNDLED_PACKAGES = [
  "@base-org",
  "@clerk/clerk-js",
  "@clerk/ui",
  "@coinbase",
  "@solana",
  "@wallet-standard",
  ...LAZY_PACKAGES,
  ...PREVIEW_PACKAGES,
  "recharts",
  "rehype-katex",
  "remark-math",
  "tr46",
] as const;

const FORBIDDEN_PRISM_MODULES = [
  {
    modulePath: "/node_modules/rehype-prism-plus/dist/index.es.js",
    name: "rehype-prism-plus (root entry)",
  },
  {
    modulePath: "/node_modules/rehype-prism-plus/dist/all.es.js",
    name: "rehype-prism-plus/all",
  },
  {
    modulePath: "/node_modules/rehype-prism-plus/dist/generator.es.js",
    name: "rehype-prism-plus/generator",
  },
  {
    modulePath: "/node_modules/refractor/lib/all.js",
    name: "refractor/all",
  },
] as const;

const FORBIDDEN_SERVER_CONTRACT_MODULES = [
  "/packages/api-contracts/src/contracts/runners.ts",
  "/packages/api-contracts/src/contracts/webhooks.ts",
] as const;

const FORBIDDEN_TEMPLATE_CATALOG_MODULES = [
  "/packages/core/src/builtin-templates-catalog.ts",
  "/packages/core/src/document-template-items.ts",
  "/packages/core/src/illustration-template-items.ts",
  "/packages/core/src/official-static-template-preview.ts",
  "/packages/core/src/presentation-template-items.ts",
  "/packages/core/src/website-template-items.ts",
  "/packages/core/src/workflow-template-items.ts",
] as const;

interface GeneratedChunk {
  readonly code: string;
  readonly dynamicImports?: readonly string[];
  readonly fileName: string;
  readonly imports?: readonly string[];
  readonly isEntry?: boolean;
  readonly moduleIds?: readonly string[];
  readonly type: "chunk";
}

interface GeneratedAsset {
  readonly fileName: string;
  readonly source: string | Uint8Array;
  readonly type: "asset";
}

type GeneratedOutput = GeneratedAsset | GeneratedChunk;

function normalizeModuleId(moduleId: string): string {
  return moduleId.replaceAll("\\", "/");
}

function isNodeModule(moduleId: string): boolean {
  return normalizeModuleId(moduleId).includes("/node_modules/");
}

function isMermaidLiteModule(moduleId: string): boolean {
  return normalizeModuleId(moduleId).endsWith(MERMAID_LITE_MODULE_PATH);
}

function isVirtualModule(moduleId: string): boolean {
  return moduleId.startsWith("\0");
}

function bundledPackage(moduleId: string): string | undefined {
  const normalized = normalizeModuleId(moduleId);
  return FORBIDDEN_BUNDLED_PACKAGES.find((packageName) => {
    return belongsToPackage(normalized, packageName);
  });
}

function forbiddenPrismModule(moduleId: string): string | undefined {
  const normalized = normalizeModuleId(moduleId);
  return FORBIDDEN_PRISM_MODULES.find(({ modulePath }) => {
    return normalized.includes(modulePath);
  })?.name;
}

function forbiddenServerContractModule(moduleId: string): string | undefined {
  const normalized = normalizeModuleId(moduleId);
  return FORBIDDEN_SERVER_CONTRACT_MODULES.find((modulePath) => {
    return normalized.endsWith(modulePath);
  });
}

function forbiddenTemplateCatalogModule(moduleId: string): string | undefined {
  const normalized = normalizeModuleId(moduleId);
  return FORBIDDEN_TEMPLATE_CATALOG_MODULES.find((modulePath) => {
    return normalized.endsWith(modulePath);
  });
}

function generatedChunks(
  outputs: readonly GeneratedOutput[],
): GeneratedChunk[] {
  return outputs.filter((output): output is GeneratedChunk => {
    return output.type === "chunk";
  });
}

function rawJavaScriptBytes(outputs: readonly GeneratedOutput[]): number {
  const encoder = new TextEncoder();
  return outputs.reduce((total, output) => {
    const source = output.type === "chunk" ? output.code : output.source;
    return (
      total +
      (typeof source === "string"
        ? encoder.encode(source).byteLength
        : source.byteLength)
    );
  }, 0);
}

function isLazyApplicationChunk(chunk: GeneratedChunk): boolean {
  return (
    chunk.isEntry !== true &&
    !VENDOR_FILE_PATTERN.test(chunk.fileName) &&
    !ROLLDOWN_RUNTIME_FILE_PATTERN.test(chunk.fileName)
  );
}

function outputDescription(outputs: readonly GeneratedOutput[]): string {
  if (outputs.length === 0) {
    return "none";
  }
  return outputs
    .map((output) => {
      return `${output.fileName} (${output.type})`;
    })
    .join(", ");
}

function chunkViolations(
  chunk: GeneratedChunk,
  allowedStaticImports: ReadonlySet<string>,
  allowedBundledPackages: ReadonlySet<string> = new Set(),
  allowedDynamicImports: ReadonlySet<string> = new Set(),
): string[] {
  const violations: string[] = [];
  const unexpectedImports = (chunk.imports ?? []).filter((fileName) => {
    return !allowedStaticImports.has(fileName);
  });
  if (unexpectedImports.length > 0) {
    violations.push(
      `${chunk.fileName}: unexpected JavaScript imports: ${unexpectedImports.join(", ")}`,
    );
  }
  const unexpectedDynamicImports = (chunk.dynamicImports ?? []).filter(
    (fileName) => {
      return !allowedDynamicImports.has(fileName);
    },
  );
  if (unexpectedDynamicImports.length > 0) {
    violations.push(
      `${chunk.fileName}: unexpected dynamic JavaScript imports: ${unexpectedDynamicImports.join(", ")}`,
    );
  }

  const forbiddenPackages = new Set(
    (chunk.moduleIds ?? [])
      .map(bundledPackage)
      .filter((packageName): packageName is string => {
        return (
          packageName !== undefined && !allowedBundledPackages.has(packageName)
        );
      }),
  );
  if (forbiddenPackages.size > 0) {
    violations.push(
      `${chunk.fileName}: forbidden packages reached the bundle: ${[...forbiddenPackages].join(", ")}`,
    );
  }
  const forbiddenPrismModules = new Set(
    (chunk.moduleIds ?? [])
      .map(forbiddenPrismModule)
      .filter((moduleName): moduleName is string => {
        return moduleName !== undefined;
      }),
  );
  if (forbiddenPrismModules.size > 0) {
    violations.push(
      `${chunk.fileName}: forbidden non-common Prism modules reached the bundle: ${[...forbiddenPrismModules].join(", ")}`,
    );
  }
  const forbiddenServerContractModules = new Set(
    (chunk.moduleIds ?? [])
      .map(forbiddenServerContractModule)
      .filter((modulePath): modulePath is string => {
        return modulePath !== undefined;
      }),
  );
  if (forbiddenServerContractModules.size > 0) {
    violations.push(
      `${chunk.fileName}: server-only API contract modules reached the eager platform graph: ${[...forbiddenServerContractModules].join(", ")}`,
    );
  }
  const forbiddenTemplateCatalogModules = new Set(
    (chunk.moduleIds ?? [])
      .map(forbiddenTemplateCatalogModule)
      .filter((modulePath): modulePath is string => {
        return modulePath !== undefined;
      }),
  );
  if (forbiddenTemplateCatalogModules.size > 0) {
    violations.push(
      `${chunk.fileName}: server-served template catalog modules reached the eager platform graph: ${[...forbiddenTemplateCatalogModules].join(", ")}`,
    );
  }
  return violations;
}

function mermaidLiteVendorViolations(
  appChunk: GeneratedChunk,
  vendorChunks: readonly GeneratedChunk[],
  runtimeChunk: GeneratedChunk,
): string[] {
  const violations: string[] = [];
  const mermaidLiteModules = vendorChunks.flatMap((chunk) => {
    return (chunk.moduleIds ?? []).filter(isMermaidLiteModule);
  });
  if (mermaidLiteModules.length !== 1) {
    violations.push(
      `Vendor chunks: expected exactly one ${MERMAID_LITE_MODULE_PATH} module, found ${mermaidLiteModules.length}`,
    );
  }
  for (const vendorChunk of vendorChunks) {
    if (!(vendorChunk.moduleIds ?? []).some(isVendorModule)) {
      violations.push(
        `${vendorChunk.fileName}: vendor chunk has no vendor modules`,
      );
    }
    const unrelatedVendorModules = (vendorChunk.moduleIds ?? []).filter(
      (moduleId) => {
        return (
          !isNodeModule(moduleId) &&
          !isMermaidLiteModule(moduleId) &&
          !isVirtualModule(moduleId)
        );
      },
    );
    if (unrelatedVendorModules.length > 0) {
      violations.push(
        `${vendorChunk.fileName}: only node_modules and ${MERMAID_LITE_MODULE_PATH} may be emitted in the vendor chunk: ${unrelatedVendorModules.join(", ")}`,
      );
    }
  }
  for (const chunk of [appChunk, runtimeChunk]) {
    const misplacedMermaidLiteModules = (chunk.moduleIds ?? []).filter(
      isMermaidLiteModule,
    );
    if (misplacedMermaidLiteModules.length > 0) {
      violations.push(
        `${chunk.fileName}: ${MERMAID_LITE_MODULE_PATH} must be emitted only in the vendor chunk: ${misplacedMermaidLiteModules.join(", ")}`,
      );
    }
  }
  return violations;
}

export function applicationBundleViolations(
  outputs: readonly GeneratedOutput[],
  vendorChunkCount = 1,
): string[] {
  const uiAssets = outputs.filter((output) => {
    return (
      output.type === "asset" && CLERK_UI_ASSET_PATTERN.test(output.fileName)
    );
  });
  if (uiAssets.length !== 1) {
    return ["Expected exactly one separately built Clerk UI asset"];
  }
  const pdfWorkerAssets = outputs.filter((output) => {
    return (
      output.type === "asset" &&
      MESSAGE_PDF_WORKER_FILE_PATTERN.test(output.fileName)
    );
  });
  if (pdfWorkerAssets.length !== 1) {
    return ["Expected exactly one separately built on-demand PDF worker asset"];
  }
  const desktopWorkers = outputs.filter((output) => {
    return (
      output.type === "asset" &&
      DESKTOP_WORKER_FILE_PATTERN.test(output.fileName)
    );
  });
  if (
    desktopWorkers.length !== 1 ||
    rawJavaScriptBytes(desktopWorkers) > 32_768
  ) {
    return ["Expected one on-demand desktop worker of at most 32 KiB"];
  }
  // Validate the separately built UI and worker assets outside the app chunk layout.
  const javaScriptOutputs = outputs.filter((output) => {
    return (
      output.fileName.endsWith(".js") &&
      !uiAssets.includes(output) &&
      !pdfWorkerAssets.includes(output) &&
      !desktopWorkers.includes(output)
    );
  });
  const violations = eagerApplicationBundleViolations(
    javaScriptOutputs,
    vendorChunkCount,
  );
  const pdfWorkerBytes = rawJavaScriptBytes(pdfWorkerAssets);
  if (pdfWorkerBytes > MESSAGE_PDF_WORKER_LIMIT_BYTES) {
    violations.push(
      `On-demand PDF worker: ${pdfWorkerBytes} raw bytes exceeds ${MESSAGE_PDF_WORKER_LIMIT_BYTES}`,
    );
  }
  return violations;
}

function gitPreviewDependencies(
  appChunk: GeneratedChunk | undefined,
  lazy: readonly GeneratedChunk[],
) {
  // Only allow extra chunks reachable through the preview runtime. Eager
  // chunks and the other lazy entries cannot import individual grammars.
  const previewFiles = new Set<string>();
  const previewChunks = new Map<string, GeneratedChunk>();
  for (const chunk of lazy) {
    if (chunk.moduleIds?.some(isPreviewModule)) {
      previewChunks.set(chunk.fileName, chunk);
    }
  }
  const previewEntry = appChunk?.dynamicImports?.find((file) => {
    return previewChunks.has(file);
  });
  if (previewEntry) {
    previewFiles.add(previewEntry);
    for (const file of previewFiles) {
      const chunk = previewChunks.get(file);
      for (const dependency of [
        ...(chunk?.imports ?? []),
        ...(chunk?.dynamicImports ?? []),
      ]) {
        if (previewChunks.has(dependency)) {
          previewFiles.add(dependency);
        }
      }
    }
    previewFiles.delete(previewEntry);
  }
  return previewFiles;
}

function lazyChunkViolations(
  lazy: readonly GeneratedChunk[],
  lazyByFile: ReadonlyMap<string, string>,
  allowedEagerStaticImports: ReadonlySet<string>,
  previewFiles: ReadonlySet<string>,
) {
  const violations: string[] = [];
  const previewImports = new Set([
    ...allowedEagerStaticImports,
    ...previewFiles,
  ]);
  for (const chunk of lazy) {
    const name = lazyByFile.get(chunk.fileName) ?? GIT_PREVIEW;
    const preview = name === GIT_PREVIEW;
    violations.push(
      ...chunkViolations(
        chunk,
        preview ? previewImports : allowedEagerStaticImports,
        preview ? new Set([name, ...PREVIEW_PACKAGES]) : new Set([name]),
        preview ? previewFiles : new Set(),
      ),
    );
    const unrelated = (chunk.moduleIds ?? []).filter((id) => {
      return (
        !(preview
          ? isPreviewModule(id)
          : belongsToPackage(normalizeModuleId(id), name)) &&
        !isVirtualModule(id)
      );
    });
    if (unrelated.length > 0) {
      violations.push(
        `${chunk.fileName}: unexpected modules in the configured lazy chunk: ${unrelated.join(", ")}`,
      );
    }
  }
  return violations;
}

function eagerApplicationBundleViolations(
  javaScriptOutputs: readonly GeneratedOutput[],
  vendorChunkCount: number,
): string[] {
  const applicationChunks = generatedChunks(javaScriptOutputs);
  const vendorChunks = applicationChunks.filter((chunk) => {
    return chunk.isEntry !== true && VENDOR_FILE_PATTERN.test(chunk.fileName);
  });
  const runtimeChunks = applicationChunks.filter((chunk) => {
    return (
      chunk.isEntry !== true &&
      ROLLDOWN_RUNTIME_FILE_PATTERN.test(chunk.fileName)
    );
  });
  const appChunks = applicationChunks.filter((chunk) => {
    return chunk.isEntry === true;
  });
  const appChunk = appChunks[0];
  const lazy = applicationChunks.filter(isLazyApplicationChunk);
  const previewFiles = gitPreviewDependencies(appChunk, lazy);
  const lazyChunks = lazy.filter((chunk) => {
    return !previewFiles.has(chunk.fileName);
  });
  const lazyByFile = new Map<string, string>();
  for (const name of LAZY_PACKAGES) {
    const chunk = lazyChunks.find((item) => {
      return item.moduleIds?.some((id) => {
        return belongsToPackage(normalizeModuleId(id), name);
      });
    });
    if (chunk) {
      lazyByFile.set(chunk.fileName, name);
    }
  }
  const runtimeChunk = runtimeChunks[0];
  const invalidLayout = [
    javaScriptOutputs.length !==
      vendorChunkCount + 2 + LAZY_PACKAGES.length + previewFiles.size,
    appChunks.length !== 1,
    vendorChunks.length !== vendorChunkCount,
    lazyChunks.length !== LAZY_PACKAGES.length,
    lazyByFile.size !== LAZY_PACKAGES.length,
    runtimeChunks.length !== 1,
  ].some(Boolean);
  if (invalidLayout || !appChunk || !runtimeChunk) {
    return [
      `Expected exactly one app entry, ${LAZY_PACKAGES.length} lazy chunks, ${vendorChunkCount} vendor chunk(s), and one Rolldown runtime chunk, but generated: ${outputDescription(javaScriptOutputs)}`,
    ];
  }

  const allowedEagerStaticImports = new Set(
    [appChunk, ...vendorChunks, runtimeChunk].map((chunk) => {
      return chunk.fileName;
    }),
  );
  const violations = [
    ...chunkViolations(
      appChunk,
      allowedEagerStaticImports,
      new Set(),
      new Set(lazyByFile.keys()),
    ),
    ...vendorChunks.flatMap((chunk) => {
      return chunkViolations(
        chunk,
        new Set(
          [runtimeChunk, ...vendorChunks].map((item) => {
            return item.fileName;
          }),
        ),
      );
    }),
    ...chunkViolations(runtimeChunk, new Set()),
  ];
  if (
    appChunk.dynamicImports?.length !== LAZY_PACKAGES.length ||
    !lazyChunks.every((chunk) => {
      return appChunk.dynamicImports?.includes(chunk.fileName);
    })
  ) {
    violations.push(
      `${appChunk.fileName}: expected dynamic imports for ${[...lazyByFile.keys()].join(", ")}`,
    );
  }
  violations.push(
    ...lazyChunkViolations(
      lazy,
      lazyByFile,
      allowedEagerStaticImports,
      previewFiles,
    ),
  );
  for (const chunk of [appChunk, runtimeChunk]) {
    const misplacedNodeModules = (chunk.moduleIds ?? []).filter(isNodeModule);
    if (misplacedNodeModules.length > 0) {
      violations.push(
        `${chunk.fileName}: third-party modules must be emitted only in the vendor chunk: ${misplacedNodeModules.join(", ")}`,
      );
    }
  }
  violations.push(
    ...mermaidLiteVendorViolations(appChunk, vendorChunks, runtimeChunk),
  );

  return violations;
}

export function singleWorkerBundleViolations(
  chunks: readonly GeneratedChunk[],
): string[] {
  const chunk = chunks[0];
  if (chunks.length !== 1 || !chunk) {
    return [
      `Expected exactly one worker JavaScript bundle, but generated ${chunks.length}: ${chunks
        .map((chunk) => {
          return chunk.fileName;
        })
        .join(", ")}`,
    ];
  }
  return chunkViolations(chunk, new Set());
}

export function applicationJavaScriptBundlePlugin(
  vendorChunkCount = 1,
): Plugin {
  return {
    apply: "build",
    enforce: "post",
    name: "platform-application-javascript-bundles",
    generateBundle(_options, bundle) {
      const violations = applicationBundleViolations(
        Object.values(bundle),
        vendorChunkCount,
      );
      if (violations.length > 0) {
        this.error(violations.join("\n"));
      }
    },
  };
}

export function singleWorkerJavaScriptBundlePlugin(): Plugin {
  return {
    apply: "build",
    enforce: "post",
    name: "platform-single-worker-javascript-bundle",
    generateBundle(_options, bundle) {
      const violations = singleWorkerBundleViolations(
        generatedChunks(Object.values(bundle)),
      );
      if (violations.length > 0) {
        this.error(violations.join("\n"));
      }
    },
  };
}
