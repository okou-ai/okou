import { defineConfig } from "vitest/config";

// Rust node ↔ TypeScript client interop. Build okou-node with --features dev-relay for the loopback Ably peer.
export default defineConfig({
  test: {
    globals: true,
    environment: "node",
    include: ["src/**/*.interop.ts"],
    testTimeout: 30_000,
    hookTimeout: 30_000,
  },
});
