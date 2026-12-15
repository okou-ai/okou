import { performance } from "node:perf_hooks";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  contentBundleSchema,
  type ContentBundle,
} from "@okouai/api-contracts/contracts/content-bundle";
import {
  customConnectorSlugSchema,
  type CustomConnectorSlug,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { getCustomConnectorSkillName } from "@okouai/core/storage-names";
import { computed, type Computed } from "ccstate";
import { logger } from "../../lib/log";
import type { RunConnectorCatalogCapture } from "./connector-catalog-entries.service";
import {
  connectorScopeForRuntimeSnapshot,
  getConnectorRuntimeConnector,
  type ConnectorExecutionRuntimeSelection,
} from "./connector-catalog-runtime.service";
import type { ExecutionConnectorSelection } from "./execution-connector-selection";

interface AuthorizedConnectorSkill {
  readonly skillName: string;
  readonly contentBundle: ContentBundle;
}

const log = logger("api:authorized-connector-skills");

function availableSkillBundle(
  connectorId: string,
  skillName: string,
  contentBundle: ContentBundle | null,
): AuthorizedConnectorSkill | null {
  if (!contentBundle) {
    log.warn("Connector Skill bundle is unavailable", { connectorId });
    return null;
  }
  const bundle = contentBundleSchema.safeParse(contentBundle);
  if (!bundle.success) {
    log.warn("Connector Skill bundle is invalid", { connectorId });
    return null;
  }
  return { skillName, contentBundle: bundle.data };
}

type AuthorizedConnector =
  | {
      readonly kind: "builtin";
      readonly connectorSlug: ConnectorSlug;
      readonly isMcp: boolean;
      readonly skill: AuthorizedConnectorSkill | null;
    }
  | {
      readonly kind: "custom";
      readonly customConnectorId: string;
      readonly connectorSlug: CustomConnectorSlug;
      readonly isMcp: boolean;
      readonly skill: AuthorizedConnectorSkill | null;
    };

export type AuthorizedConnectors = readonly AuthorizedConnector[];

interface AuthorizedConnectorSources {
  readonly connectors: AuthorizedConnectors;
  readonly catalogQuery: RunConnectorCatalogCapture["query"] | null;
  readonly readyAt: number;
  readonly projectionMs: number;
}

/** Build authorized connector skill bundles from member selection and catalog metadata. */
export function createAuthorizedConnectors(
  selection$: Computed<Promise<ExecutionConnectorSelection>>,
  catalogCapture$: Computed<Promise<RunConnectorCatalogCapture | null>>,
): Computed<Promise<AuthorizedConnectorSources>> {
  return computed(async (get) => {
    const [{ scope, customConnectors }, capture] = await Promise.all([
      get(selection$),
      get(catalogCapture$),
    ]);
    const projectionStartedAt = performance.now();
    if (
      scope.allowedConnectorSlugs.length === 0 &&
      scope.allowedCustomConnectorIds.length === 0
    ) {
      return {
        connectors: [],
        catalogQuery: null,
        readyAt: projectionStartedAt,
        projectionMs: 0,
      };
    }
    if (!capture) {
      throw new Error("Scoped connector catalog is missing from bootstrap");
    }
    const { catalog, skillPublications, query } = capture;
    const builtinSlugs = connectorScopeForRuntimeSnapshot(
      scope,
      catalog,
    ).allowedConnectorSlugs;
    const connectors = authorizedConnectorsFromBundles({
      builtinSlugs,
      customConnectors,
      catalog,
      skillPublications,
    });
    const readyAt = performance.now();
    return {
      connectors,
      catalogQuery: query,
      readyAt,
      projectionMs: readyAt - projectionStartedAt,
    };
  });
}

function authorizedConnectorsFromBundles({
  builtinSlugs,
  customConnectors,
  catalog,
  skillPublications,
}: {
  readonly builtinSlugs: readonly ConnectorSlug[];
  readonly customConnectors: ExecutionConnectorSelection["customConnectors"];
  readonly catalog: ConnectorExecutionRuntimeSelection;
  readonly skillPublications: RunConnectorCatalogCapture["skillPublications"];
}): AuthorizedConnectors {
  const authorized: AuthorizedConnector[] = builtinSlugs.map(
    (connectorSlug) => {
      const connector = getConnectorRuntimeConnector(catalog, connectorSlug);
      if (!connector) {
        throw new Error(
          "Authorized connector is missing from captured catalog",
        );
      }
      const publication = skillPublications.get(connectorSlug);
      return {
        kind: "builtin",
        connectorSlug,
        isMcp:
          catalog.toolSlugs?.has(connectorSlug) === true ||
          connector.catalogConnector.mcp !== undefined,
        skill:
          connector.skillSourceVersionId === null
            ? null
            : availableSkillBundle(
                connectorSlug,
                connectorSlug,
                publication?.sourceVersionId === connector.skillSourceVersionId
                  ? publication.bundle
                  : null,
              ),
      };
    },
  );
  for (const connector of customConnectors) {
    const slug = customConnectorSlugSchema.safeParse(connector.connectorSlug);
    if (slug.success) {
      authorized.push({
        kind: "custom",
        customConnectorId: connector.customConnectorId,
        connectorSlug: slug.data,
        isMcp: connector.isMcp,
        skill: connector.hasSkill
          ? availableSkillBundle(
              connector.customConnectorId,
              getCustomConnectorSkillName(
                slug.data,
                connector.customConnectorId,
              ),
              connector.skillContentBundle,
            )
          : null,
      });
    }
  }
  return authorized;
}
