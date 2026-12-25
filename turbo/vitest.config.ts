import { defineConfig } from "vitest/config";
import PerfReporter, { DurationGuardReporter } from "./vitest-perf-reporter.ts";
import { WeightedShardSequencer } from "./vitest-shard-sequencer.ts";

export default defineConfig({
  test: {
    globals: true,
    passWithNoTests: true,
    sequence: {
      sequencer: WeightedShardSequencer,
    },
    env: {
      TZ: "UTC",
    },

    coverage: {
      provider: "v8",
      reporter: ["text", "json", "html"],
      exclude: [
        "node_modules/**",
        "**/*.config.*",
        "**/coverage/**",
        "**/*.d.ts",
        "**/*.spec.{ts,tsx,js,jsx}",
        "**/*.test.{ts,tsx,js,jsx}",
        "**/__tests__/**",
        "**/.next/**",
        "**/dist/**",
        "packages/eslint-config/*.js",
      ],
    },

    reporters: process.env.CI
      ? ["default", "github-actions", new DurationGuardReporter()]
      : process.env.VITEST_PERF
        ? ["default", new PerfReporter()]
        : ["default"],

    projects: [
      "packages/*",
      "apps/*",
      // Native Chromium scenarios run through the package-owned Playwright command.
      "!apps/browser-extension",
    ],
  },
});
