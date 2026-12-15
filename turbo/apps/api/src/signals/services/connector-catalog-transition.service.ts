import { isDeepStrictEqual } from "node:util";
import { command } from "ccstate";
import { eq, sql } from "drizzle-orm";
import type { CatalogTransition } from "@okouai/api-contracts/contracts/cron";
import {
  CATALOG_V5_ACTIVE_KEY,
  type CatalogPermissionDefinition,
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
import { connectorCatalogSource } from "./connector-catalog-source";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { publishRunCatalogSnapshot$ } from "./connector-catalog-run-snapshot.service";

// The producer cannot promote a catalog by publishing active.json.
const stageCatalog$ = command(
  async ({ get, set }, request: CatalogTransition, signal: AbortSignal) => {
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
      5,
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
    const definitions = new Map<string, CatalogPermissionDefinition>();
    const normalized = [];
    for (const { connector, definition } of candidate.entries) {
      const old = prior.get(connector.slug);
      prior.delete(connector.slug);
      definitions.set(connector.slug, definition);
      if (
        old &&
        (!isDeepStrictEqual(old.authMethods, connector.authMethods) ||
          !isDeepStrictEqual(old.mcp, connector.mcp ?? null))
      ) {
        return null;
      }
      // Only an explicit tool policy can replace an existing HTTP firewall and Skill.
      if (
        old &&
        definition.kind !== "mcp-tools" &&
        (!isDeepStrictEqual(old.firewall, connector.firewall) ||
          !isDeepStrictEqual(old.skill, connector.skill))
      ) {
        return null;
      }
      normalized.push(connector);
    }
    if (prior.size) {
      return null;
    }
    const hash = request.catalogHash;
    await set(
      prepareImmutableCatalogEntries$,
      { artifact: { connectors: normalized }, hash, definitions },
      signal,
    );
    await set(prepareConnectorCatalogSkillBundles$, hash, signal);
    await set(publishRunCatalogSnapshot$, { schemaVersion: 5, hash }, signal);
    signal.throwIfAborted();
    return pointer.catalogVersion;
  },
);

function transitionSql(request: CatalogTransition, version: string | null) {
  const { action, catalogHash, baselineHash } = request;
  const pin = sql`schema_version=5 and hash=${catalogHash} and baseline_hash=${baselineHash}`;
  const baseline = sql`exists(select 1 from ${connectorCatalog} where schema_version=4 and hash=${baselineHash} for update)`;
  if (action === "stage") {
    return sql`insert into ${connectorCatalog}(schema_version,hash,catalog_version,baseline_hash,rollout,revision)
      select 5,${catalogHash},${version},${baselineHash},'staged',gen_random_uuid() where ${baseline}
      on conflict(schema_version) do update set hash=excluded.hash,catalog_version=excluded.catalog_version,
        baseline_hash=excluded.baseline_hash,revision=excluded.revision where ${connectorCatalog.rollout}='staged'`;
  }
  // Stage is reversible. Once promoted, pausing must never restore HTTP access.
  if (action === "rollback") {
    return sql`delete from ${connectorCatalog} where ${pin} and rollout='staged'`;
  }
  if (action === "promote") {
    return sql`update ${connectorCatalog} set rollout='active',revision=gen_random_uuid()
      where ${pin} and rollout='staged' and ${baseline}`;
  }
  const [from, to] =
    action === "pause" ? ["active", "paused"] : ["paused", "active"];
  return sql`update ${connectorCatalog} set rollout=${to},revision=gen_random_uuid()
    where ${pin} and rollout=${from}`;
}

export const transitionConnectorCatalog$ = command(
  async ({ set }, request: CatalogTransition, signal: AbortSignal) => {
    let version: string | null = null;
    if (request.action === "stage") {
      const staged = await settle(set(stageCatalog$, request, signal), signal);
      if (!staged.ok || !staged.value) {
        return null;
      }
      version = staged.value;
    }
    signal.throwIfAborted();
    const { rowCount } = await set(writeDb$).execute(
      transitionSql(request, version),
    );
    signal.throwIfAborted();
    return rowCount === 1;
  },
);
