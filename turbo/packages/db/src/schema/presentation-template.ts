import { sql } from "drizzle-orm";
import { check, index, pgTable, real } from "drizzle-orm/pg-core";
import { presentationTemplateColumns } from "../columns/presentation-template";

export {
  PRESENTATION_TEMPLATE_VISIBILITIES,
  type PresentationTemplateVisibility,
} from "../columns/presentation-template";

/**
 * Presentation templates compiled from a deck the user uploaded.
 *
 * A row exists only once the analysis run publishes a finished package, so
 * there is no import lifecycle to store. The run's own chat thread is where
 * the user watches the analysis, and an abandoned analysis simply never
 * inserts.
 *
 * Current publishers and the catalog copy operator require immutable guidance
 * bundles. Run preparation validates this descriptor without a Storage fallback.
 * Physical nullability is retained for the staged schema rollout.
 *
 * `source_storage_key` and `page_keys` reference independently owned objects
 * created by the normal private upload route. URLs remain a read-time
 * decision. Array position is the page number and element 0 is the cover, so
 * the page count is `array_length(page_keys, 1)` and never a stored column.
 * The template commit resolves those uploads directly instead of registering
 * the page images in the user's artifact catalog, which would expose every slide
 * crop as a separate artifact.
 */
export const presentationTemplates = pgTable(
  "presentation_templates",
  {
    ...presentationTemplateColumns(),
    /**
     * Retired by #26578: no runtime reader or writer. The runtime mapping in
     * `runtime/presentation-template.ts` omits it so outgoing API statements
     * never name it; a later release drops the physical column.
     */
    aspectRatio: real("aspect_ratio"),
  },
  (table) => {
    return [
      // Owner catalogs remain the dominant access path; workspace-public rows
      // share the same organization prefix and are expected to stay sparse.
      index("idx_presentation_templates_owner_created").on(
        table.orgId,
        table.ownerUserId,
        table.createdAt.desc(),
      ),
      check(
        "chk_presentation_templates_visibility",
        sql`${table.visibility} IN ('private', 'public')`,
      ),
    ];
  },
);
