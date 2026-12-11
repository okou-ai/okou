import { defineConfig } from "vitest/config";

// Rust node ↔ TypeScript client interop. Needs a built okou-gateway binary
// (OKOU_GATEWAY_BIN, default crates/target/debug/okou-gateway).
export default defineConfig({
  test: {
    globals: true,
    environment: "node",
    include: ["src/**/*.interop.ts"],
    testTimeout: 30_000,
    hookTimeout: 30_000,
  },
});
