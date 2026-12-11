import { pgTable } from "drizzle-orm/pg-core";
import { presentationTemplateColumns } from "../columns/presentation-template";

/** Application mapping. Omits physical DDL declarations and retired columns. */
export const presentationTemplates = pgTable(
  "presentation_templates",
  presentationTemplateColumns(),
);
