import type { BuiltinConnectorSearchItem } from "@okouai/api-contracts/contracts/connectors";
import { isIntegrationManagedCustomConnectorProviderAdapter } from "@okouai/api-contracts/contracts/custom-connectors";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { computed, type Computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import { db$ } from "../external/db";
import { customConnectorVisibleTo } from "./custom-connector-access";

export interface SearchableConnector {
  readonly slug: string;
  readonly label: string;
  readonly description: string;
  readonly category: string;
  readonly tags: readonly string[];
  readonly generation: readonly string[];
  readonly authMethods: readonly {
    readonly id: string;
    readonly label: string;
    readonly description: string | null;
  }[];
  readonly custom?: BuiltinConnectorSearchItem["custom"];
}

/** Discovery needs neither authored skill text nor OAuth configuration. */
export function customSearchCandidates(
  scope$: Computed<{ orgId: string; userId: string }>,
) {
  return computed(async (get): Promise<SearchableConnector[]> => {
    const owner = get(scope$);
    const rows = await get(db$)
      .select({
        id: orgCustomConnectors.id,
        slug: orgCustomConnectors.slug,
        label: orgCustomConnectors.displayName,
        transport: orgCustomConnectors.mcpTransport,
        adapter: orgCustomConnectorOauthConfigs.providerAdapter,
      })
      .from(orgCustomConnectors)
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(orgCustomConnectors.orgId, owner.orgId),
          customConnectorVisibleTo(owner.userId),
        ),
      );
    return rows.map((row) => {
      return {
        slug: row.slug,
        label: row.label,
        description: "",
        category: "custom",
        tags: [],
        generation: [],
        authMethods: [],
        custom: {
          id: row.id,
          kind: row.transport === null ? "http" : "mcp",
          integrationManaged:
            isIntegrationManagedCustomConnectorProviderAdapter(row.adapter),
        },
      };
    });
  });
}

function match(value: string, keyword: string, exact: number, partial: number) {
  const lower = value.toLowerCase();
  return lower === keyword ? exact : lower.includes(keyword) ? partial : 0;
}

const tokenBoundary = /[_\s-]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])/u;

function tokens(text: string) {
  return text
    .split(tokenBoundary)
    .filter(Boolean)
    .map((token) => {
      return token.toLowerCase();
    });
}

function queryTerms(query: string) {
  const keyword = query.toLowerCase();
  const identifier = /^[a-z0-9_]+$/u.test(keyword) && keyword.includes("_");
  return {
    keyword,
    identifier,
    terms: new Set(identifier ? [] : tokens(query)),
  };
}

/** A connector scores only when its text contains at least one of these. */
export function connectorSearchTerms(query: string): readonly string[] {
  const { keyword, terms } = queryTerms(query);
  return [...new Set([keyword, ...terms])];
}

/** Apply the CLI's ranking tiers only to public metadata and visible auth methods. */
export function connectorScorer(query: string) {
  const { keyword, identifier, terms } = queryTerms(query);
  const singleTerm = terms.size === 1 ? [...terms][0] : undefined;

  return (connector: SearchableConnector): number => {
    if (keyword.startsWith("custom:")) {
      return connector.custom?.id === keyword.slice(7) ? 100 : 0;
    }
    let score = Math.max(
      match(connector.slug, keyword, 100, 50),
      match(connector.label, keyword, 80, 50),
      match(connector.category, keyword, 55, 20),
      match(connector.description, keyword, 15, 15),
    );
    for (const tag of connector.tags) {
      if (!identifier || !tag.includes("_")) {
        score = Math.max(score, match(tag, keyword, 70, 25));
      }
    }
    for (const source of connector.generation) {
      score = Math.max(score, match(source, keyword, 65, 25));
    }
    for (const method of connector.authMethods) {
      score = Math.max(
        score,
        match(method.id, keyword, 60, 20),
        match(method.label, keyword, 60, 20),
      );
    }
    // Word matches support multi-part queries without outranking exact names.
    // Skip tokenization for fields that cannot contribute to this query.
    if (score >= Math.min(terms.size * 10, 70)) {
      return score;
    }
    const matched = new Set<string>();
    function collect(text: string) {
      if (singleTerm && !text.toLowerCase().includes(singleTerm)) {
        return;
      }
      for (const token of tokens(text)) {
        if (terms.has(token)) {
          matched.add(token);
        }
      }
    }
    if (terms.size > 1) {
      collect(connector.slug);
      collect(connector.label);
      collect(connector.category);
      collect(connector.description);
      for (const tag of connector.tags) {
        collect(tag);
      }
      for (const source of connector.generation) {
        collect(source);
      }
    }
    for (const method of connector.authMethods) {
      if (terms.size > 1) {
        collect(method.id);
        collect(method.label);
      }
      if (method.description) {
        collect(method.description);
      }
    }
    return Math.max(score, Math.min(matched.size * 10, 70));
  };
}
