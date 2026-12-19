import type { PresentationTemplateSummary } from "@okouai/api-contracts/contracts/presentation-templates";
import type { presentationTemplates } from "@okouai/db/runtime/presentation-template";

export type PresentationTemplateRow = typeof presentationTemplates.$inferSelect;

export const PRESENTATION_TEMPLATE_PREVIEW_ASSET_PREFIX = "ptp:";

export function presentationTemplateSummary(
  row: PresentationTemplateRow,
  coverUrl: string | null,
  userId: string,
): PresentationTemplateSummary {
  return {
    id: row.id,
    title: row.title,
    sourceFilename: row.sourceFilename,
    coverUrl,
    pageCount: row.pageKeys.length,
    visibility: row.visibility,
    canManage: row.ownerUserId === userId,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}
