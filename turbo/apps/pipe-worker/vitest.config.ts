import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    name: "@okouai/pipe-worker",
    globals: true,
    environment: "node",
    isolate: false,
  },
});
