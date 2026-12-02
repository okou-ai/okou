import { command } from "ccstate";
import {
  pruneStoragePresignedUrls$,
  STORAGE_PRESIGNED_URL_PRUNE_LIMIT,
} from "./system-storage-presigned-url-cache.service";

export const pruneStoragePresignedUrlCache$ = command(
  async ({ set }, signal: AbortSignal) => {
    const prunedByScope = await set(
      pruneStoragePresignedUrls$,
      { limit: STORAGE_PRESIGNED_URL_PRUNE_LIMIT },
      signal,
    );
    signal.throwIfAborted();
    const pruned = (scope: string): number => {
      return prunedByScope.get(scope) ?? 0;
    };
    return {
      system: { pruned: pruned("system_storage") },
      workflowSkill: { pruned: pruned("workflow_skill_storage") },
      readOnly: { pruned: pruned("readonly_storage") },
      presentationTemplatePreview: {
        pruned: pruned("presentation_template_preview"),
      },
      privateArtifactPreview: {
        pruned:
          pruned("private_artifact_preview") + pruned("hosted_site_preview"),
      },
    };
  },
);
