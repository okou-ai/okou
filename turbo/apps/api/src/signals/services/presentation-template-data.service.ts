import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type { PresentationTemplateSummary } from "@okouai/api-contracts/contracts/presentation-templates";
import { parseUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import type { presentationTemplates } from "@okouai/db/runtime/presentation-template";

export type PresentationTemplateRow = typeof presentationTemplates.$inferSelect;

export const PRESENTATION_TEMPLATE_PREVIEW_ASSET_PREFIX = "ptp:";

/**
 * Row ids for the uploaded templates a message selected, in selection order.
 *
 * Deduplicated: one row is one package and one mount, so attaching the same
 * template twice must not ask the run to mount it at the same path twice.
 *
 * Syntax only. A well-formed id says nothing about whether that row exists or
 * whether the sender may read it; that is decided by
 * the pick graph's authorized presentation template selection.
 */
export function selectedUserPresentationTemplateIds(
  generationTemplates: readonly GenerationTemplateRequest[],
): readonly string[] {
  const templateIds = new Set<string>();
  for (const template of generationTemplates) {
    if (template.type !== "presentation") {
      continue;
    }
    const rowId = parseUserPresentationTemplateId(
      template.selection.templateId,
    );
    if (rowId !== undefined) {
      templateIds.add(rowId);
    }
  }
  return [...templateIds];
}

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
