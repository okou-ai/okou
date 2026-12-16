import { AUTO_RUN_KEY_VENDOR } from "@okouai/core/auto-run-model";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import { computed } from "ccstate";
import { eq } from "drizzle-orm";
import { db$ } from "../external/db";

/** The platform key is independent of the member's selected subscription. */
export const openRouterKey$ = computed(async (get) => {
  const [row] = await get(db$)
    .select({ key: builtInModelKeys.apiKey })
    .from(builtInModelKeys)
    .where(eq(builtInModelKeys.vendor, AUTO_RUN_KEY_VENDOR))
    .limit(1);
  return row?.key;
});
