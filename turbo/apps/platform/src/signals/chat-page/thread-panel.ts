import { setAblyPayloadLoop$ } from "../realtime.ts";
import {
  artifactChangedPayloadSchema,
  artifactChangedTopic,
} from "@okouai/api-contracts/validators/realtime";
import { panelSession$ } from "./panel-location.ts";
import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import type { ChatThreadWorkflowAutomation } from "@okouai/api-contracts/contracts/workflows";
import {
  createAttachmentPreviewSignals,
  shouldRefreshArtifactPreview,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";

import type { ArtifactCatalogViewSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import {
  createCatalogArtifactPreviewSignals,
  createCatalogPreviewSetup$,
} from "../artifacts-page/artifact-catalog-preview.ts";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
  type TextPreviewComputed,
} from "../text-preview.ts";
import { detach, onRef, Reason } from "../utils.ts";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";
import type {
  createMessageArtifactDetails,
  MessageArtifactReads,
} from "./chat-artifact-preview.ts";
import {
  prepareNarrowPanelScroll$,
  restoreNarrowPanelScroll$,
} from "./chat-layout.ts";
import {
  createMarkdownPreviewTree,
  type MarkdownPreviewTreeComputed,
} from "../markdown-preview-tree.ts";
import { classifyChatAttachment } from "./parse-body-blocks.ts";
import {
  createArtifactDiagramPreviewSignals,
  type ArtifactDiagramPreviewSignals,
} from "../artifact-diagram-preview.ts";
import type { MermaidDiagramPreviewCommand } from "../mermaid-diagram.ts";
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

export type ArtifactRef = {
  readonly artifactReads?: MessageArtifactReads;
  readonly resourceUrl$: Computed<Promise<string | null>>;
  readonly imageUrl$: Computed<Promise<string | null>>;
  readonly shareUrl$: Computed<Promise<string | null>>;
  readonly url: string;
  readonly kind: ArtifactPreviewKind;
  readonly filename: string;
  readonly contentType?: string | undefined;
  readonly shareAvailable?: boolean;
  /**
   * Text preview content for text-kind refs, resolved by the opening command
   * from the owning thread's artifact signals. The sidebar renders from the
   * ref alone.
   */
  readonly text$?: TextPreviewComputed;
  /** The prepared tree for markdown-kind refs, diagram signals embedded. */
  readonly markdownTree$?: MarkdownPreviewTreeComputed;
};

export type ArtifactFileRef = {
  readonly file: File;
  readonly shareAvailable?: boolean;
};

export type ArtifactMetadataRef = {
  readonly groupId?: string;
  readonly url: string;
  readonly filename: string;
  readonly contentType?: string;
  readonly shareAvailable?: boolean;
};

export type ArtifactRefInput = ArtifactFileRef | ArtifactMetadataRef;

type AttachmentArtifactRef = ArtifactRef &
  Pick<AttachmentPreviewSignals, "refresh$" | "artifactShareIdentity$">;

interface ThreadArtifactPreviewContext {
  readonly openDiagram$: MermaidDiagramPreviewCommand;
  readonly threadId: string;
}

function withTextPreview(
  ref: AttachmentArtifactRef,
  { openDiagram$, threadId }: ThreadArtifactPreviewContext,
): AttachmentArtifactRef {
  if (!isTextPreviewKind(ref.kind)) {
    return ref;
  }
  const text$ =
    ref.text$ ?? createTextPreviewComputed(ref.url, ref.resourceUrl$);
  return {
    ...ref,
    text$,
    ...(ref.kind === "markdown"
      ? {
          markdownTree$: createMarkdownPreviewTree(
            text$,
            openDiagram$,
            threadId,
            { baseUrl: ref.url },
          ),
        }
      : {}),
  };
}

type ThreadPanelArtifactSource =
  | { readonly kind: "catalog" }
  | { readonly kind: "attachment"; readonly ref: AttachmentArtifactRef };

export type ThreadPanelTarget =
  | { readonly type: "artifacts" }
  | { readonly type: "artifact"; readonly source: ThreadPanelArtifactSource }
  | { readonly type: "remote-access" }
  | { readonly type: "browser" }
  | { readonly type: "automations" };

interface ThreadAutomationEditor {
  readonly automation: ChatThreadWorkflowAutomation;
}

export interface ThreadPanelSignals {
  readonly readArtifactOwner$: Command<AbortSignal | undefined, []>;
  readonly artifactDetails: ReturnType<typeof createMessageArtifactDetails>;
  readonly target$: Computed<ThreadPanelTarget | null>;
  readonly openCatalogArtifact$: Command<Promise<void>, [AbortSignal]>;
  readonly openAttachment$: Command<void, [ArtifactMetadataRef, AbortSignal]>;
  readonly selectedArtifactResourceUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactImageUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactShareUrl$: Computed<Promise<string | null>>;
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

function createOpenAttachmentCommand(
  openPreview$: Command<void, [AbortSignal]>,
  setAttachment$: Command<void, [AttachmentArtifactRef, AbortSignal]>,
  previewContext: ThreadArtifactPreviewContext,
  artifactDetails: ReturnType<typeof createMessageArtifactDetails>,
) {
  return command(
    ({ set }, input: ArtifactMetadataRef, signal: AbortSignal): void => {
      set(openPreview$, signal);
      const kind = classifyChatAttachment(input);
      const preview = createAttachmentPreviewSignals(input.url, {
        contentType: input.contentType,
      });
      const source = withTextPreview(
        {
          url: input.url,
          filename: input.filename,
          contentType: input.contentType,
          shareAvailable: input.shareAvailable,
          kind,
          ...preview,
        },
        previewContext,
      );
      const ref = {
        ...source,
        artifactReads: set(artifactDetails.register$, source.url),
      };
      set(setAttachment$, ref, signal);
      set(
        selectArtifactPreviewSessions$,
        "sidebar",
        {
          url: ref.url,
          shareAvailable: ref.shareAvailable,
          artifactShareIdentity$: ref.artifactShareIdentity$,
        },
        signal,
      );
    },
  );
}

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
  };
}

function createThreadTool(
  threadId: string,
  artifactDetails: ReturnType<typeof createMessageArtifactDetails>,
) {
  // Only message attachments need a resolved handle from the thread.
  const attachment$ = state<AttachmentArtifactRef | null>(null);
  const tool$ = computed((get): ThreadPanelTarget | null => {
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
          ? { type: "artifact", source: { kind: "catalog" } }
          : null;
      }
      case "attachment": {
        const ref = get(attachment$);
        return ref
          ? { type: "artifact", source: { kind: "attachment", ref } }
          : null;
      }
      default: {
        return null;
      }
    }
  });
  const onAttachmentChanged$ = command(
    async ({ get, set }, payload: unknown, signal: AbortSignal) => {
      const ref = get(attachment$);
      const change = artifactChangedPayloadSchema.safeParse(payload);
      if (!ref?.artifactReads || !change.success) {
        return false;
      }
      const detail = await get(ref.artifactReads.detail$);
      signal.throwIfAborted();
      if (detail?.owner?.artifactId === change.data.artifactId) {
        set(artifactDetails.reload$);
        set(ref.refresh$);
      }
      return false;
    },
  );
  const setAttachment$ = command(
    ({ set }, ref: AttachmentArtifactRef, signal: AbortSignal) => {
      set(attachment$, ref);
      if (shouldRefreshArtifactPreview(ref.kind)) {
        set(
          setAblyPayloadLoop$,
          {
            scope: "member",
            topic: artifactChangedTopic,
            loopCommand$: onAttachmentChanged$,
          },
          signal,
        );
      }
    },
  );
  return { tool$, setAttachment$ };
}

export function createThreadPanelSignals(
  threadId: string,
  artifactCatalog: ArtifactCatalogViewSignals,
  artifactDetails: ReturnType<typeof createMessageArtifactDetails>,
): ThreadPanelSignals {
  const { tool$, setAttachment$ } = createThreadTool(threadId, artifactDetails);
  const setupCatalogPreview$ = createCatalogPreviewSetup$(artifactCatalog);
  const internalFullscreen$ = state(false);
  const automationEditor = createThreadAutomationEditorSignals();
  const imageCanvas = createZoomableImageCanvasSignals();
  const preview = createThreadPanelPreviewSignals(threadId, artifactCatalog);
  const previewContext = { openDiagram$: preview.diagram.open$, threadId };
  const openPreview$ = command(({ set }, signal: AbortSignal) => {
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
    detach(set(refreshWorkspaceLayout$, signal), Reason.DomCallback);
  });

  const openAttachment$ = createOpenAttachmentCommand(
    openPreview$,
    setAttachment$,
    previewContext,
    artifactDetails,
  );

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
    artifactDetails,
    openCatalogArtifact$: command(async ({ set }, signal: AbortSignal) => {
      set(openPreview$, signal);
      await set(setupCatalogPreview$, signal);
    }),
    openAttachment$,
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
