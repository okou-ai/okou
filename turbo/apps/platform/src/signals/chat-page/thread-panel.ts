import { changePanel$, type PanelLocation } from "./panel-location.ts";
import { pathParams$, searchParams$ } from "../route.ts";
import {
  remotePanel$,
  createNodeSidebar,
  type NodeSidebarSlot,
} from "../remote-node.ts";
import type { ChatThreadWorkflowAutomation } from "@okouai/api-contracts/contracts/workflows";
import {
  attachmentPreviewSignalsFor,
  createAttachmentPreviewSignals,
  shouldRefreshArtifactPreview,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";

import type { ArtifactCatalogViewSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import {
  createCatalogArtifactPreviewSignals,
  createCatalogPreviewSessionsRefresh$,
} from "../artifacts-page/artifact-catalog-preview.ts";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
  type TextPreviewComputed,
} from "../text-preview.ts";
import { detach, onRef, Reason, resetSignal } from "../utils.ts";
import { pageSignal$ } from "../page-signal.ts";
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
import type {
  MailDraftCardSignalsRegistry,
  MailDraftSignals,
} from "./mail-draft.ts";
import type {
  MailDraftBatchCardSignalsRegistry,
  MailDraftBatchSignals,
} from "./mail-draft-batch.ts";
import { threadMailLocation$ } from "./thread-mail-location.ts";
import {
  classifyChatAttachment,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";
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

/**
 * The artifact detail target serves two entry paths: a card opened from the
 * thread's catalog list, and a message attachment promoted from the lightbox
 * into split view.
 */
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
  readonly groupId?: string;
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
  readonly text$?: TextPreviewComputed;
  readonly preview?: AttachmentPreviewSignals;
};

export type ArtifactRefInput = string | ArtifactFileRef | ArtifactMetadataRef;

type AttachmentArtifactRef = ArtifactRef &
  Pick<
    AttachmentPreviewSignals,
    "refreshOnArtifactChange$" | "refreshOnOpen$" | "artifactShareIdentity$"
  >;

function artifactRefFromUrl(url: string): AttachmentArtifactRef {
  const attachment = previewAttachmentFromUrl(url);
  const kind = classifyChatAttachment(attachment);
  return {
    url,
    ...createAttachmentPreviewSignals(url, {
      refreshOnArtifactChange: shouldRefreshArtifactPreview(kind),
    }),
    kind,
    filename: attachment.filename,
    contentType: attachment.contentType,
  };
}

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

function materializeArtifactRef(
  input: ArtifactRefInput,
  previewContext: ThreadArtifactPreviewContext,
  signal: AbortSignal,
): AttachmentArtifactRef {
  if (typeof input === "string") {
    return withTextPreview(artifactRefFromUrl(input), previewContext);
  }
  if (!("file" in input)) {
    const kind = classifyChatAttachment({
      contentType: input.contentType,
      filename: input.filename,
      url: input.url,
    });
    return withTextPreview(
      {
        url: input.url,
        groupId: input.groupId,
        ...attachmentPreviewSignalsFor({
          ...input,
          refreshOnArtifactChange: shouldRefreshArtifactPreview(kind),
        }),
        kind,
        filename: input.filename,
        contentType: input.contentType,
        ...(input.text$ === undefined ? {} : { text$: input.text$ }),
        ...(input.shareAvailable === undefined
          ? {}
          : { shareAvailable: input.shareAvailable }),
      },
      previewContext,
    );
  }
  const resource = createObjectUrlResource(input.file, signal);
  return withTextPreview(
    {
      url: resource.url,
      ...createAttachmentPreviewSignals(resource.url),
      kind: classifyChatAttachment({
        contentType: input.file.type,
        filename: input.file.name,
        url: resource.url,
      }),
      filename: input.file.name,
      contentType: input.file.type,
      ...(input.shareAvailable === undefined
        ? {}
        : { shareAvailable: input.shareAvailable }),
    },
    previewContext,
  );
}

export type ThreadPanelArtifactSource =
  | {
      readonly kind: "catalog";
      readonly artifactId: string;
      readonly ownerSignal: AbortSignal;
    }
  | {
      readonly kind: "attachment";
      readonly ref: AttachmentArtifactRef;
      readonly ownerSignal: AbortSignal;
    };

export type ThreadPanelTarget =
  | {
      readonly type: "terminal" | "desktop" | "dashboard";
      readonly connectionId: string;
      readonly projectId?: string;
    }
  | { readonly type: "artifacts" }
  | { readonly type: "artifact"; readonly source: ThreadPanelArtifactSource }
  | {
      readonly type: "email-draft";
      readonly signals: MailDraftSignals;
      readonly fromMailList?: true;
      readonly fromMailBatchId?: string;
    }
  | { readonly type: "email-batch"; readonly signals: MailDraftBatchSignals }
  | { readonly type: "remote-access" }
  | { readonly type: "browser" }
  | { readonly type: "automations" };

export type ThreadPanelOpenTarget = Exclude<
  ThreadPanelTarget,
  {
    readonly type: "artifact" | "email-draft" | "email-batch";
  }
>;

type NonMailThreadPanelTarget = Exclude<
  ThreadPanelTarget,
  { readonly type: "email-draft" | "email-batch" }
>;

interface ThreadAutomationEditor {
  readonly automation: ChatThreadWorkflowAutomation;
}

export interface ThreadPanelSignals {
  readonly node: NodeSidebarSlot;
  readonly readArtifactOwner$: Command<AbortSignal | undefined, []>;
  readonly artifactDetails: ReturnType<typeof createMessageArtifactDetails>;
  readonly target$: Computed<ThreadPanelTarget | null>;
  readonly prepareMailBatchLocation$: Command<Promise<void>, [AbortSignal]>;
  readonly open$: Command<void, [ThreadPanelOpenTarget, AbortSignal]>;
  readonly openCatalogArtifact$: Command<Promise<void>, [string, AbortSignal]>;
  readonly openAttachment$: Command<void, [ArtifactRefInput, AbortSignal]>;
  readonly refreshPreviewSessions$: Command<Promise<void>, [AbortSignal]>;
  readonly selectedArtifactResourceUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactImageUrl$: Computed<Promise<string | null>>;
  readonly selectedArtifactShareUrl$: Computed<Promise<string | null>>;
  readonly close$: Command<void, []>;
  /** Delete an open mail draft and close this thread's sidebar if it is still active. */
  readonly deleteMailDraft$: Command<
    Promise<void>,
    [MailDraftSignals, string | undefined, AbortSignal]
  >;
  /** Clear presentation before another navigation owns the URL. */
  readonly dismiss$: Command<void, []>;
  /**
   * Whether the current panel session should animate into the split layout.
   * The first IndexedDB-driven auto-open captures `false`; later opens capture
   * `true` after the initial cache read completes.
   */
  readonly animateEntry$: Computed<boolean>;
  readonly enableEntryAnimations$: Command<void, []>;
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
  readonly toggleFullscreen$: Command<void, []>;
  readonly imageCanvas: ZoomableImageCanvasSignals;
  readonly computers: ReturnType<typeof createComputersPanel>;
  readonly diagram: ArtifactDiagramPreviewSignals;
  /**
   * Thread-scoped artifact catalog. Loaded pages persist across sidebar
   * close/reopen — ccstate computeds keep the cache — and are only dropped
   * with the thread signals themselves on a thread switch.
   */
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

function createThreadPanelSessionSignals(dispose$: Command<void, []>) {
  const resetPanelSessionSignal$ = resetSignal();
  const startSession$ = command(({ set }, signal: AbortSignal): AbortSignal => {
    signal.throwIfAborted();
    set(dispose$);
    const sessionSignal = set(resetPanelSessionSignal$, signal);
    sessionSignal.addEventListener(
      "abort",
      () => {
        set(dispose$);
      },
      { once: true },
    );
    return sessionSignal;
  });
  return { resetPanelSessionSignal$, startSession$ };
}

function createOpenAttachmentCommand(
  startSession$: Command<AbortSignal, [AbortSignal]>,
  publishTarget$: Command<void, [NonMailThreadPanelTarget]>,
  previewContext: ThreadArtifactPreviewContext,
  artifactDetails: ReturnType<typeof createMessageArtifactDetails>,
) {
  return command(
    ({ set }, input: ArtifactRefInput, signal: AbortSignal): void => {
      const sessionSignal = set(startSession$, signal);
      const source = materializeArtifactRef(
        input,
        previewContext,
        sessionSignal,
      );
      const ref = {
        ...source,
        artifactReads: set(artifactDetails.register$, source.url),
      };
      set(publishTarget$, {
        type: "artifact",
        source: {
          kind: "attachment",
          ownerSignal: sessionSignal,
          ref,
        },
      });
      set(
        selectArtifactPreviewSessions$,
        "sidebar",
        {
          url: ref.url,
          shareAvailable: ref.shareAvailable,
          artifactShareIdentity$: ref.artifactShareIdentity$,
          deletionIdentity: computed(async (get) => {
            const id = (await get(ref.artifactReads.detail$))?.owner
              ?.artifactId;
            return id ? { artifactId: id } : null;
          }),
        },
        sessionSignal,
      );
      detach(
        set(ref.refreshOnOpen$, ref.text$, sessionSignal),
        Reason.DomCallback,
        "retry attachment preview on open",
      );
    },
  );
}

function createOpenCatalogArtifactCommand(
  startSession$: Command<AbortSignal, [AbortSignal]>,
  publishTarget$: Command<void, [NonMailThreadPanelTarget]>,
  artifactCatalog: ArtifactCatalogViewSignals,
  contentReady$: Computed<Promise<void>>,
  refreshPreviewSessions$: Command<Promise<void>, [AbortSignal]>,
) {
  return command(
    async ({ set }, artifactId: string, signal: AbortSignal): Promise<void> => {
      const sessionSignal = set(startSession$, signal);

      set(publishTarget$, {
        type: "artifact",
        source: { kind: "catalog", artifactId, ownerSignal: sessionSignal },
      });
      await set(refreshPreviewSessions$, sessionSignal);
      signal.throwIfAborted();
      sessionSignal.throwIfAborted();
      const selectedPreview = await set(
        artifactCatalog.ensureSelectedArtifactPreview$,
        artifactId,
        sessionSignal,
      );
      signal.throwIfAborted();
      sessionSignal.throwIfAborted();
      if (selectedPreview) {
        await set(selectedPreview.refreshOnOpen$, contentReady$, sessionSignal);
        signal.throwIfAborted();
        sessionSignal.throwIfAborted();
      }
    },
  );
}

function registeredBatch(
  batches: readonly MailDraftBatchSignals[],
  batchId: string,
): MailDraftBatchSignals | undefined {
  return batches.find((candidate) => {
    return candidate.batchId === batchId;
  });
}

function createThreadPanelTargetSignals(
  threadId: string,
  mailRegistry: MailDraftCardSignalsRegistry,
  tool$: Computed<NonMailThreadPanelTarget | null>,
  mailBatchRegistry?: MailDraftBatchCardSignalsRegistry,
) {
  const batches$ = computed((get) => {
    return mailBatchRegistry ? get(mailBatchRegistry.values$) : [];
  });
  const target$ = computed((get): ThreadPanelTarget | null => {
    const location = get(threadMailLocation$);
    if (location?.threadId === threadId && location.view === "batch") {
      const signals = registeredBatch(get(batches$), location.batchId);
      return signals && get(signals.memberDrafts$).length > 0
        ? { type: "email-batch", signals }
        : null;
    }
    if (location?.threadId === threadId && location.view === "detail") {
      const fromBatch =
        location.fromBatchId === undefined
          ? undefined
          : registeredBatch(get(batches$), location.fromBatchId);
      // Wait for the batch read; a draft outside the batch never opens from it.
      if (
        location.fromBatchId !== undefined &&
        (!fromBatch ||
          !get(fromBatch.memberDrafts$).some((draft) => {
            return draft.mailDraftId === location.mailDraftId;
          }))
      ) {
        return null;
      }
      const signals = get(mailRegistry.values$).find((candidate) => {
        return candidate.mailDraftId === location.mailDraftId;
      });
      return signals
        ? {
            type: "email-draft",
            signals,
            ...(location.fromList ? { fromMailList: true } : {}),
            ...(fromBatch ? { fromMailBatchId: fromBatch.batchId } : {}),
          }
        : null;
    }
    return get(tool$);
  });
  return {
    readArtifactOwner$: command(({ get }) => {
      const target = get(tool$);
      return target?.type === "artifact"
        ? target.source.ownerSignal
        : undefined;
    }),
    target$,
    prepareMailBatchLocation$: command(
      async ({ get, set }, signal: AbortSignal): Promise<void> => {
        signal.throwIfAborted();
        const location = get(threadMailLocation$);
        if (!mailBatchRegistry || location?.threadId !== threadId) {
          return;
        }
        const batchId =
          location.view === "batch"
            ? location.batchId
            : location.view === "detail"
              ? location.fromBatchId
              : undefined;
        if (!batchId) {
          return;
        }
        const signals = set(mailBatchRegistry.register$, batchId);
        set(mailBatchRegistry.subscribe$, signal);
        await set(signals.preparePanel$, signal);
      },
    ),
  };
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
    contentReady$: preview.contentReady$,
    selectedArtifactText$: preview.text$,
    selectedArtifactMarkdownTree$: preview.markdownTree$,
    selectedArtifactResourceUrl$: preview.resourceUrl$,
    selectedArtifactImageUrl$: preview.imageUrl$,
    selectedArtifactShareUrl$: preview.shareUrl$,
  };
}

function createCancelSidebarMailBatch(
  target$: Computed<ThreadPanelTarget | null>,
) {
  return command(({ get, set }) => {
    const target = get(target$);
    if (target?.type === "email-batch") {
      set(target.signals.cancel$);
    }
  });
}

function createSidebarMailCloseCommands(
  target$: Computed<ThreadPanelTarget | null>,
  dismiss$: Command<void, []>,
) {
  const close$ = command(({ set }) => {
    set(dismiss$);
    set(changePanel$, null);
  });
  const deleteMailDraft$ = command(
    async (
      { get, set },
      draft: MailDraftSignals,
      reviewedMessageId: string | undefined,
      signal: AbortSignal,
    ) => {
      if (!(await set(draft.delete$, reviewedMessageId, signal))) {
        return;
      }
      signal.throwIfAborted();
      const target = get(target$);
      if (target?.type === "email-draft" && target.signals === draft) {
        set(close$);
      }
    },
  );
  return { close$, deleteMailDraft$ };
}

function targetLocation(
  target: NonMailThreadPanelTarget,
  owner?: string,
): PanelLocation {
  const source = owner ? { threadId: owner } : {};
  switch (target.type) {
    case "artifact": {
      return target.source.kind === "catalog"
        ? { panel: "artifact", artifactId: target.source.artifactId, ...source }
        : { panel: "attachment", ...source };
    }
    case "terminal":
    case "dashboard":
    case "desktop": {
      return {
        panel: target.type,
        connectionId: target.connectionId,
        projectId: target.projectId,
        ...source,
      };
    }
    case "remote-access": {
      return { panel: "computers", ...source };
    }
    default: {
      return { panel: target.type, ...source };
    }
  }
}

function createThreadTool(threadId: string) {
  const previewSession$ = state<ThreadPanelArtifactSource | null>(null);
  const tool$ = computed((get): NonMailThreadPanelTarget | null => {
    const params = get(searchParams$);
    if ((params.get("threadId") ?? get(pathParams$)?.threadId) !== threadId) {
      return null;
    }
    const panel = params.get("panel");
    switch (panel) {
      case "artifacts":
      case "automations":
      case "browser": {
        return { type: panel };
      }
      case "computers": {
        return { type: "remote-access" };
      }
      case "artifact":
      case "attachment": {
        const source = get(previewSession$);
        if (!source) {
          return null;
        }
        const matches =
          source.kind === "catalog"
            ? panel === "artifact" &&
              source.artifactId === params.get("artifactId")
            : panel === "attachment";
        return matches ? { type: "artifact", source } : null;
      }
      default: {
        return get(remotePanel$);
      }
    }
  });
  return { tool$, previewSession$ };
}

export function createThreadPanelSignals(
  threadId: string,
  mailRegistry: MailDraftCardSignalsRegistry,
  artifactCatalog: ArtifactCatalogViewSignals,
  artifactDetails: ReturnType<typeof createMessageArtifactDetails>,
  mailBatchRegistry?: MailDraftBatchCardSignalsRegistry,
): ThreadPanelSignals {
  const { tool$, previewSession$ } = createThreadTool(threadId);
  const targets = createThreadPanelTargetSignals(
    threadId,
    mailRegistry,
    tool$,
    mailBatchRegistry,
  );
  const cancelMailBatch$ = createCancelSidebarMailBatch(targets.target$);
  const readCatalogOwner$ = command(({ get }) => {
    const target = get(tool$);
    return target?.type === "artifact" && target.source.kind === "catalog"
      ? target.source.ownerSignal
      : undefined;
  });
  const refreshPreviewSessions$ = createCatalogPreviewSessionsRefresh$(
    artifactCatalog,
    readCatalogOwner$,
  );
  const internalEntryAnimationsEnabled$ = state(false);
  const internalAnimateEntry$ = state(false);
  const internalFullscreen$ = state(false);
  const automationEditor = createThreadAutomationEditorSignals();
  const imageCanvas = createZoomableImageCanvasSignals();
  const preview = createThreadPanelPreviewSignals(threadId, artifactCatalog);
  const previewContext = { openDiagram$: preview.diagram.open$, threadId };
  const { resetPanelSessionSignal$, startSession$ } =
    createThreadPanelSessionSignals(preview.diagram.dispose$);

  const publishTarget$ = command(
    ({ get, set }, target: NonMailThreadPanelTarget): void => {
      set(cancelMailBatch$);
      set(prepareNarrowPanelScroll$);
      if (get(tool$) === null) {
        set(internalAnimateEntry$, get(internalEntryAnimationsEnabled$));
      }
      if (get(tool$)?.type !== target.type) {
        set(internalFullscreen$, false);
      }
      set(imageCanvas.reset$);

      set(previewSession$, target.type === "artifact" ? target.source : null);
      const owner =
        get(pathParams$)?.threadId === threadId ? undefined : threadId;
      set(changePanel$, targetLocation(target, owner));
      detach(
        set(refreshWorkspaceLayout$, get(pageSignal$)),
        Reason.DomCallback,
      );
    },
  );

  const open$ = command(
    ({ set }, target: ThreadPanelOpenTarget, signal: AbortSignal): void => {
      set(startSession$, signal);
      set(publishTarget$, target);
    },
  );

  const openCatalogArtifact$ = createOpenCatalogArtifactCommand(
    startSession$,
    publishTarget$,
    artifactCatalog,
    preview.contentReady$,
    refreshPreviewSessions$,
  );

  const openAttachment$ = createOpenAttachmentCommand(
    startSession$,
    publishTarget$,
    previewContext,
    artifactDetails,
  );

  const dismiss$ = command(({ get, set }) => {
    set(cancelMailBatch$);
    set(resetPanelSessionSignal$);
    set(previewSession$, null);
    set(internalAnimateEntry$, false);
    set(internalFullscreen$, false);
    set(automationEditor.setEditingAutomation$, null);
    set(imageCanvas.reset$);
    detach(set(refreshClosedLayout$, get(pageSignal$)), Reason.DomCallback);
  });

  return {
    ...targets,
    node: createNodeSidebar(),
    computers: createComputersPanel(),
    artifactDetails,
    open$,
    openCatalogArtifact$,
    openAttachment$,
    refreshPreviewSessions$,
    ...createSidebarMailCloseCommands(targets.target$, dismiss$),
    dismiss$,
    animateEntry$: computed((get) => {
      const location = get(threadMailLocation$);
      return location?.threadId === threadId &&
        (location.view === "detail" || location.view === "batch")
        ? false
        : get(internalAnimateEntry$);
    }),
    enableEntryAnimations$: command(({ set }) => {
      set(internalEntryAnimationsEnabled$, true);
    }),
    ...automationEditor,
    fullscreen$: computed((get) => {
      return get(internalFullscreen$);
    }),
    toggleFullscreen$: command(({ get, set }) => {
      set(imageCanvas.reset$);
      set(internalFullscreen$, (fullscreen) => {
        return !fullscreen;
      });
      detach(
        set(refreshWorkspaceLayout$, get(pageSignal$)),
        Reason.DomCallback,
      );
    }),
    imageCanvas,
    artifactCatalog,
    ...preview,
  };
}
