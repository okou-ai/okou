import {
  dataRouterRequest,
  dataRouterToolsPageSchema,
  type DataRouterFamily,
} from "@okouai/api-contracts/contracts/data-router-tools";
import { command, computed, state } from "ccstate";
import { object } from "zod";
import { resolveDataRouterUrl } from "../../../lib/platform-host.ts";
import { fetchResource } from "../../../lib/resource-fetch.ts";

/**
 * Router publishes its MCP tool catalog without credentials and owns every
 * family ID and its text. Only families with a listed tool become controls.
 */
async function readDataRouterFamilies(): Promise<DataRouterFamily[]> {
  const families = new Map<string, DataRouterFamily>();
  const listed = new Set<string>();
  const cursors = new Set<string>();
  let cursor: string | undefined;
  do {
    const response = await fetchResource(resolveDataRouterUrl(), {
      method: "POST",
      ...dataRouterRequest(
        { method: "tools/list", params: cursor ? { cursor } : {} },
        cursors.size + 1,
      ),
    });
    if (!response.ok) {
      throw new Error(
        `Data Router discovery failed (HTTP ${String(response.status)})`,
      );
    }
    const body: unknown = await response.json();

    const page = object({ result: dataRouterToolsPageSchema }).parse(
      body,
    ).result;
    for (const tool of page.tools) {
      const family = tool._meta?.["ai.okou/data"]?.family;
      if (family) {
        listed.add(family);
      }
    }
    for (const family of page._meta["ai.okou/data"].families) {
      if (!families.has(family.id)) {
        families.set(family.id, family);
      }
    }
    cursor = page.nextCursor;
    if (cursor && cursors.has(cursor)) {
      throw new Error("Data Router repeated a discovery cursor");
    }
    if (cursor) {
      cursors.add(cursor);
    }
  } while (cursor);
  return [...families.values()].filter((family) => {
    return listed.has(family.id);
  });
}

/** Each surface invalidates its own catalog on entry. Read only on demand. */
export function createPaidToolsCatalogSignals() {
  const catalogReload$ = state(0);
  const catalog$ = computed((get) => {
    get(catalogReload$);
    return readDataRouterFamilies();
  });
  const reload$ = command(({ set }) => {
    set(catalogReload$, (value) => {
      return value + 1;
    });
  });
  return { catalog$, reload$ };
}

const settingsCatalog = createPaidToolsCatalogSignals();
export const dataRouterCatalog$ = settingsCatalog.catalog$;
export const reloadPaidToolsCatalog$ = settingsCatalog.reload$;
