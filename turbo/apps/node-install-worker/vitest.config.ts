import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    name: "@okouai/node-install-worker",
    globals: true,
    environment: "node",
  },
});
