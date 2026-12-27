import { isConnectorOAuthTelemetryUrl } from "../connector-oauth-telemetry";
import { describe, expect, it } from "vitest";
import {
  containsCredentialPathUrl,
  isCredentialPathUrl,
} from "../outbound-telemetry";

describe("outbound telemetry", () => {
  it("detects credential-bearing URLs before capture and inside parent errors", () => {
    const sensitiveUrls = [
      "https://api.push.apple.com/3/device/fixture-token",
      "https://api.sandbox.push.apple.com:443/3/device/fixture-token",
      "https://api.telegram.org/botfixture-token/sendMessage",
      "https://api.telegram.org/file/botfixture-token/file",
      "https://api.hubapi.com/oauth/v1/access-tokens/fixture-token",
      "https://dashboard.stripe.com/stripecli/auth/fixture-token",
      "https://discord.com/api/v10/interactions/123/fixture-token/callback",
      "https://discord.com/api/v10/webhooks/123/fixture-token/messages/@original",
      "https://hooks.slack.com/actions/123/fixture-token",
      "https://hooks.slack-gov.com/actions/123/fixture-token",
    ];
    for (const url of sensitiveUrls) {
      expect(isCredentialPathUrl(url)).toBeTruthy();
      expect(
        containsCredentialPathUrl({ message: `Failed for "${url}"` }),
      ).toBeTruthy();
    }
    expect(
      isCredentialPathUrl("https://discord.com/api/v10/channels/123"),
    ).toBeFalsy();
    expect(
      isCredentialPathUrl("https://dashboard.stripe.com/stripecli/auth"),
    ).toBeFalsy();
  });
});

describe("Connector OAuth telemetry", () => {
  it("excludes return tickets, SDK proofs and callback grants while retaining ordinary account reads", () => {
    for (const url of [
      "/api/connector-oauth/returns",
      "https://api.okou.ai/api/connector-oauth/%63omplete/",
      "/api/connectors/automatic/callback?code=private",
      "/api/custom-connectors/oauth2/callback",
      "/api/connectors/github/callback",
      "/connectors/oauth/return#ticket=private",
    ]) {
      expect(isConnectorOAuthTelemetryUrl(url)).toBeTruthy();
    }
    expect(isConnectorOAuthTelemetryUrl("/api/connector-accounts")).toBeFalsy();
  });
});
