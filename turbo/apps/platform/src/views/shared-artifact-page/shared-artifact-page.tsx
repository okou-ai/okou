import { artifactTitles$ } from "../../signals/artifacts-page/owned-artifacts.ts";
import {
  ArtifactBanner,
  ArtifactBannerActions,
} from "@okouai/ui/components/ui/artifact-banner";
import { artifactHomePath } from "@okouai/core/artifact-referral";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import {
  PanelSeparator,
  PreserveScrollAnchor,
  Button,
  IconButton,
  cn,
  buttonVariants,
  Tooltip,
  TooltipProvider,
  TooltipTrigger,
  TooltipContent,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  ArrowLeft,
  ArrowUpRight,
  Maximize,
  Minimize,
  Share2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { BRAND_NAME } from "../../signals/branding.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { shellDocumentAttributesRef$ } from "../../signals/theme.ts";
import type {
  SharedArtifactPreview,
  SharedArtifactViewerSignals,
} from "../../signals/shared-artifact-page.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ArtifactAccessCard } from "../components/artifact-access-card.tsx";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";
import { ArtifactPreviewBody } from "../okou-page/attachment-chips.tsx";
import { ArtifactDownloadMenu } from "../okou-page/artifact-actions.tsx";
import { ArtifactShareMenu } from "../okou-page/artifact-share-menu.tsx";
import { ArtifactPageDeleteButton } from "../okou-page/artifact-deletion.tsx";
import {
  getArtifactShareScope,
  type ArtifactShareSession,
} from "../../signals/artifact-sharing.ts";
import {
  artifactFallbackSubtitle,
  artifactSupportsFullscreen,
} from "../okou-page/artifact-display.ts";
import {
  messageArtifactKey,
  copyAttachmentLinkToClipboard,
} from "../okou-page/attachment-url.ts";

function ArtifactViewerActions({
  artifact,
  viewer,
}: {
  artifact: SharedArtifactPreview;
  viewer: SharedArtifactViewerSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const reference = parseArtifactReference(
    artifact.preview.url,
    location.origin,
  );
  const enterFullscreen = useSet(viewer.fullscreen.enter$);
  const enterButtonRef = useSet(viewer.fullscreen.enterButtonRef$);
  const continueUrl = new URL(
    artifactHomePath("shared_continue"),
    window.location.origin,
  );
  continueUrl.searchParams.set(
    "prompt",
    t(
      ($) => {
        return $.artifacts.viewer.continuePrompt;
      },
      { url: artifact.preview.url },
    ),
  );
  const continueLabel = t(
    ($) => {
      return $.artifacts.viewer.continueWithBrand;
    },
    { brandName: BRAND_NAME },
  );
  return (
    <ArtifactBannerActions>
      {artifact.publicUrl === null && !artifact.sharedThreadSnapshot ? (
        <ArtifactShareMenu
          surface="viewer"
          url={artifact.preview.url}
          copyUrl={window.location.href}
          iconSize="md"
        />
      ) : (
        <Button
          variant="quiet"
          size="icon-sm"
          iconSize="md"
          showTooltip
          aria-label={t(($) => {
            return $.artifacts.actions.share;
          })}
          onClick={() => {
            detach(
              copyAttachmentLinkToClipboard(window.location.href, pageSignal),
              Reason.DomCallback,
            );
          }}
        >
          <Share2 />
        </Button>
      )}
      <ArtifactDownloadMenu
        filename={artifact.filename}
        contentType={artifact.contentType}
        previewKind={artifact.preview.kind}
        url={artifact.preview.url}
        iconSize="md"
        showGoogleDriveAction={false}
      />
      {reference && !artifact.sharedThreadSnapshot && (
        <ArtifactPageDeleteButton favoriteUrl={artifact.preview.url} />
      )}
      {artifactSupportsFullscreen(artifact.preview.kind) && (
        <Button
          ref={enterButtonRef}
          variant="quiet"
          size="icon-sm"
          iconSize="md"
          showTooltip
          aria-label={t(($) => {
            return $.artifacts.actions.enterFullscreen;
          })}
          onClick={() => {
            enterFullscreen();
          }}
        >
          <Maximize aria-hidden />
        </Button>
      )}
      <PanelSeparator />
      <TooltipProvider delay={200}>
        <Tooltip>
          <TooltipTrigger
            render={
              <a
                href={continueUrl.href}
                aria-label={continueLabel}
                className={cn(
                  buttonVariants({ size: "sm" }),
                  "ml-1 h-8 w-8 p-0 sm:ml-2 sm:w-auto sm:px-3",
                )}
              >
                <span className="hidden sm:inline">{continueLabel}</span>
                <ArrowUpRight size={18} className="sm:hidden" aria-hidden />
              </a>
            }
          />
          <TooltipContent role="tooltip">
            <p className="text-xs">{continueLabel}</p>
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
    </ArtifactBannerActions>
  );
}

function ArtifactShareAudienceLabel({
  session,
}: {
  session: ArtifactShareSession;
}) {
  const { t } = useTranslation();
  const details = useLastResolved(session.details$);
  if (!details?.status) {
    return null;
  }
  return (
    <>
      {" · "}
      {details.audience === "public"
        ? t(($) => {
            return $.artifacts.sharing.publicAccess;
          })
        : details.audience === "organization"
          ? t(($) => {
              return $.artifacts.sharing.organization;
            })
          : t(($) => {
              return $.artifacts.sharing.onlyMe;
            })}
    </>
  );
}

/**
 * Who can reach this artifact is a standing fact about it, not something the
 * owner should have to open a menu to recall. A public reference says so by
 * itself; anything else is only known once the share read resolves, and an
 * unresolved read prints nothing rather than guessing an audience.
 */
function ArtifactVisibilityLabel({
  artifact,
}: {
  artifact: SharedArtifactPreview;
}) {
  const { t } = useTranslation();
  const sharing = getArtifactShareScope("viewer");
  const view = useGet(sharing.view$);
  if (artifact.sharedThreadSnapshot) {
    return null;
  }
  if (artifact.publicUrl !== null) {
    return (
      <>
        {" · "}
        {t(($) => {
          return $.artifacts.sharing.publicAccess;
        })}
      </>
    );
  }
  return view ? (
    <ArtifactShareAudienceLabel
      session={sharing.session}
      key={view.source.url}
    />
  ) : null;
}

export function SharedArtifactPage({
  artifact,
  viewer,
}: {
  artifact: SharedArtifactPreview | null;
  viewer: SharedArtifactViewerSignals;
}) {
  const { t } = useTranslation();
  const mountRef = useSet(shellDocumentAttributesRef$);
  const fullscreen = useGet(viewer.fullscreen.fullscreen$);
  const containerRef = useSet(viewer.fullscreen.containerRef$);
  const container = useGet(viewer.fullscreen.container$);
  const exitButtonRef = useSet(viewer.fullscreen.exitButtonRef$);
  const exitFullscreen = useSet(viewer.fullscreen.exit$);
  const pageSignal = useGet(pageSignal$);
  const exitLabel = t(($) => {
    return $.artifacts.actions.exitFullscreen;
  });
  const titles = useGet(artifactTitles$);
  const title =
    (artifact && !artifact.sharedThreadSnapshot
      ? titles.get(messageArtifactKey(artifact.preview.url))?.title
      : undefined) ??
    artifact?.title ??
    t(($) => {
      return $.artifacts.title;
    });
  return (
    <PreserveScrollAnchor
      layoutKey={fullscreen}
      anchor={
        artifact?.preview.kind === "markdown"
          ? {
              viewportSelector: '[data-testid="artifact-dialog-stage"]',
              anchorSelector: "h1, h2, h3, h4, h5, h6, p, pre, li, tr",
            }
          : undefined
      }
    >
      <div
        ref={mountRef}
        className="flex h-dvh min-h-0 flex-col overflow-hidden bg-background text-foreground"
      >
        <ArtifactBanner
          hidden={fullscreen}
          title={title}
          homeUrl={artifactHomePath("shared_logo")}
          brandName={BRAND_NAME}
          brandMark={<ProductBrandMark size="small" />}
          subtitle={
            artifact !== null ? (
              <>
                {artifactFallbackSubtitle(
                  artifact.preview.kind,
                  artifact.filename,
                )}
                <ArtifactVisibilityLabel artifact={artifact} />
              </>
            ) : undefined
          }
        >
          {artifact !== null ? (
            <ArtifactViewerActions artifact={artifact} viewer={viewer} />
          ) : (
            <a
              href={artifactHomePath("shared_back")}
              className={buttonVariants({ variant: "quiet", size: "sm" })}
            >
              <ArrowLeft aria-hidden />
              {t(
                ($) => {
                  return $.artifacts.access.backToBrand;
                },
                { brandName: BRAND_NAME },
              )}
            </a>
          )}
        </ArtifactBanner>
        <main
          ref={containerRef}
          className={cn(
            "relative min-h-0 flex-1",
            fullscreen ? "bg-muted" : "bg-muted/30",
            artifact === null ? "overflow-y-auto" : "overflow-hidden",
          )}
        >
          {artifact !== null ? (
            <ArtifactPreviewBody
              artifact={undefined}
              // Escape leaves fullscreen through a document listener, which a
              // cross-origin frame would swallow, so the frame keeps the focus
              // it took on mount instead of claiming it again on the switch.
              focusHtmlOnMount={!fullscreen}
              fullscreen={fullscreen}
              imageCanvasSignals={viewer.imageCanvas}
              preview={artifact.preview}
            />
          ) : (
            <ArtifactAccessCard />
          )}
          {artifact !== null && fullscreen && (
            <IconButton
              ref={exitButtonRef}
              aria-label={exitLabel}
              aria-keyshortcuts="Escape"
              className="absolute right-6 top-6 z-20 size-11 border border-border/70 bg-background/90 text-foreground opacity-40 backdrop-blur-sm transition-none hover:opacity-100 focus-visible:opacity-100 active:opacity-100 sm:size-9"
              onClick={() => {
                exitFullscreen(pageSignal);
              }}
            >
              <Minimize size={18} aria-hidden />
            </IconButton>
          )}
        </main>
        <ArtifactDiagramLightbox
          signals={viewer.diagram}
          portalContainer={container}
        />
      </div>
    </PreserveScrollAnchor>
  );
}
