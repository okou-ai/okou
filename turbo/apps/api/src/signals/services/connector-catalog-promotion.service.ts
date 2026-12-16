import type { CatalogEntry } from "@okouai/connectors/connector-catalog/entry-columns";
import {
  serviceServers,
  mcpEndpointFirewallBase,
} from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import { isDeepStrictEqual } from "node:util";
import { command } from "ccstate";
import { eq, sql } from "drizzle-orm";
import type { CatalogPromotion } from "@okouai/api-contracts/contracts/cron";
import {
  CATALOG_V5,
  CATALOG_V5_ACTIVE_KEY,
} from "@okouai/connectors/connector-catalog/artifacts/v5";
import {
  CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
  parseConnectorCatalogActivePointer,
  validateCatalogV5Candidate,
} from "@okouai/connectors/connector-catalog/artifacts/loader";
import { CONNECTOR_CATALOG_MAX_RAW_BYTES } from "@okouai/connectors/connector-catalog/contracts";
import {
  connectorCatalog,
  connectorCatalogEntries as entries,
} from "@okouai/db/runtime/connector-catalog";
import { settle } from "../utils";
import { db$, writeDb$ } from "../external/db";
import { downloadS3BufferWithMaxBytes } from "../external/s3";
import { acceptedConnectorCatalogRelease$ } from "./connector-catalog-release.service";
import { connectorCatalogSource } from "./connector-catalog-source";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { publishRunCatalogSnapshot$ } from "./connector-catalog-run-snapshot.service";

type ServiceEntry = Pick<CatalogEntry, "firewall"> & {
  mcp?: CatalogEntry["mcp"] | null;
};

function serviceRoute(entry: ServiceEntry, endpoint: string) {
  const network =
    entry.firewall.kind === "mcp" ? entry.firewall.http : entry.firewall;
  if (!network || network.kind === "none") {
    return undefined;
  }
  const base = mcpEndpointFirewallBase(endpoint);
  return network.config.apis.find((api) => {
    return api.base === base;
  });
}

// Keep existing resource URLs (including queries) and credential templates
// intact when the candidate adds more routes to an existing account.
function retainsServices(old: ServiceEntry, candidate: ServiceEntry) {
  const current = serviceServers(candidate.mcp);
  return serviceServers(old.mcp).every(({ endpoint }) => {
    return (
      current.some((target) => {
        return target.endpoint === endpoint;
      }) &&
      isDeepStrictEqual(
        serviceRoute(old, endpoint),
        serviceRoute(candidate, endpoint),
      )
    );
  });
}

// Prepare immutable entries, Skills and the Run snapshot before publishing a pointer.
const prepareCatalog$ = command(
  async ({ get, set }, request: CatalogPromotion, signal: AbortSignal) => {
    const { bucket } = connectorCatalogSource();
    const pointer = parseConnectorCatalogActivePointer(
      await get(
        downloadS3BufferWithMaxBytes(
          bucket,
          CATALOG_V5_ACTIVE_KEY,
          CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
          signal,
        ),
      ),
      CATALOG_V5,
    );
    if (pointer.catalogDigest !== request.catalogHash) {
      return null;
    }
    const rawBytes = await get(
      downloadS3BufferWithMaxBytes(
        bucket,
        pointer.catalogKey,
        CONNECTOR_CATALOG_MAX_RAW_BYTES,
        signal,
      ),
    );
    signal.throwIfAborted();
    const candidate = validateCatalogV5Candidate({ pointer, rawBytes });
    const rows = await get(db$)
      .select({
        slug: entries.slug,
        authMethods: entries.authMethods,
        mcp: entries.mcp,
        skill: entries.skill,
        firewall: entries.firewall,
      })
      .from(entries)
      .where(eq(entries.hash, request.baselineHash));
    signal.throwIfAborted();
    const prior = new Map(
      rows.map((row) => {
        return [row.slug, row];
      }),
    );
    for (const connector of candidate.entries) {
      const old = prior.get(connector.slug);
      prior.delete(connector.slug);
      if (!old) {
        continue;
      }
      if (
        !isDeepStrictEqual(old.authMethods, connector.authMethods) ||
        !retainsServices(old, connector)
      ) {
        return null;
      }
      if (connector.firewall.kind === "mcp" || connector.mcp) {
        continue;
      }
      const priorFirewall =
        old.firewall.kind === "generated"
          ? { ...old.firewall, kind: "http" }
          : old.firewall;
      if (
        !isDeepStrictEqual(priorFirewall, connector.firewall) ||
        !isDeepStrictEqual(old.skill, connector.skill)
      ) {
        return null;
      }
    }
    if (prior.size) {
      return null;
    }
    const hash = request.catalogHash;
    await set(
      prepareImmutableCatalogEntries$,
      { artifact: { connectors: candidate.entries }, hash },
      signal,
    );
    await set(prepareConnectorCatalogSkillBundles$, hash, signal);
    await set(
      publishRunCatalogSnapshot$,
      { schemaVersion: CATALOG_V5, hash },
      signal,
    );
    signal.throwIfAborted();
    return pointer.catalogVersion;
  },
);

// Only an explicit promotion can create the v5 pointer. A stale baseline or
// another publication winning the same primary key leaves the serving catalog intact.
export const promoteConnectorCatalog$ = command(
  async ({ get, set }, request: CatalogPromotion, signal: AbortSignal) => {
    const current = await get(acceptedConnectorCatalogRelease$);
    signal.throwIfAborted();
    if (
      current?.schemaVersion !== 4 ||
      current.catalogDigest !== request.baselineHash
    ) {
      return false;
    }
    const prepared = await settle(
      set(prepareCatalog$, request, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!prepared.ok || !prepared.value) {
      return false;
    }
    // Hold the matching v4 row through this insert. If a sync is updating it,
    // PostgreSQL waits and rechecks the hash against the committed row.
    const { rowCount } = await set(writeDb$).execute(sql`
      INSERT INTO ${connectorCatalog} (schema_version, hash, pin_hash, catalog_version)
      SELECT ${CATALOG_V5}, ${request.catalogHash}, ${request.catalogHash}, ${prepared.value}
      FROM ${connectorCatalog}
      WHERE schema_version = 4 AND hash = ${request.baselineHash}
      FOR SHARE
      ON CONFLICT (schema_version) DO NOTHING
    `);
    signal.throwIfAborted();
    return rowCount === 1;
  },
);
