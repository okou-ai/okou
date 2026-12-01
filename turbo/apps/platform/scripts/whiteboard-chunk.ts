export const WHITEBOARD_CHUNK = {
  name: "whiteboard-editor",
  filePattern: /^assets\/whiteboard-editor-[^/]+\.js$/u,
  editorModulePath: "/src/views/okou-page/whiteboard-editor.tsx",
} as const;

// Reviewed browser/production graph of @excalidraw/excalidraw@0.18.1.
// Shared packages retain vendor-groups.json ownership; KaTeX retains its own
// optional chunk. New package names must be reviewed, never inferred at build time.
export const WHITEBOARD_PACKAGE_NAMES = [
  "@babel/runtime",
  "@braintree/sanitize-url",
  "@excalidraw/excalidraw",
  "@excalidraw/laser-pointer",
  "@excalidraw/markdown-to-text",
  "@excalidraw/mermaid-to-excalidraw",
  "@iconify/utils",
  "@mermaid-js/parser",
  "@radix-ui/primitive",
  "@radix-ui/react-arrow",
  "@radix-ui/react-collection",
  "@radix-ui/react-compose-refs",
  "@radix-ui/react-context",
  "@radix-ui/react-direction",
  "@radix-ui/react-dismissable-layer",
  "@radix-ui/react-focus-guards",
  "@radix-ui/react-focus-scope",
  "@radix-ui/react-id",
  "@radix-ui/react-popover",
  "@radix-ui/react-popper",
  "@radix-ui/react-portal",
  "@radix-ui/react-presence",
  "@radix-ui/react-primitive",
  "@radix-ui/react-roving-focus",
  "@radix-ui/react-slot",
  "@radix-ui/react-tabs",
  "@radix-ui/react-use-callback-ref",
  "@radix-ui/react-use-controllable-state",
  "@radix-ui/react-use-escape-keydown",
  "@radix-ui/react-use-layout-effect",
  "@radix-ui/react-use-size",
  "@upsetjs/venn.js",
  "aria-hidden",
  "browser-fs-access",
  "canvas-roundrect-polyfill",
  "cose-base",
  "crc-32",
  "cytoscape",
  "cytoscape-cose-bilkent",
  "cytoscape-fcose",
  "d3",
  "d3-array",
  "d3-axis",
  "d3-brush",
  "d3-chord",
  "d3-color",
  "d3-contour",
  "d3-delaunay",
  "d3-dispatch",
  "d3-drag",
  "d3-dsv",
  "d3-ease",
  "d3-fetch",
  "d3-force",
  "d3-format",
  "d3-geo",
  "d3-hierarchy",
  "d3-interpolate",
  "d3-path",
  "d3-polygon",
  "d3-quadtree",
  "d3-random",
  "d3-sankey",
  "d3-scale",
  "d3-scale-chromatic",
  "d3-selection",
  "d3-shape",
  "d3-time",
  "d3-time-format",
  "d3-timer",
  "d3-transition",
  "d3-zoom",
  "dagre-d3-es",
  "dayjs",
  "detect-node-es",
  "dompurify",
  "es-toolkit",
  "es6-promise-pool",
  "fastdom",
  "fuzzy",
  "get-nonce",
  "hachure-fill",
  "image-blob-reduce",
  "internmap",
  "jotai",
  "jotai-scope",
  "khroma",
  "layout-base",
  "lodash-es",
  "lodash.debounce",
  "lodash.throttle",
  "mermaid",
  "nanoid",
  "open-color",
  "pako",
  "path-data-parser",
  "perfect-freehand",
  "pica",
  "png-chunk-text",
  "png-chunks-encode",
  "png-chunks-extract",
  "points-on-curve",
  "points-on-path",
  "react-remove-scroll",
  "react-remove-scroll-bar",
  "react-style-singleton",
  "roughjs",
  "sliced",
  "stylis",
  "ts-dedent",
  "tslib",
  "tunnel-rat",
  "use-callback-ref",
  "use-sidecar",
  "uuid",
  "zustand",
] as const;

const whiteboardPackages: ReadonlySet<string> = new Set(
  WHITEBOARD_PACKAGE_NAMES,
);

export function whiteboardPackageName(moduleId: string): string | undefined {
  const normalized = moduleId.replaceAll("\\", "/");
  // Use the final node_modules segment for pnpm and scoped package paths.
  const marker = "/node_modules/";
  const index = normalized.lastIndexOf(marker);
  if (index === -1) {
    return undefined;
  }
  const packagePath = normalized.slice(index + marker.length);
  const segments = packagePath.split("/");
  const name = packagePath.startsWith("@")
    ? segments.slice(0, 2).join("/")
    : segments[0];
  return name !== undefined && whiteboardPackages.has(name) ? name : undefined;
}

export function isWhiteboardEditorModule(moduleId: string): boolean {
  return moduleId
    .replaceAll("\\", "/")
    .endsWith(WHITEBOARD_CHUNK.editorModulePath);
}

export function isWhiteboardModule(moduleId: string): boolean {
  return (
    isWhiteboardEditorModule(moduleId) ||
    whiteboardPackageName(moduleId) !== undefined
  );
}
