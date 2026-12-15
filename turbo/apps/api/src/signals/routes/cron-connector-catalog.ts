import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";
import { bodyResultOf } from "../context/request";
import { transitionConnectorCatalog$ } from "../services/connector-catalog-transition.service";
import { conflict } from "../../lib/error";
import { sql } from "drizzle-orm";
import { db$ } from "../external/db";
import { pgTextDecoder } from "../../lib/db-structured-result";
import {
  currentBinding,
  workspaceServices,
} from "../services/connector-tool-route";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { servingCatalogCondition } from "../services/catalog-generation";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { pruneConnectorCatalog$ } from "../services/connector-catalog-retention.service";
import { syncConnectorCatalog$ } from "../services/connector-catalog-sync.service";
import { cronBoundedRoute, cronRoute, cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const transition$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const body = await get(bodyResultOf(cronConnectorCatalogContract.transition));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const receipt = await set(transitionConnectorCatalog$, body.data, signal);
  return receipt
    ? { status: 200 as const, body: { receipt } }
    : conflict("Catalog or account prerequisites changed");
});
const binding$ = command(async ({ get }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const body = await get(bodyResultOf(cronConnectorCatalogContract.binding));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (!workspaceServices.has(body.data.slug)) {
    return conflict("Unsupported group");
  }
  const [row] = await get(db$)
    .select({
      binding: sql`coalesce(${currentBinding(body.data)},'')`.mapWith(
        pgTextDecoder,
      ),
    })
    .from(connectorCatalog)
    .where(servingCatalogCondition());
  signal.throwIfAborted();
  return row?.binding
    ? { status: 200 as const, body: row }
    : conflict("Account group unavailable");
});

export const cronConnectorCatalogRoutes: readonly RouteEntry[] = [
  { route: cronConnectorCatalogContract.binding, handler: binding$ },
  { route: cronConnectorCatalogContract.transition, handler: transition$ },
  {
    route: cronConnectorCatalogContract.prune,
    handler: cronBoundedRoute(pruneConnectorCatalog$),
  },
  {
    route: cronConnectorCatalogContract.sync,
    handler: cronRoute(syncConnectorCatalog$, ({ outcome, failureCode }) => {
      return { outcome, failureCode };
    }),
  },
];
