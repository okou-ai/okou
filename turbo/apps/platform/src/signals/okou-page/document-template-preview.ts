import { onRef } from "../utils.ts";
import { command, computed, state } from "ccstate";
import type { BuiltinDocumentTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";

export function createDocumentTemplateSignals() {
  const previewItem$ = state<BuiltinDocumentTemplateItem | null>(null);
  const previewPage$ = state(0);
  const imageFailures$ = state<ReadonlySet<string>>(new Set());
  const documentImageFailures$ = computed((get) => {
    return get(imageFailures$);
  });
  const failDocumentImage$ = command(({ get, set }, url: string) => {
    set(imageFailures$, new Set([...get(imageFailures$), url]));
  });
  const documentPreview$ = computed((get) => {
    return get(previewItem$) ?? undefined;
  });
  const documentPreviewPage$ = computed((get) => {
    return get(previewPage$);
  });
  const setDocumentPreviewPage$ = command(({ get, set }, page: number) => {
    const item = get(documentPreview$);
    if (item && page >= 0 && page < item.previewPages.length) {
      set(previewPage$, page);
    }
  });
  const openDocumentPreview$ = command(
    ({ set }, item: BuiltinDocumentTemplateItem) => {
      set(previewItem$, item);
      set(previewPage$, 0);
    },
  );
  const closeDocumentPreview$ = command(({ set }) => {
    set(previewItem$, null);
  });
  const focusDocumentPreviewRef$ = onRef<HTMLButtonElement>(
    command((_, element: HTMLButtonElement) => {
      element.focus({ preventScroll: true });
    }),
  );
  return {
    documentPreview$,
    documentPreviewPage$,
    setDocumentPreviewPage$,
    focusDocumentPreviewRef$,
    documentImageFailures$,
    failDocumentImage$,
    openDocumentPreview$,
    closeDocumentPreview$,
  };
}
