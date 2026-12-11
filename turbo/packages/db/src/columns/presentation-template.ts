import type { TemplateGuidanceBundle } from "../jsonb-contracts/content-bundle";
import { sql } from "drizzle-orm";
import { jsonb, text, timestamp, uuid, varchar } from "drizzle-orm/pg-core";

/**
 * Who can see a template. Private templates are visible only to their owner;
 * public templates are available to every member of the owning organization.
 */
export const PRESENTATION_TEMPLATE_VISIBILITIES = [
  "private",
  "public",
] as const;
export type PresentationTemplateVisibility =
  (typeof PRESENTATION_TEMPLATE_VISIBILITIES)[number];

/** Shared by the physical schema and the runtime application mapping. */
export function presentationTemplateColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    ownerUserId: text("owner_user_id").notNull(),
    visibility: varchar("visibility", { length: 16 })
      .$type<PresentationTemplateVisibility>()
      .notNull()
      .default("private"),
    title: text("title").notNull(),
    /** Immutable guidance identity; validated at publication and Run preparation. */
    guidanceBundle: jsonb("guidance_bundle").$type<TemplateGuidanceBundle>(),
    /** Private artifact object key assigned by the normal upload route. */
    sourceStorageKey: text("source_storage_key").notNull(),
    sourceFilename: text("source_filename").notNull(),
    pageKeys: text("page_keys")
      .array()
      .notNull()
      .default(sql`'{}'::text[]`),
    createdBy: text("created_by").notNull(),
    updatedBy: text("updated_by").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
