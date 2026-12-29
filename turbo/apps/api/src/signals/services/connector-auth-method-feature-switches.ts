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
  "app-store-connect\0individual-key": FeatureSwitchKey.AppStoreConnect,
  "app-store-connect\0team-key": FeatureSwitchKey.AppStoreConnect,
  "chrome-extension\0oauth": FeatureSwitchKey.ChromeWebStoreOAuth,
  "docusign\0oauth": FeatureSwitchKey.DocuSignConnector,
  "google-postmaster\0oauth": FeatureSwitchKey.GooglePostmasterConnector,
  "google-workspace-drive-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-drive-mcp",
  ),
  "google-workspace-slides-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-slides-mcp",
  ),
  "google-workspace-docs-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-docs-mcp",
  ),
  "google-workspace-sheets-mcp\0oauth": googleRemediationSwitch(
    "google-workspace-sheets-mcp",
  ),
  "google-gmail-mcp\0oauth": googleRemediationSwitch("google-gmail-mcp"),
  "paypal\0api-token": FeatureSwitchKey.PayPalConnector,
  "ramp\0oauth": FeatureSwitchKey.RampConnector,
  "spotify\0oauth": FeatureSwitchKey.SpotifyConnector,
  "test-oauth\0api": FeatureSwitchKey.TestOauthConnector,
  "test-oauth\0api-token": FeatureSwitchKey.TestOauthConnector,
  "test-oauth\0oauth": FeatureSwitchKey.TestOauthConnector,
  "test-oauth-device\0api": FeatureSwitchKey.TestOauthConnector,
  "test-oauth-device\0oauth": FeatureSwitchKey.TestOauthConnector,
  "zoom\0oauth": FeatureSwitchKey.ZoomConnector,
});

export function connectorAuthMethodFeatureSwitch(
  connectorSlug: ConnectorSlug,
  authMethodId: ConnectorAuthMethodId,
): FeatureSwitchKey | undefined {
  return FEATURE_SWITCH_BY_AUTH_METHOD[`${connectorSlug}\0${authMethodId}`];
}
