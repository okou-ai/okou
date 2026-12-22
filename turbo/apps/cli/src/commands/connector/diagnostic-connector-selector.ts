import { uuid } from "zod";

import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  getConnectorCatalogDetail,
  listConnectorCatalog,
  listCustomConnectors,
} from "../../lib/api/domains/connectors";
import {
  findConnectorBySelector,
  parseConnectorSelector,
  type ConnectorSelectorIdentity,
} from "./connector-selector";
import { resolveCustomConnectorId } from "./custom-connector-selector";

export async function resolveDiagnosticConnectorSelector(
  selector: string,
): Promise<string> {
  const { kind, value } = parseConnectorSelector(selector);
  if (kind === "custom") {
    return `custom:${await resolveCustomConnectorId(selector)}`;
  }
  // A UUID can name both a custom connector and a built-in slug. Static
  // catalog routes also take precedence over the dynamic detail path.
  const slug = value.toLowerCase();
  const couldBeCustomId = kind !== "builtin" && uuid().safeParse(value).success;
  if (
    !couldBeCustomId &&
    connectorSlugSchema.safeParse(slug).success &&
    !Object.values(connectorCatalogContract).some((route) => {
      return route.path === `${connectorCatalogContract.list.path}/${slug}`;
    })
  ) {
    const detail = await getConnectorCatalogDetail(slug);
    if (detail) return detail.slug;
  }
  const catalog = await listConnectorCatalog({ selector: value });
  const identities: ConnectorSelectorIdentity[] = catalog.connectors.map(
    (connector) => {
      return { kind: "builtin", slug: connector.slug, label: connector.label };
    },
  );
  const hasBuiltinSlug = identities.some((identity) => {
    return identity.slug.toLowerCase() === value.toLowerCase();
  });
  if (kind !== "builtin" && (couldBeCustomId || !hasBuiltinSlug)) {
    const customConnectors = await listCustomConnectors();
    identities.push(
      ...customConnectors.map((connector): ConnectorSelectorIdentity => {
        return {
          kind: "custom",
          id: connector.id,
          slug: connector.slug,
          label: connector.displayName,
        };
      }),
    );
  }
  const identity = findConnectorBySelector(identities, selector, (item) => {
    return item;
  });
  if (!identity) {
    throw new Error(
      `Unknown or unavailable connector selector: ${selector}\nRun: okou connector list`,
    );
  }
  return identity.kind === "custom" ? `custom:${identity.id}` : identity.slug;
}
