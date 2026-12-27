import { defineConfig } from "vitest/config";
import baseConfig from "./vitest.config.ts";

export default defineConfig({
  ...baseConfig,
  test: {
    ...baseConfig.test,
    name: "api-cli-parity",
    include: [
      // A Runner-only CLI upgrade must also update the model picker's versions.
      "src/signals/routes/__tests__/models-v2.test.ts",
      "src/signals/routes/__tests__/subscription-usage-cli-parity.cli-parity.test.ts",
    ],
    exclude: ["node_modules/**", "dist/**"],
  },
});
