import { isDeepStrictEqual } from "node:util";
import { command } from "ccstate";
import { eq, sql } from "drizzle-orm";
import { object, uuid } from "zod";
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
  connectorToolRoutes,
  connectorCatalogChanges,
} from "@okouai/db/runtime/connector-catalog";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { connectors } from "@okouai/db/runtime/connector";
import { parseRawRows } from "../../lib/db-raw-rows";
import { settle } from "../utils";
import { canActivateWorkspaceGroup$ } from "./workspace-credential.service";
import { db$, writeDb$ } from "../external/db";
import { downloadS3BufferWithMaxBytes } from "../external/s3";
import { connectorCatalogSource } from "./connector-catalog-source";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { publishRunCatalogSnapshot$ } from "./connector-catalog-run-snapshot.service";
import {
  accountBindingSql,
  currentBinding,
  validServiceEndpoints,
  workspaceServices,
} from "./connector-tool-route";

// The producer cannot authorize account cutover by publishing active.json.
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
        bundle: entries.skillContentBundle,
        source: entries.skillContentBundleSourceVersionId,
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
      if (definition.kind === "mcp-tools") {
        if (
          !old ||
          old.firewall.kind !== "generated" ||
          old.skill.kind !== "bundled" ||
          !old.bundle ||
          old.source !== old.skill.versionId ||
          connector.skill.kind !== "bundled" ||
          !validServiceEndpoints(connector.slug, definition)
        ) {
          return null;
        }
        // Until #56599 the shared Runner catalog needs the verified HTTP policy
        // for retained groups. It conveys no account admission or credentials.
        normalized.push({ ...connector, firewall: old.firewall });
      } else {
        if (
          old &&
          (!isDeepStrictEqual(old.firewall, connector.firewall) ||
            !isDeepStrictEqual(old.skill, connector.skill))
        ) {
          return null;
        }
        normalized.push(connector);
      }
    }
    if (
      prior.size ||
      [...workspaceServices.keys()].some((slug) => {
        return definitions.get(slug)?.kind !== "mcp-tools";
      })
    ) {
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

function recordChange(request: CatalogTransition) {
  const group = request.group;
  return sql`insert into ${connectorCatalogChanges} (id,action,catalog_hash,baseline_hash,evidence,group_id)
    select ${request.requestId}::uuid,${request.action},${request.catalogHash},${request.baselineHash},${request.evidence},
      ${group ? group.binding : null}::text from changed returning id`;
}

function transitionSql(request: CatalogTransition, version: string | null) {
  const { action, catalogHash, baselineHash, group } = request;
  const pin = sql`schema_version=5 and hash=${catalogHash} and baseline_hash=${baselineHash}`;
  const baseline = sql`exists(select 1 from ${connectorCatalog} where schema_version=4 and hash=${baselineHash} for update)
    and not exists(select 1 from ${entries} staged left join ${entries} old on old.hash=${baselineHash} and old.slug=staged.slug
      where staged.hash=${catalogHash} and staged.permission_definition->>'kind'='mcp-tools' and old.firewall is distinct from staged.firewall)`;
  const receipt = recordChange(request);
  if (action === "stage") {
    return sql`with changed as (insert into ${connectorCatalog}(schema_version,hash,catalog_version,baseline_hash,rollout,revision)
      select 5,${catalogHash},${version},${baselineHash},'staged',gen_random_uuid() where ${baseline}
      on conflict(schema_version) do update set hash=excluded.hash,catalog_version=excluded.catalog_version,
        baseline_hash=excluded.baseline_hash,revision=excluded.revision where ${connectorCatalog.rollout}='staged'
      returning hash) ${receipt}`;
  }
  if (action === "promote") {
    return sql`with changed as (update ${connectorCatalog} set rollout='serving',revision=gen_random_uuid()
        where ${pin} and rollout='staged' and ${baseline} returning hash),
      enrolled as (insert into ${connectorToolRoutes}(org_id,user_id,slug,catalog_hash,binding,mode)
        select ${connectors.orgId},${connectors.userId},${connectors.connectorSlug},changed.hash,${accountBindingSql()},'http'
        from ${connectors} join ${entries} e on e.slug=${connectors.connectorSlug} join changed on e.hash=changed.hash
        where e.permission_definition->>'kind'='mcp-tools'
        group by ${connectors.orgId},${connectors.userId},${connectors.connectorSlug},changed.hash
        on conflict(org_id,user_id,slug) do update set catalog_hash=excluded.catalog_hash,binding=excluded.binding,
          revision=gen_random_uuid(),generation=gen_random_uuid() where ${connectorToolRoutes.mode}='http')
      ${receipt}`;
  }
  if (group) {
    const target = action === "activate" ? "tools" : "http";
    return sql`with eligible as (
       select hash from ${connectorCatalog} where ${pin} and rollout in ('serving','active')
          and ${currentBinding(group)}=${group.binding}
          and exists(select 1 from ${entries} e where e.hash=${catalogHash} and e.slug=${group.slug} and e.permission_definition->>'kind'='mcp-tools')
          and not exists(select 1 from ${activeAgentRuns} where org_id=${group.orgId} and user_id=${group.userId})
          and not exists(select 1 from ${connectorPermissionGrants} g join ${entries} e on e.slug=g.connector_slug
            where e.hash=${catalogHash} and g.connector_slug=${group.slug} and g.org_id=${group.orgId} and g.user_id=${group.userId}
              and g.tool_origin is null and (e.permission_definition->'tools') ? g.permission)
       for update),
     changed as (insert into ${connectorToolRoutes}(org_id,user_id,slug,catalog_hash,binding,mode)
       select ${group.orgId},${group.userId},${group.slug},hash,${group.binding},${target} from eligible
       on conflict(org_id,user_id,slug) do update set binding=excluded.binding,mode=excluded.mode,
         revision=gen_random_uuid(),generation=gen_random_uuid()
         where ${connectorToolRoutes.catalogHash}=excluded.catalog_hash and
         (${connectorToolRoutes.mode}='http' or excluded.mode='tools')
       returning mode),
     locked as (update ${connectorCatalog} set rollout='active' where ${pin} and exists(select 1 from changed where mode='tools'))
     ${receipt}`;
  }
  const [from, to] =
    action === "pause"
      ? ["active", "paused"]
      : action === "resume"
        ? ["paused", "active"]
        : ["serving", "staged"];
  return sql`with changed as (update ${connectorCatalog} set rollout=${to},revision=gen_random_uuid() where ${pin}
    and rollout=${from} and ${action === "rollback" ? baseline : sql`true`} returning hash) ${receipt}`;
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
    if (request.action === "activate" && request.group) {
      if (!workspaceServices.has(request.group.slug)) {
        return null;
      }
      const checked = await settle(
        set(canActivateWorkspaceGroup$, request.group, signal),
        signal,
      );
      if (!checked.ok || !checked.value) {
        return null;
      }
    }
    signal.throwIfAborted();
    const [receipt] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(transitionSql(request, version)),
    );
    return receipt?.id ?? null;
  },
);
