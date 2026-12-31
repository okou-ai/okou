import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  FeatureSwitchKey,
  googleRemediationSwitch,
} from "@okouai/core/feature-switch-key";

/**
 * Okou owns rollout associations. Deploy an association before publishing a
 * method that should be gated, and remove it when its switch graduates.
 */
const FEATURE_SWITCH_BY_AUTH_METHOD = Object.freeze<
  Record<string, FeatureSwitchKey | undefined>
>({
  "chrome-extension\0oauth": FeatureSwitchKey.ChromeWebStoreOAuth,
  "docusign\0oauth": FeatureSwitchKey.DocuSignConnector,
  "google-postmaster\0oauth": FeatureSwitchKey.GooglePostmasterConnector,
  "google-workspace-drive-mcp\0oauth": FeatureSwitchKey.GoogleOAuthRemediation,
  "google-workspace-slides-mcp\0oauth": FeatureSwitchKey.GoogleOAuthRemediation,
  "google-workspace-docs-mcp\0oauth": FeatureSwitchKey.GoogleOAuthRemediation,
  "google-workspace-sheets-mcp\0oauth": FeatureSwitchKey.GoogleOAuthRemediation,
  "google-workspace-calendar-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-calendar-mcp",
  ),
  "google-workspace-people-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-people-mcp",
  ),
  "google-gmail-mcp\0oauth": FeatureSwitchKey.GoogleOAuthRemediation,
  "paypal\0api-token": FeatureSwitchKey.PayPalConnector,
  "ramp\0oauth": FeatureSwitchKey.RampConnector,
  "spotify\0oauth": FeatureSwitchKey.SpotifyConnector,
  "test-oauth\0api": FeatureSwitchKey.TestOauthConnector,
  "test-oauth\0api-token": FeatureSwitchKey.TestOauthConnector,
  "test-oauth\0oauth": FeatureSwitchKey.TestOauthConnector,
  "test-oauth-device\0api": FeatureSwitchKey.TestOauthConnector,
  "test-oauth-device\0oauth": FeatureSwitchKey.TestOauthConnector,
});

export function connectorAuthMethodFeatureSwitch(
  connectorSlug: ConnectorSlug,
  authMethodId: ConnectorAuthMethodId,
): FeatureSwitchKey | undefined {
  return FEATURE_SWITCH_BY_AUTH_METHOD[`${connectorSlug}\0${authMethodId}`];
}
