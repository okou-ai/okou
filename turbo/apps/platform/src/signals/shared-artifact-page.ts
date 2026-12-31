import { command } from "ccstate";
import { tagArtifactSignIn } from "@okouai/core/artifact-referral";
import { createArtifactViewerFullscreenSignals } from "./artifact-viewer-fullscreen.ts";
import { createAttachmentPreviewSignals } from "./attachment-resource-url.ts";
import { clerk$ } from "./auth.ts";
import { classifyChatAttachment } from "./chat-page/parse-body-blocks.ts";
import { createMarkdownPreviewTree } from "./markdown-preview-tree.ts";
import type { MermaidDiagramPreviewCommand } from "./mermaid-diagram.ts";
import { createArtifactDiagramPreviewSignals } from "./artifact-diagram-preview.ts";
import type { AttachmentLightboxState } from "./okou-page/attachment-chips.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
} from "./text-preview.ts";
import { createZoomableImageCanvasSignals } from "./zoomable-image-canvas.ts";

export interface SharedArtifactPreview {
  readonly title: string;
  readonly filename: string;
  readonly contentType: string;
  readonly preview: AttachmentLightboxState;
  readonly publicUrl: string | null;
  readonly sharedThreadSnapshot: boolean;
}

export interface SharedArtifactContent {
  readonly title?: string;
  readonly editorArtifactId?: string;
  readonly filename: string;
  readonly contentType: string;
  readonly url: string;
  readonly expiresAt?: string;
  readonly sharedThreadSnapshot?: true;
}

export const signInToSharedArtifact$ = command(
  async ({ get }, returnUrl: string, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const signIn = new URL(
      clerk.buildSignInUrl({ redirectUrl: returnUrl }),
      location.origin,
    );
    tagArtifactSignIn(signIn, "shared_access");
    window.location.assign(signIn.href);
  },
);

export function createSharedArtifactPreview(
  artifact: SharedArtifactContent,
  referenceUrl: string,
  openDiagram$: MermaidDiagramPreviewCommand,
): SharedArtifactPreview {
  const kind = classifyChatAttachment(artifact);
  const contentUrl = new URL(artifact.url);
  contentUrl.hash = new URL(referenceUrl).hash;
  const previewSignals =
    artifact.expiresAt === undefined
      ? createAttachmentPreviewSignals(contentUrl.href, {
          contentType: artifact.contentType,
        })
      : createAttachmentPreviewSignals(referenceUrl, {
          contentType: artifact.contentType,
          resolvedToken: {
            token: contentUrl.href,
            expiresAt: artifact.expiresAt,
            publicUrl: null,
          },
        });
  const base = {
    filename: artifact.filename,
    contentType: artifact.contentType,
    url: referenceUrl,
    preview: previewSignals,
    ...previewSignals,
  };
  let preview: AttachmentLightboxState;
  if (isTextPreviewKind(kind)) {
    const text$ = createTextPreviewComputed(referenceUrl, base.resourceUrl$);
    preview =
      kind === "markdown"
        ? {
            ...base,
            kind,
            text$,
            markdownTree$: createMarkdownPreviewTree(
              text$,
              openDiagram$,
              undefined,
              {
                baseUrl: referenceUrl,
              },
            ),
          }
        : { ...base, kind, text$ };
  } else {
    preview = { ...base, kind };
  }
  return {
    title: artifact.title ?? artifact.filename,
    filename: artifact.filename,
    contentType: artifact.contentType,
    preview,
    publicUrl: artifact.expiresAt === undefined ? contentUrl.href : null,
    sharedThreadSnapshot: artifact.sharedThreadSnapshot === true,
  };
}

export function createSharedArtifactViewerSignals() {
  const diagram = createArtifactDiagramPreviewSignals();
  return {
    imageCanvas: createZoomableImageCanvasSignals(),
    fullscreen: createArtifactViewerFullscreenSignals(diagram.visible$),
    // A Markdown artifact can embed a diagram, which this page presents in a
    // dialog over the artifact it belongs to.
    diagram,
  };
}

export type SharedArtifactViewerSignals = ReturnType<
  typeof createSharedArtifactViewerSignals
>;
