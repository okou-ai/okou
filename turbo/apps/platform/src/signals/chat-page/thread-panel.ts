import { createAttachmentPanel } from "./attachment-panel.ts";
import { panelSession$ } from "./panel-location.ts";
import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import type { ChatThreadWorkflowAutomation } from "@okouai/api-contracts/contracts/workflows";
import { command, computed, state, type Command, type Computed } from "ccstate";

import type { ArtifactCatalogViewSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import {
  createCatalogArtifactPreviewSignals,
  createCatalogPreviewSetup$,
} from "../artifacts-page/artifact-catalog-preview.ts";
import type { TextPreviewComputed } from "../text-preview.ts";
import { detach, onRef, Reason } from "../utils.ts";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";
import type { MessageArtifactReads } from "./chat-artifact-preview.ts";
import {
  prepareNarrowPanelScroll$,
  restoreNarrowPanelScroll$,
} from "./chat-layout.ts";
import type { MarkdownPreviewTreeComputed } from "../markdown-preview-tree.ts";
import {
  createArtifactDiagramPreviewSignals,
  type ArtifactDiagramPreviewSignals,
} from "../artifact-diagram-preview.ts";
import {
  createZoomableImageCanvasSignals,
  type ZoomableImageCanvasSignals,
} from "../zoomable-image-canvas.ts";

// ---------------------------------------------------------------------------
// Thread-owned utility panel.
//
// The URL selects the panel and its thread. Only the owning thread supplies
// live resources such as attachment handles and preview sessions.
// ---------------------------------------------------------------------------

/** The sidebar renders catalog entries and message attachments. */
export type ArtifactPreviewKind =
  | "markdown"
  | "text"
  | "json"
  | "csv"
  | "html"
  | "pdf"
  | "image"
  | "video"
  | "audio"
  | "file";

export const staticArtifactReloadVersion$ = computed(() => {
  return 0;
});
export const noopArtifactReloadPreview$ = command(() => {
  // Default no-op when a sidebar caller does not supply a reload command.
});

export type ArtifactRef = {
  readonly artifactReads?: MessageArtifactReads;
  readonly resourceUrl$: Computed<Promise<string | null>>;
  readonly imageUrl$: Computed<Promise<string | null>>;
  readonly shareUrl$: Computed<Promise<string | null>>;
  readonly reloadPreview$?: Command<void, []>;
  readonly reloadVersion$?: Computed<number>;
  readonly url: string;
  readonly kind: ArtifactPreviewKind;
  readonly filename: string;
  readonly contentType?: string | undefined;
  readonly shareAvailable?: boolean;
  readonly text$?: TextPreviewComputed;
  /** The prepared tree for markdown-kind refs, diagram signals embedded. */
  readonly markdownTree$?: MarkdownPreviewTreeComputed;
};

export type ThreadPanelTarget =
  | { readonly type: "artifacts" }
  | { readonly type: "artifact"; readonly source: "catalog" | "attachment" }
  | { readonly type: "remote-access" }
  | { readonly type: "browser" }
  | { readonly type: "automations" };

interface ThreadAutomationEditor {
  readonly automation: ChatThreadWorkflowAutomation;
}

export interface ThreadPanelSignals {
  readonly readArtifactOwner$: Command<AbortSignal | undefined, []>;
  readonly attachment: ReturnType<typeof createAttachmentPanel> | null;
  readonly target$: Computed<ThreadPanelTarget | null>;
  readonly openArtifact$: Command<Promise<void>, [AbortSignal]>;
  readonly selectedArtifactResourceUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactImageUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactShareUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactReloadPreview$?: Command<void, []>;
  readonly selectedArtifactReloadVersion$?: Computed<number>;
  readonly close$: Command<void, [AbortSignal]>;
  readonly editingAutomation$: Computed<ThreadAutomationEditor | null>;
  readonly closeEditingAutomation$: Command<
    void,
    [ThreadAutomationEditor | null]
  >;
  readonly setEditingAutomation$: Command<
    void,
    [ChatThreadWorkflowAutomation | null]
  >;
  /**
   * Sidebar fullscreen. Artifacts render a fullscreen toggle;
   * the state belongs to the current panel session and
   * clears whenever the target type changes or the panel closes.
   */
  readonly fullscreen$: Computed<boolean>;
  readonly toggleFullscreen$: Command<Promise<void>, [AbortSignal]>;
  readonly imageCanvas: ZoomableImageCanvasSignals;
  readonly computers: ReturnType<typeof createComputersPanel>;
  readonly diagram: ArtifactDiagramPreviewSignals;
  readonly artifactCatalog: ArtifactCatalogViewSignals;
  readonly selectedArtifactText$: TextPreviewComputed;
  readonly selectedArtifactMarkdownTree$: MarkdownPreviewTreeComputed;
}

const refreshClosedLayout$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    await Promise.all([
      set(restoreNarrowPanelScroll$, signal),
      set(refreshWorkspaceLayout$, signal),
    ]);
  },
);

function createComputersPanel() {
  const search$ = state("");
  const deviceId$ = state<string | null>(null);
  const searchDevices$ = command(({ set }, value: string) => {
    set(deviceId$, null);
    set(search$, value);
  });
  return {
    search$: computed((get) => {
      return get(search$);
    }),
    deviceId$: computed((get) => {
      return get(deviceId$);
    }),
    searchDevices$,
    toggleDevice$: command(({ get, set }, id: string) => {
      set(deviceId$, get(deviceId$) === id ? null : id);
    }),
    mount$: onRef(
      command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
        signal.addEventListener("abort", () => {
          set(searchDevices$, "");
        });
      }),
    ),
  };
}

function createThreadAutomationEditorSignals() {
  const internalAutomationEditor$ = state<ThreadAutomationEditor | null>(null);
  return {
    editingAutomation$: computed((get) => {
      return get(internalAutomationEditor$);
    }),
    setEditingAutomation$: command(
      ({ set }, automation: ChatThreadWorkflowAutomation | null) => {
        set(
          internalAutomationEditor$,
          automation === null ? null : { automation },
        );
      },
    ),
    closeEditingAutomation$: command(
      ({ get, set }, editor: ThreadAutomationEditor | null) => {
        if (editor && get(internalAutomationEditor$) === editor) {
          set(internalAutomationEditor$, null);
        }
      },
    ),
  };
}

function createThreadPanelPreviewSignals(
  threadId: string,
  artifactCatalog: ArtifactCatalogViewSignals,
) {
  const diagram = createArtifactDiagramPreviewSignals();
  const preview = createCatalogArtifactPreviewSignals(
    artifactCatalog,
    diagram.open$,
    threadId,
  );
  return {
    diagram,
    selectedArtifactText$: preview.text$,
    selectedArtifactMarkdownTree$: preview.markdownTree$,
    selectedArtifactResourceUrl$: preview.resourceUrl$,
    selectedArtifactImageUrl$: preview.imageUrl$,
    selectedArtifactShareUrl$: preview.shareUrl$,
    selectedArtifactReloadPreview$: preview.reloadPreview$,
    selectedArtifactReloadVersion$: preview.reloadVersion$,
  };
}

function createThreadTool(threadId: string) {
  return computed((get): ThreadPanelTarget | null => {
    const params = get(panelSearchParams$);
    if ((params.get("pnl_threadId") ?? "") !== threadId) {
      return null;
    }
    const panel = params.get("pnl_type");
    switch (panel) {
      case "artifacts":
      case "automations":
      case "browser": {
        return { type: panel };
      }
      case "computers": {
        return { type: "remote-access" };
      }
      case "artifact": {
        return params.has("pnl_artifactId")
          ? { type: "artifact", source: "catalog" }
          : null;
      }
      case "attachment": {
        return { type: "artifact", source: "attachment" };
      }
      default: {
        return null;
      }
    }
  });
}

export function createThreadPanelSignals(
  threadId: string,
  artifactCatalog: ArtifactCatalogViewSignals,
  attachmentId: string | null,
): ThreadPanelSignals {
  const tool$ = createThreadTool(threadId);
  const internalFullscreen$ = state(false);
  const automationEditor = createThreadAutomationEditorSignals();
  const imageCanvas = createZoomableImageCanvasSignals();
  const preview = createThreadPanelPreviewSignals(threadId, artifactCatalog);
  const attachment = attachmentId
    ? createAttachmentPanel(threadId, attachmentId, preview.diagram.open$)
    : null;
  const setupPreview$: Command<
    Promise<unknown>,
    [AbortSignal]
  > = attachment?.setup$ ?? createCatalogPreviewSetup$(artifactCatalog);
  const openArtifact$ = command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(prepareNarrowPanelScroll$);
    set(imageCanvas.reset$);
    signal.addEventListener(
      "abort",
      () => {
        set(preview.diagram.dispose$);
      },
      { once: true },
    );
    await Promise.all([
      set(refreshWorkspaceLayout$, signal),
      set(setupPreview$, signal),
    ]);
  });

  const close$ = command(({ set }, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(internalFullscreen$, false);
    set(automationEditor.setEditingAutomation$, null);
    set(imageCanvas.reset$);
    set(updatePanelParams$, new URLSearchParams());
    detach(set(refreshClosedLayout$, signal), Reason.DomCallback);
  });

  return {
    target$: tool$,
    readArtifactOwner$: command(({ get }) => {
      return get(tool$)?.type === "artifact"
        ? get(panelSession$)?.signal
        : undefined;
    }),

    computers: createComputersPanel(),
    attachment,
    openArtifact$,
    close$,
    ...automationEditor,
    fullscreen$: computed((get) => {
      return get(internalFullscreen$);
    }),
    toggleFullscreen$: command(async ({ set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(imageCanvas.reset$);
      set(internalFullscreen$, (fullscreen) => {
        return !fullscreen;
      });
      await set(refreshWorkspaceLayout$, signal);
    }),
    imageCanvas,
    artifactCatalog,
    ...preview,
  };
}
