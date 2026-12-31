import { object, string, uuid } from "zod";

export const artifactTitleSchema = string().trim().min(1).max(200);

/**
 * Keyset pagination over `(created_at DESC, id DESC)`. Updates never reorder
 * the list, so a cursor stays stable for the whole scroll session.
 */
export const artifactIdPathParamsSchema = object({
  artifactId: uuid(),
});

/** Invalidation only: catalog entries remain authoritative over HTTP. */
export function chatArtifactCatalogChangedEvent(threadId: string): string {
  return `chatArtifactCatalogChanged:${threadId}`;
}
