import { describe, expect, it } from "vitest";
import { isGoogleOAuthConnectorSlug } from "../google";

const EXPECTED_GOOGLE_OAUTH_SLUGS = [
  "chrome-extension",
  "gmail",
  "google-ads",
  "google-analytics",
  "google-calendar",
  "google-cloud",
  "google-contacts",
  "google-docs",
  "google-drive",
  "google-forms",
  "google-maps",
  "google-meet",
  "google-play",
  "google-postmaster",
  "google-search-console",
  "google-sheets",
  "google-workspace-drive-mcp",
  "google-workspace-slides-mcp",
  "google-workspace-docs-mcp",
  "google-workspace-sheets-mcp",
  "google-workspace-calendar-mcp",
  "google-workspace-people-mcp",
  "youtube",
] as const;

describe("isGoogleOAuthConnectorSlug", () => {
  it("recognizes every built-in Google OAuth connector", () => {
    for (const slug of EXPECTED_GOOGLE_OAUTH_SLUGS) {
      expect(isGoogleOAuthConnectorSlug(slug)).toBe(true);
    }
  });

  it("rejects non-Google connectors and arbitrary strings", () => {
    for (const slug of [
      "github",
      "hubspot",
      "lark",
      "notion",
      "slack",
      "test-oauth",
      "google",
      "",
    ]) {
      expect(isGoogleOAuthConnectorSlug(slug)).toBe(false);
    }
  });
});
