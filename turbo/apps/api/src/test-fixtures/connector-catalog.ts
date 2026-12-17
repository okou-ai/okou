import { getConnectorAuthProviderRegistrationCapabilities } from "@okouai/connectors/auth-providers";
import { connectorCatalogArtifactSchema } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { prepareConnectorCatalog } from "@okouai/connectors/connector-catalog/artifacts/prepare";
import { validateConnectorCatalogArtifact } from "@okouai/connectors/connector-catalog/artifacts/relationships";
import { mockOptionalEnv } from "../lib/env";
import { connectorCatalogSource } from "../signals/services/connector-catalog-source";
import { API_TEST_CONNECTOR_CATALOG_ARTIFACT } from "./connector-catalog-artifact";

export const API_TEST_CONNECTOR_CATALOG = connectorCatalogArtifactSchema.parse(
  API_TEST_CONNECTOR_CATALOG_ARTIFACT,
);

const catalog = prepareConnectorCatalog(API_TEST_CONNECTOR_CATALOG);
validateConnectorCatalogArtifact(catalog);
export const API_TEST_CONNECTOR_ENTRIES = catalog.entries;

export const API_TEST_CONNECTOR_CATALOG_SOURCE = connectorCatalogSource();

export function mockApiTestConnectorProviderConfiguration(): void {
  const requiredNames = new Set(
    getConnectorAuthProviderRegistrationCapabilities().flatMap(
      (registration) => {
        return registration.requiredConfigurationNames;
      },
    ),
  );
  for (const name of requiredNames) {
    mockOptionalEnv(name, `api-test-${name.toLowerCase()}`);
  }
}
