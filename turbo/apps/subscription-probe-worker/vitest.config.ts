import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    name: "@okouai/subscription-probe-worker",
    globals: true,
    environment: "node",
  },
});
