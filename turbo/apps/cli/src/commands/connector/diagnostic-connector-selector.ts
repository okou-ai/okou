import { uuid } from "zod";

import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorCheckDiagnosticResult } from "@okouai/api-contracts/contracts/connector-check";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  diagnoseConnectorCheckWithContext,
  getConnectorCatalogDetail,
  listConnectorCatalog,
  listCustomConnectors,
  type ConnectorDiagnosticRequest,
} from "../../lib/api/domains/connectors";
import {
  findConnectorBySelector,
  parseConnectorSelector,
  type ConnectorSelectorIdentity,
} from "./connector-selector";
import { resolveCustomConnectorId } from "./custom-connector-selector";

function confirmsVisibleBuiltin(
  diagnostic: ConnectorCheckDiagnosticResult,
  slug: string,
) {
  return (
    diagnostic.outcome === "resolved" &&
    diagnostic.mode === "url" &&
    diagnostic.connector.visibility === "available" &&
    diagnostic.connector.target.kind === "builtin" &&
    diagnostic.connector.target.connectorSlug === slug
  );
}

export async function diagnoseWithConnectorSelector<
  Request extends ConnectorDiagnosticRequest,
>(
  {
    connector: selector,
    url,
  }: { readonly connector?: string; readonly url?: string },
  buildRequest: (connector: string | undefined) => Request | Promise<Request>,
  includeRunAccount = false,
) {
  async function diagnose(connector: string | undefined) {
    const request = await buildRequest(connector);
    const result = await diagnoseConnectorCheckWithContext(
      request,
      includeRunAccount,
    );
    return { request, ...result };
  }
  if (selector === undefined) return diagnose(undefined);
  const { kind, value } = parseConnectorSelector(selector);
  if (kind === "custom") {
    return diagnose(`custom:${await resolveCustomConnectorId(selector)}`);
  }
  // A UUID can name both a custom connector and a built-in slug. Static
  // catalog routes also take precedence over the dynamic detail path.
  const slug = value.toLowerCase();
  const couldBeCustomId = kind !== "builtin" && uuid().safeParse(value).success;
  let attempt: Awaited<ReturnType<typeof diagnose>> | undefined;
  if (
    !couldBeCustomId &&
    connectorSlugSchema.safeParse(slug).success &&
    !Object.values(connectorCatalogContract).some((route) => {
      return route.path === `${connectorCatalogContract.list.path}/${slug}`;
    })
  ) {
    if (url !== undefined) {
      attempt = await diagnose(slug);
      if (confirmsVisibleBuiltin(attempt.diagnostic, slug)) return attempt;
    }
    // A miss cannot distinguish a real slug from a label or a hidden
    // connector. Reuse the response if the catalog confirms the same target.
    if (await getConnectorCatalogDetail(slug)) return attempt ?? diagnose(slug);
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
  const resolved =
    identity.kind === "custom" ? `custom:${identity.id}` : identity.slug;
  return attempt && resolved === slug ? attempt : diagnose(resolved);
}
