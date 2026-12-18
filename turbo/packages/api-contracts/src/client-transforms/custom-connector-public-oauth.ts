import {
  customConnectorByIdContract,
  customConnectorOAuth2Contract,
  customConnectorsContract,
  customConnectorValuesContract,
  type CustomConnectorResponse,
} from "../contracts/custom-connectors";
import type { ClientResponseTransform } from "./types";

// Surface: old iOS app -> new API (docs/fallback.md Section 7).
// Installed iOS builds and the frozen submitted iOS 0.73.0 (252) contract predate
// `tokenEndpointAuthMethod: "none"` in `customConnectorResponseSchema` (iOS
// `ChatCustomConnector.OAuthConfig` only reads `providerAdapter`). Rewrite `"none"`
// to `"client_secret_post"` for iOS responses without affecting stored settings or
// web clients. Remove these transforms, route mounts, `ios.ts` entries, and tests
// once a published iOS release and enforced floor in `ios-client-compatibility.json`
// (and `ios-submission/build.json`) exclude pre-`"none"` contracts (#57518).
function iosCompatibleCustomConnector<T extends CustomConnectorResponse>(
  connector: T,
): T {
  if (
    connector.authMode !== "oauth" ||
    connector.oauthConfig.tokenEndpointAuthMethod !== "none"
  ) {
    return connector;
  }
  return {
    ...connector,
    oauthConfig: {
      ...connector.oauthConfig,
      tokenEndpointAuthMethod: "client_secret_post" as const,
    },
  };
}

export const customConnectorListPublicOAuthIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: customConnectorsContract.list.method,
      path: customConnectorsContract.list.path,
      status: 200,
      maxVersion: null,
      since: "#57489",
      transform: (body) => {
        const parsed = customConnectorsContract.list.responses[200].parse(body);
        return {
          ...parsed,
          connectors: parsed.connectors.map((connector) => {
            return iosCompatibleCustomConnector(connector);
          }),
        };
      },
    },
  ];

export const customConnectorGetPublicOAuthIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: customConnectorByIdContract.get.method,
      path: customConnectorByIdContract.get.path,
      status: 200,
      maxVersion: null,
      since: "#57489",
      transform: (body) => {
        const parsed =
          customConnectorByIdContract.get.responses[200].parse(body);
        return iosCompatibleCustomConnector(parsed);
      },
    },
  ];

export const customConnectorOAuthStartPublicOAuthIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: customConnectorOAuth2Contract.start.method,
      path: customConnectorOAuth2Contract.start.path,
      status: 200,
      maxVersion: null,
      since: "#57489",
      transform: (body) => {
        const parsed =
          customConnectorOAuth2Contract.start.responses[200].parse(body);
        if (parsed.result !== "connected") {
          return parsed;
        }
        return {
          ...parsed,
          connector: iosCompatibleCustomConnector(parsed.connector),
        };
      },
    },
  ];

export const customConnectorValuesSetPublicOAuthIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: customConnectorValuesContract.set.method,
      path: customConnectorValuesContract.set.path,
      status: 200,
      maxVersion: null,
      since: "#57489",
      transform: (body) => {
        const parsed =
          customConnectorValuesContract.set.responses[200].parse(body);
        return iosCompatibleCustomConnector(parsed);
      },
    },
  ];
