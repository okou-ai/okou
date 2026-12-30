import type { Plugin } from "vite";

import { transformClerkCoreScriptUrls } from "./clerk-html-transform.ts";

function requireEnvironmentValue(
  environment: Record<string, unknown>,
  name: string,
): void {
  const value = environment[name];
  if (typeof value !== "string" || !value) {
    throw new Error(`Missing ${name} environment variable`);
  }
}

export function clerkCoreHtmlPlugin(): Plugin {
  return {
    name: "platform-clerk-core-html",
    configResolved(config) {
      requireEnvironmentValue(config.env, "VITE_CLERK_PUBLISHABLE_KEY_PREVIEW");
      requireEnvironmentValue(config.env, "VITE_CLERK_PUBLISHABLE_KEY_PROD");
    },
    transformIndexHtml: {
      order: "pre",
      handler: transformClerkCoreScriptUrls,
    },
  };
}
