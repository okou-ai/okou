import { defineConfig } from "vitest/config";

// Rust node ↔ TypeScript client interop. Build crates/target/debug/okou-node first.
export default defineConfig({
  test: {
    globals: true,
    environment: "node",
    include: ["src/**/*.interop.ts"],
    testTimeout: 30_000,
    hookTimeout: 30_000,
  },
});
