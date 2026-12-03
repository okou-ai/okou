import { connectorCatalogAuthMethodSchema } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { describe, expect, it } from "vitest";

import { resolveBuiltinConnectorCredentialAccess } from "../signals/services/builtin-connector-credential-access.service";
import { materializeConnectorRuntimeAuthLookup } from "../signals/services/connector-catalog-runtime.service";

const authMethod = connectorCatalogAuthMethodSchema.parse({
  id: "oauth",
  label: "Connect",
  description: "Connect a Vercel account",
  visible: true,
  client: {
    clientRegistration: "static",
    clientType: "confidential",
    clientIdEnv: "VERCEL_OAUTH_CLIENT_ID",
    clientSecretEnv: "VERCEL_OAUTH_CLIENT_SECRET",
  },
  storage: {
    version: 2,
    secrets: ["VERCEL_ACCESS_TOKEN"],
    variables: ["VERCEL_INSTALLATION_ID"],
  },
  grant: {
    kind: "auth-code",
    callbackOrigin: "web",
    scopes: [],
    outputs: {
      accessToken: "$secrets.VERCEL_ACCESS_TOKEN",
      installationId: "$vars.VERCEL_INSTALLATION_ID",
    },
  },
  access: {
    kind: "refresh-token",
    envBindings: { VERCEL_TOKEN: "$secrets.VERCEL_ACCESS_TOKEN" },
    inputs: { installationId: "$vars.VERCEL_INSTALLATION_ID" },
    outputs: { accessToken: "$secrets.VERCEL_ACCESS_TOKEN" },
    refreshableSecrets: ["VERCEL_ACCESS_TOKEN"],
  },
  revoke: { kind: "none" },
});

describe("Vercel connector credential compatibility", () => {
  it.each([
    [1, "static"],
    [2, "refresh-token"],
  ] as const)(
    "reads v%s accounts with %s access under the new catalog",
    (storageVersion, kind) => {
      const snapshot = materializeConnectorRuntimeAuthLookup({
        connectors: [{ slug: "vercel", authMethods: [authMethod] }],
        filteredMethodKeys: new Set(),
      });
      const result = resolveBuiltinConnectorCredentialAccess({
        snapshot,
        stored: {
          authMethodId: "oauth",
          connectorId: "connector",
          connectorSlug: "vercel",
          orgId: "org",
          userId: "user",
          storageVersion,
        },
      });
      expect(result).toMatchObject({
        kind: "ok",
        access: {
          storageVersion,
          runtimeMethod: { method: { access: { kind } } },
        },
      });
    },
  );
});
