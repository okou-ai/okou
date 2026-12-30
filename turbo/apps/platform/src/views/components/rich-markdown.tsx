import { useDesktopFileMenu } from "../okou-page/desktop-menu.ts";
import {
  MediaQuoteButton,
  useChatMediaQuoteEnabled,
} from "../okou-page/media-quote-button.tsx";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useAttachmentLink } from "../okou-page/attachment-link.ts";
import {
  isArtifactPreviewSupported,
  type ArtifactDescriptor,
} from "../../signals/chat-page/artifact-card-signals.ts";
import { WorkflowRecapView } from "./workflow-recap-card.tsx";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import type { Element, Root } from "hast";
import { toJsxRuntime } from "hast-util-to-jsx-runtime";
import {
  AudioLines,
  File,
  FileArchive,
  FileCode2,
  FileText,
  Globe,
  Image,
  Loader2,
  Presentation,
  Table2,
  Video,
} from "lucide-react";
import type {
  ComponentPropsWithoutRef,
  ComponentPropsWithRef,
  ReactNode,
} from "react";
import { Fragment, jsx, jsxs } from "react/jsx-runtime";
import { useTranslation } from "react-i18next";
import { iso } from "zod";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { cn } from "@okouai/ui";
import { CopyLinkHoverCard } from "@okouai/ui/components/ui/copy-link-hover-card";
import { chatExternalLinkCopy$ } from "../../signals/external/feature-switch.ts";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { parseChatThreadLink } from "../../lib/chat-thread-link.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import {
  openThreadMailBatch$,
  openThreadMailDraft$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { isPresentationUpgradeLink } from "../../signals/chat-page/plan-upgrade-block.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { browserExactDateTimeFormat$ } from "../../signals/locale-formatters.ts";
import type { MarkdownCardRef } from "../../signals/chat-page/markdown-card-ref.ts";
import type { HostedSiteCard } from "../../signals/hosted-site-card.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import {
  attachmentThumbnailUrl,
  type AttachmentPreviewSignals,
} from "../../signals/attachment-resource-url.ts";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { resolveArtifactImageTransformOrigin } from "../../lib/platform-host.ts";
import {
  ChatVideoPreviewButton,
  MarkdownCardView,
} from "../okou-page/chat-body-cards.tsx";
import type { SharedThreadArtifactSignals } from "../../signals/shared-thread-page/shared-thread-rich-content.ts";
import { FilePreviewIcon } from "../okou-page/file-preview-icon.tsx";
import { ArtifactLinkHoverCard } from "../okou-page/artifact-link-hover-card.tsx";
import { ChatMediaGalleryView } from "../okou-page/chat-media-gallery.tsx";
import {
  fallbackHtmlPreviewTitle,
  shouldUseNativeAnchorNavigation,
  SitePreviewCard,
  SitePreviewContent,
  SitePreviewViewport,
} from "../okou-page/attachment-preview.tsx";
import { ChatThreadLinkChip } from "./chat-thread-link-chip.tsx";
import { CodeBlockCopyButton } from "./code-block-copy-button.tsx";
import { PatchPreview } from "./patch-preview.tsx";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";
import { MarkdownColorPreview } from "./markdown-color-preview.tsx";
import { MarkdownTable } from "./markdown-table.tsx";
import { MarkdownFrame } from "./markdown-frame.tsx";
import { MathFormulaView } from "./math-formula.tsx";
import { urlLabel } from "./url-label.tsx";
import { MermaidDiagramView } from "./mermaid-diagram.tsx";
import { MarkdownHtmlPreview } from "./markdown-html-preview.tsx";

type MarkdownNodeProp = { node?: Element };
type MarkdownAnchorProps = ComponentPropsWithRef<"a"> & MarkdownNodeProp;
type MarkdownImageProps = ComponentPropsWithoutRef<"img"> & MarkdownNodeProp;
type MarkdownVideoProps = ComponentPropsWithoutRef<"video"> & MarkdownNodeProp;
type MarkdownSpanProps = ComponentPropsWithoutRef<"span"> & MarkdownNodeProp;
type MarkdownTimeProps = ComponentPropsWithoutRef<"time"> & MarkdownNodeProp;
type MarkdownDivProps = ComponentPropsWithoutRef<"div"> & {
  node?: Element;
};
type MarkdownPreProps = ComponentPropsWithoutRef<"pre"> & MarkdownNodeProp;

function omitMarkdownNodeProp<Props extends object>(
  props: Props,
): Omit<Props, "node"> {
  const cleanProps = { ...props };
  delete (cleanProps as Partial<MarkdownNodeProp>).node;
  return cleanProps;
}

function PlainLink({
  href,
  children,
  icon,
  ...rest
}: MarkdownAnchorProps & { icon?: ReactNode }) {
  const linkProps = omitMarkdownNodeProp(rest);
  const address =
    typeof children === "string" && /^(?:https?:\/\/|www\.)/iu.test(children)
      ? children
      : undefined;
  const absolute = address?.startsWith("www.") ? `http://${address}` : address;
  const displaysDestination =
    absolute !== undefined &&
    (absolute === href ||
      (URL.canParse(absolute) && new URL(absolute).href === href));
  return (
    <a
      {...linkProps}
      href={href}
      target={href?.startsWith("#") ? "_self" : "_blank"}
      rel="noopener noreferrer"
    >
      {icon}
      {address && displaysDestination ? urlLabel(address) : children}
    </a>
  );
}

interface MediaImageProps {
  threadId?: string;
  src: string | undefined;
  url: string;
  alt: string;
  load: ImageLoadSignals;
  insideLink?: boolean;
  /** Present when the surface can present this image without leaving it. */
  onActivate?: () => void;
  desktopPreview?: () => unknown;
  filename?: string;
  resolutionFailed?: boolean;
}

// 2x Retina target for the w-[200px] aspect-[10/9] Markdown thumbnail.
const MARKDOWN_IMAGE_THUMBNAIL_SIZE = { width: 400, height: 360 } as const;
// 2x Retina target for the w-[min(100%,400px)] aspect-[16/10] video poster.
const MARKDOWN_VIDEO_POSTER_SIZE = { width: 800, height: 500 } as const;

function markdownThumbnail(src: string | undefined) {
  return src === undefined
    ? undefined
    : r2ImageTransformUrl(
        src,
        MARKDOWN_IMAGE_THUMBNAIL_SIZE,
        resolveArtifactImageTransformOrigin(),
      );
}

function MediaImage({
  threadId,
  src,
  url,
  alt,
  load,
  insideLink = false,
  onActivate,
  desktopPreview,
  filename,
  resolutionFailed = false,
}: MediaImageProps) {
  const { t } = useTranslation();
  const menu = useDesktopFileMenu();
  const loadStatus = useGet(load.status$);
  const imageStatus = resolutionFailed ? "error" : loadStatus;
  const thumbnailSrc = markdownThumbnail(src);
  const markLoaded = useSet(load.loaded$);
  const markFailed = useSet(load.failed$);
  const mediaQuoteEnabled = useChatMediaQuoteEnabled();
  const showPlaceholder = imageStatus !== "loaded";
  const showQuoteButton =
    Boolean(threadId) &&
    mediaQuoteEnabled &&
    !insideLink &&
    imageStatus !== "error";

  const frameClassName =
    "grid aspect-[10/9] w-[200px] max-w-full grid-cols-[minmax(0,1fr)] grid-rows-[minmax(0,1fr)] overflow-hidden rounded-lg border border-foreground/10 bg-muted/30";
  const className = showQuoteButton ? frameClassName : `my-1 ${frameClassName}`;
  const preview = (
    <>
      {showPlaceholder && (
        <span
          data-testid="markdown-image-preview-loading"
          role={imageStatus === "error" ? "status" : undefined}
          aria-label={
            imageStatus === "error"
              ? t(($) => {
                  return $.artifacts.access.title;
                })
              : undefined
          }
          className="col-start-1 row-start-1 z-10 flex h-full w-full min-h-0 min-w-0 items-center justify-center bg-muted/70 text-muted-foreground"
        >
          {imageStatus === "loading" ? (
            <Loader2 size={18} className="animate-spin" />
          ) : (
            <Image size={18} />
          )}
        </span>
      )}
      {thumbnailSrc !== undefined && (
        <img
          key={thumbnailSrc}
          src={thumbnailSrc}
          onContextMenu={(event) => {
            if (imageStatus === "loaded") {
              menu(event, {
                url,
                filename: filename ?? alt,
                image: true,
                threadId,
                preview: desktopPreview ?? onActivate,
                shareAvailable: !!desktopPreview,
              });
            }
          }}
          alt={alt}
          loading="lazy"
          onLoad={markLoaded}
          onError={markFailed}
          className={`col-start-1 row-start-1 block h-full w-full min-h-0 min-w-0 object-contain ${
            showPlaceholder ? "opacity-0" : ""
          }`}
        />
      )}
    </>
  );

  // A linked Markdown thumbnail already has its own destination.
  if (insideLink) {
    return (
      <span data-markdown-ui className={className}>
        {preview}
      </span>
    );
  }
  const link = (
    <a
      data-markdown-ui
      href={url}
      target="_blank"
      rel="noopener noreferrer"
      className={className}
      onClick={
        onActivate === undefined
          ? undefined
          : (event) => {
              if (shouldUseNativeAnchorNavigation(event)) {
                return;
              }
              event.preventDefault();
              onActivate();
            }
      }
    >
      {preview}
    </a>
  );
  if (!showQuoteButton || !threadId) {
    return link;
  }
  return (
    <span
      data-markdown-ui
      className="group/quote relative my-1 block w-fit max-w-full"
    >
      {link}
      <MediaQuoteButton
        threadId={threadId}
        kind="image"
        label={alt}
        url={url}
        thumbnail={thumbnailSrc}
      />
    </span>
  );
}

const ARTIFACT_LINK_ICONS = {
  image: Image,
  video: Video,
  website: Globe,
  document: FileText,
  spreadsheet: Table2,
  presentation: Presentation,
  audio: AudioLines,
  code: FileCode2,
  archive: FileArchive,
  file: File,
} as const;
const CODE_FILE_RE =
  /\.(?:[cm]?[jt]sx?|py|pyi|ipynb|rb|php|go|rs|java|kts?|swift|c|cpp|h|hpp|cs|sh|bash|zsh|sql|css|scss|sass|less|vue|svelte|jsonc?|jsonl|ndjson|xml|ya?ml|toml)$/iu;
const CODE_CONTENT_TYPE_RE =
  /^(?:application|text)\/(?:[a-z0-9.+-]+\+)?(?:json|javascript|ecmascript|typescript|xml|yaml|x-yaml|toml|sql|css|x-python|x-ruby|x-sh|x-shellscript)$/iu;

function ArtifactLinkIcon({
  artifact,
}: {
  readonly artifact: ArtifactDescriptor;
}) {
  const fileType = artifactDownloadType({
    filename: artifact.filename,
    contentType: artifact.contentType,
    previewKind: artifact.kind,
  });
  const isCode =
    (fileType === "document" || fileType === "other") &&
    (artifact.kind === "json" ||
      CODE_FILE_RE.test(artifact.filename) ||
      CODE_CONTENT_TYPE_RE.test(
        artifact.contentType?.split(";", 1)[0]?.trim() ?? "",
      ));
  const iconKind = isCode
    ? "code"
    : fileType === "pdf"
      ? "document"
      : fileType === "html"
        ? "website"
        : fileType === "other"
          ? "file"
          : fileType;
  const Icon = ARTIFACT_LINK_ICONS[iconKind];
  return (
    <Icon
      aria-hidden="true"
      className="mr-1 inline-block align-[-0.1em]"
      size={14}
      data-testid={`markdown-artifact-link-icon-${iconKind}`}
    />
  );
}

function PresentationUpgradeLink({ children, ...props }: MarkdownAnchorProps) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const openPlans = useSet(openSettingsBillingPlansDialog$);
  return (
    <PlainLink
      {...props}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        event.preventDefault();
        detach(
          openPlans("presentation_prompt_limit", viewSignal),
          Reason.DomCallback,
        );
      }}
    >
      {children === props.href
        ? t(($) => {
            return $.chat.billing.comparePlans;
          })
        : children}
    </PlainLink>
  );
}

function MailDraftBatchLink({
  card,
  ...props
}: MarkdownAnchorProps & {
  readonly card: Extract<MarkdownCardRef, { kind: "mail-draft-batch" }>;
}) {
  const batch = useLoadable(card.signals.storedBatch$);
  const viewSignal = useViewSignal();
  const open = useSet(openThreadMailBatch$);
  return (
    <PlainLink
      {...props}
      onClick={(event) => {
        if (
          batch.state !== "hasData" ||
          !batch.data ||
          shouldUseNativeAnchorNavigation(event)
        ) {
          return;
        }
        event.preventDefault();
        open(card.signals.threadId, card.signals.batchId, viewSignal);
      }}
    />
  );
}

type MediaLinkProps = MarkdownAnchorProps & { readonly hoverCard?: boolean };

function ArtifactTextLink({
  card,
  href,
  children,
  ...rest
}: MarkdownAnchorProps & {
  card: Extract<MarkdownCardRef, { kind: "artifact" }>;
}) {
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const openArtifact = useSet(openMarkdownArtifact$);
  const menu = useDesktopFileMenu();
  const display = useLastResolved(card.signals.descriptor$) ?? card.signals;
  const download = useAttachmentLink(
    isArtifactPreviewSupported(display) ? null : display,
  );
  return (
    <PlainLink
      {...rest}
      href={download?.href ?? href}
      onContextMenu={(event) => {
        menu(event, {
          url: card.signals.url,
          filename: display.filename,
          image: display.kind === "image",
          threadId: card.threadId,
          preview: download
            ? undefined
            : () => {
                return openArtifact(
                  { ...card, imagePreviewMode: "sidebar" },
                  rootSignal,
                  viewSignal,
                );
              },
          shareAvailable: !download,
        });
      }}
      icon={<ArtifactLinkIcon artifact={display} />}
      onClick={(event) => {
        if (download) {
          download.onClick(event);
          return;
        }
        if (!shouldUseNativeAnchorNavigation(event)) {
          event.preventDefault();
          detach(
            openArtifact(card, rootSignal, viewSignal),
            Reason.DomCallback,
          );
        }
      }}
    >
      {children}
    </PlainLink>
  );
}

function isTextLinkNode(node: Element | undefined): boolean {
  return node !== undefined && !containsMarkdownImage(node);
}

function MailDraftLink({
  card,
  ...props
}: MarkdownAnchorProps & {
  readonly card: Extract<MarkdownCardRef, { kind: "mail-draft" }>;
}) {
  const openMailDraft = useSet(openThreadMailDraft$);
  const page = useGet(pageSignal$);
  return (
    <PlainLink
      {...props}
      onClick={(event) => {
        if (!shouldUseNativeAnchorNavigation(event)) {
          event.preventDefault();
          openMailDraft(card.signals.threadId, card.signals.mailDraftId, page);
        }
      }}
    />
  );
}

function ArtifactMediaLink({
  card,
  href,
  children,
  hoverCard,
  ...rest
}: MediaLinkProps & {
  readonly card: Extract<MarkdownCardRef, { kind: "artifact" }>;
}) {
  const link = (
    <ArtifactTextLink card={card} href={href} {...rest}>
      {children}
    </ArtifactTextLink>
  );
  if (!hoverCard) {
    return link;
  }
  const offset = rest.node?.position?.start?.offset;
  const hoverCardKey = `${card.threadId}:${card.eventId}:${card.signals.url}:${String(offset ?? "")}`;
  const label = rest.node ? markdownNodeText(rest.node).trim() : "";
  return (
    <ArtifactLinkHoverCard
      card={card}
      hoverCardKey={hoverCardKey}
      label={label === "" ? undefined : label}
      trigger={link}
    />
  );
}

function MediaLink({
  href,
  children,
  hoverCard = false,
  ...rest
}: MediaLinkProps) {
  const card = rest.node?.data?.card;
  if (!card && href && isPresentationUpgradeLink(href)) {
    return (
      <PresentationUpgradeLink href={href} {...rest}>
        {children}
      </PresentationUpgradeLink>
    );
  }
  if (card?.kind === "mail-draft-batch") {
    return (
      <MailDraftBatchLink card={card} href={href} {...rest}>
        {children}
      </MailDraftBatchLink>
    );
  }
  if (card?.kind === "mail-draft") {
    return (
      <MailDraftLink card={card} href={href} {...rest}>
        {children}
      </MailDraftLink>
    );
  }
  if (card?.kind === "artifact") {
    return (
      <ArtifactMediaLink
        card={card}
        href={href}
        hoverCard={hoverCard}
        {...rest}
      >
        {children}
      </ArtifactMediaLink>
    );
  }
  if (hoverCard && href && isTextLinkNode(rest.node)) {
    return (
      <ChatTextLink href={href} {...rest}>
        {children}
      </ChatTextLink>
    );
  }
  return (
    <PlainLink href={href} {...rest}>
      {children}
    </PlainLink>
  );
}

function ChatTextLink({
  href,
  ...rest
}: MarkdownAnchorProps & { href: string }) {
  const enabled = useGet(chatExternalLinkCopy$);
  const { t } = useTranslation();
  const link = <PlainLink href={href} {...rest} />;
  const url =
    enabled && !href.startsWith("#")
      ? URL.parse(href, window.location.href)
      : null;
  if (!url || (url.protocol !== "https:" && url.protocol !== "http:")) {
    return link;
  }
  return (
    <CopyLinkHoverCard
      key={url.href}
      trigger={link}
      href={url.href}
      copyLabel={t(($) => {
        return $.artifacts.sharing.copyLink;
      })}
      copiedLabel={t(($) => {
        return $.artifacts.sharing.copied;
      })}
      manualLabel={t(($) => {
        return $.chat.actions.copyLinkManually;
      })}
    />
  );
}

function MediaLinkWithHoverCard(props: MarkdownAnchorProps) {
  return <MediaLinkRenderer {...props} hoverCard />;
}

function ArtifactImage({
  card,
  alt,
  insideLink,
}: {
  card: Extract<MarkdownCardRef, { kind: "artifact" }>;
  alt: string;
  insideLink?: boolean;
}) {
  const src = useLastResolved(card.signals.thumbnailUrl$);
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const openArtifact = useSet(openMarkdownArtifact$);
  return (
    <MediaImage
      src={src}
      url={card.signals.url}
      filename={card.signals.filename}
      desktopPreview={() => {
        return openArtifact(
          { ...card, imagePreviewMode: "sidebar" },
          rootSignal,
          viewSignal,
        );
      }}
      alt={alt}
      threadId={card.threadId}
      load={card.signals.previewImageLoad}
      insideLink={insideLink}
      onActivate={() => {
        detach(openArtifact(card, rootSignal, viewSignal), Reason.DomCallback);
      }}
    />
  );
}

// Module-scope renderers passed into MarkdownPreview's `components` map.
// Function identity is stable across renders, which keeps MarkdownPreview
// from re-mounting the children at <a>/<img> positions on parent re-render.
function PlainLinkRenderer(
  props: { children?: ReactNode } & MarkdownAnchorProps,
) {
  const { children, ...rest } = props;
  return <PlainLink {...rest}>{children}</PlainLink>;
}

function MediaLinkRenderer(props: MediaLinkProps) {
  const { children, ...rest } = props;
  const node = props.node;
  const chatThreadLink =
    node !== undefined &&
    node.data?.card === undefined &&
    !containsMarkdownImage(node) &&
    typeof props.href === "string"
      ? parseChatThreadLink(props.href, window.location.origin)
      : null;
  if (chatThreadLink !== null && node !== undefined) {
    // The chip reads as the link's own text: an autolinked URL shows itself,
    // an authored label such as a serialized chat mention is kept.
    return (
      <ChatThreadLinkChip
        {...chatThreadLink}
        title={markdownNodeText(node)}
        insideMarkdown
      />
    );
  }
  return <MediaLink {...rest}>{children}</MediaLink>;
}

function ResolvedDocumentImage({
  preview,
  ...props
}: {
  readonly preview: AttachmentPreviewSignals;
} & ComponentPropsWithoutRef<"img">) {
  const { t } = useTranslation();
  const source = useLoadable(preview.imageUrl$);
  if (source.state === "hasError") {
    return (
      <span role="status">
        {t(($) => {
          return $.artifacts.access.title;
        })}
      </span>
    );
  }
  return (
    <img
      {...props}
      src={source.state === "hasData" ? source.data : undefined}
    />
  );
}

function PlainImageRenderer(props: MarkdownImageProps) {
  const { src, alt, ...rest } = props;
  const imageProps = { ...omitMarkdownNodeProp(rest), src, alt };
  const preview = props.node?.data?.markdownImagePreview;
  return preview ? (
    <ResolvedDocumentImage {...imageProps} preview={preview} />
  ) : (
    <img {...imageProps} />
  );
}

function ResolvedMediaVideo({
  preview,
  ...props
}: {
  readonly preview: AttachmentPreviewSignals;
} & ComponentPropsWithoutRef<"video">) {
  const posterSource = useLastResolved(preview.thumbnailSource$);
  const poster = posterSource
    ? attachmentThumbnailUrl(posterSource, MARKDOWN_VIDEO_POSTER_SIZE)
    : undefined;
  return <video {...props} poster={poster} />;
}

function MediaVideoRenderer({ poster, ...props }: MarkdownVideoProps) {
  const preview = props.node?.data?.videoPosterPreview;
  const videoProps = {
    ...omitMarkdownNodeProp(props),
    className: cn(
      props.className,
      "absolute inset-0 h-full w-full object-contain",
    ),
  };
  return (
    <span
      data-markdown-ui
      className="relative my-1 block aspect-[16/10] w-[min(100%,400px)] max-w-full overflow-hidden rounded-lg"
    >
      {preview ? (
        <ResolvedMediaVideo {...videoProps} preview={preview} />
      ) : (
        <video
          {...videoProps}
          poster={
            poster
              ? r2ImageTransformUrl(
                  poster,
                  MARKDOWN_VIDEO_POSTER_SIZE,
                  resolveArtifactImageTransformOrigin(),
                )
              : undefined
          }
        />
      )}
    </span>
  );
}

function MediaImageRenderer(props: MarkdownImageProps) {
  const { src, alt } = props;
  const card = props.node?.data?.card;
  if (card?.kind === "artifact") {
    return card.signals.kind === "image" ? (
      <ArtifactImage
        card={card}
        alt={alt ?? ""}
        insideLink={props.node?.data?.imageInsideLink}
      />
    ) : (
      <MarkdownCardView card={card} label={alt} />
    );
  }
  const load = props.node?.data?.imageLoadSignals;
  if (typeof src === "string" && isSafeMediaUrl(src) && load) {
    return (
      <MediaImage
        src={src}
        url={src}
        alt={alt ?? ""}
        threadId={props.node?.data?.imageThreadId}
        load={load}
        insideLink={props.node?.data?.imageInsideLink}
      />
    );
  }
  return null;
}

/**
 * A hosted site embedded as a Markdown image. Without artifact signals to open
 * it in place, the card opens the site itself in a new tab.
 */
function MarkdownSitePreview({ site }: { readonly site: HostedSiteCard }) {
  const title = fallbackHtmlPreviewTitle(
    site.title.trim() || site.url,
    site.url,
  );
  return (
    <SitePreviewCard
      href={site.url}
      testId="markdown-site-preview"
      openInNewTab
      title={title}
    >
      <SitePreviewViewport src={site.url} title={title} />
    </SitePreviewCard>
  );
}

function LinkedArtifactImage({
  signals,
  alt,
  insideLink,
}: {
  readonly signals: SharedThreadArtifactSignals;
  readonly alt: string;
  readonly insideLink?: boolean;
}) {
  const thumbnail = useLoadable(signals.thumbnailUrl$);
  const openPreview = useSet(signals.openPreview$);
  const viewSignal = useViewSignal();
  return (
    <MediaImage
      src={thumbnail.state === "hasData" ? thumbnail.data : undefined}
      url={signals.url}
      alt={alt}
      load={signals.previewImageLoad}
      insideLink={insideLink}
      onActivate={() => {
        openPreview(alt, viewSignal);
      }}
      resolutionFailed={thumbnail.state === "hasError"}
    />
  );
}

/** Whether a Markdown link wraps an image, which a chip would drop. */
function containsMarkdownImage(node: Element): boolean {
  return node.children.some((child) => {
    return (
      child.type === "element" &&
      (child.tagName === "img" || containsMarkdownImage(child))
    );
  });
}

/** The words a Markdown node reads as, which is the label its author wrote. */
function markdownNodeText(node: Element): string {
  return node.children
    .map((child) => {
      if (child.type === "text") {
        return child.value;
      }
      return child.type === "element" ? markdownNodeText(child) : "";
    })
    .join("");
}

/** A Markdown link whose destination this page presents in its own dialog. */
function SharedThreadArtifactLink({
  signals,
  label,
  children,
  ...rest
}: {
  readonly signals: SharedThreadArtifactSignals;
  readonly label: string;
  readonly children?: ReactNode;
} & MarkdownAnchorProps) {
  const openPreview = useSet(signals.openPreview$);
  const viewSignal = useViewSignal();
  return (
    <PlainLink
      {...rest}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        event.preventDefault();
        openPreview(label, viewSignal);
      }}
    >
      {children}
    </PlainLink>
  );
}

export function SharedThreadArtifactCard({
  signals,
  label,
  compact = false,
}: {
  readonly signals: SharedThreadArtifactSignals;
  readonly label: string;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const resourceUrl = useLoadable(signals.resourceUrl$);
  const openPreview = useSet(signals.openPreview$);
  const viewSignal = useViewSignal();
  const title =
    signals.kind === "html"
      ? fallbackHtmlPreviewTitle(label.trim() || signals.filename, signals.url)
      : label.trim() || signals.filename;
  if (signals.kind === "video") {
    return (
      <ChatVideoPreviewButton
        signals={signals}
        compact={compact}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: title,
          },
        )}
        filename={signals.filename}
        onPreview={() => {
          openPreview(title, viewSignal);
        }}
        testId="markdown-artifact-preview-video"
        unavailableLabel={
          resourceUrl.state === "hasError"
            ? t(($) => {
                return $.artifacts.access.title;
              })
            : undefined
        }
      />
    );
  }
  const unavailable =
    resourceUrl.state === "hasError" ? (
      <span
        role="status"
        className="absolute inset-0 flex items-center justify-center px-3 text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.artifacts.access.title;
        })}
      </span>
    ) : null;
  return (
    <SitePreviewCard
      href={signals.url}
      testId={`markdown-artifact-preview-${signals.kind}`}
      openInNewTab
      title={title}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        event.preventDefault();
        openPreview(title, viewSignal);
      }}
    >
      {signals.kind === "html" ? (
        <SitePreviewContent
          signals={signals}
          title={title}
          unavailable={unavailable}
        />
      ) : (
        (unavailable ?? (
          <span className="absolute inset-0 flex items-center justify-center">
            <FilePreviewIcon
              filename={signals.filename}
              contentType={signals.contentType}
            />
          </span>
        ))
      )}
    </SitePreviewCard>
  );
}

function LinkedMediaLinkRenderer(
  props: { children?: ReactNode } & MarkdownAnchorProps,
) {
  const { children, ...rest } = props;
  const node = props.node;
  if (node) {
    const artifact = node.data?.linkedArtifact;
    if (artifact) {
      return (
        <SharedThreadArtifactLink
          {...rest}
          signals={artifact}
          label={markdownNodeText(node)}
        >
          {children}
        </SharedThreadArtifactLink>
      );
    }
  }
  return <PlainLink {...rest}>{children}</PlainLink>;
}

function LinkedMediaImageRenderer(props: MarkdownImageProps) {
  const { src, alt } = props;
  const artifact = props.node?.data?.linkedArtifact;
  if (artifact) {
    return artifact.kind === "image" ? (
      <LinkedArtifactImage
        signals={artifact}
        alt={alt ?? ""}
        insideLink={props.node?.data?.imageInsideLink}
      />
    ) : (
      <SharedThreadArtifactCard signals={artifact} label={alt ?? ""} />
    );
  }
  const site = props.node?.data?.hostedSite;
  if (site) {
    return <MarkdownSitePreview site={site} />;
  }
  const load = props.node?.data?.imageLoadSignals;
  if (typeof src === "string" && isSafeMediaUrl(src) && load) {
    return (
      <MediaImage
        src={src}
        url={src}
        alt={alt ?? ""}
        load={load}
        insideLink={props.node?.data?.imageInsideLink}
      />
    );
  }
  return null;
}

function containsBlockArtifact(node: Element): boolean {
  return node.children.some((child) => {
    if (child.type !== "element") {
      return false;
    }
    const card = child.data?.card;
    return (
      (child.tagName === "img" &&
        ((card?.kind === "artifact" && card.signals.kind !== "image") ||
          (child.data?.linkedArtifact !== undefined &&
            child.data.linkedArtifact.kind !== "image") ||
          child.data?.hostedSite !== undefined)) ||
      containsBlockArtifact(child)
    );
  });
}

function MediaParagraphRenderer({
  children,
  node,
  ...props
}: ComponentPropsWithoutRef<"p"> & MarkdownNodeProp) {
  // Document cards contain block elements, which cannot live inside a <p>.
  // The div leaves the renderer's `.wmde-markdown p` rhythm behind with the
  // paragraph, so it restates that 6px block spacing.
  if (node && containsBlockArtifact(node)) {
    return (
      <div {...props} data-slot="markdown-card" className="@container my-1.5">
        {children}
      </div>
    );
  }
  return <p {...props}>{children}</p>;
}

function MarkdownSpanRenderer(props: MarkdownSpanProps) {
  const math = props.node?.data?.math;
  if (math) {
    return <MathFormulaView formula={math} />;
  }
  const color = props.node?.data?.colorPreview;
  if (typeof color === "string") {
    return <MarkdownColorPreview color={color} />;
  }
  const { children, ...rest } = props;
  return <span {...omitMarkdownNodeProp(rest)}>{children}</span>;
}

const markdownDateTimeSchema = iso.datetime({ offset: true });

function MarkdownTimeRenderer({
  children,
  dateTime,
  ...rest
}: MarkdownTimeProps) {
  const dateTimeFormat = useGet(browserExactDateTimeFormat$);
  const timestamp = markdownDateTimeSchema.safeParse(dateTime);
  const content = timestamp.success
    ? dateTimeFormat.format(new Date(timestamp.data))
    : children;

  return (
    <time {...omitMarkdownNodeProp(rest)} dateTime={dateTime}>
      {content}
    </time>
  );
}

// `rehypeMermaid` turns mermaid fences into `<div data-mermaid-code>`; every
// other div renders as-is.
// The pipeline marks copy buttons and mermaid diagrams on the node's `data`,
// which only it can set — `rehype-raw` produces properties, never data — so a
// message quoting the marker markup renders as the plain div it is.
function MarkdownDivRenderer(props: MarkdownDivProps) {
  const { children, ...rest } = props;
  const data = props.node?.data;
  // A card slot enters the tree as a paragraph and leaves it as this div, so it
  // carries the block spacing the paragraph would have had — without it two
  // consecutive cards sit border-to-border.
  if (data?.mediaGallery) {
    return <ChatMediaGalleryView gallery={data.mediaGallery} />;
  }
  if (data?.workflowRecap) {
    return (
      <div
        data-slot="markdown-card"
        data-markdown-ui
        className="@container my-1.5"
      >
        <WorkflowRecapView {...data.workflowRecap} />
      </div>
    );
  }
  if (data?.card) {
    return (
      <div
        data-slot="markdown-card"
        data-markdown-ui
        className="@container my-1.5"
      >
        <MarkdownCardView card={data.card}>{children}</MarkdownCardView>
      </div>
    );
  }
  if (typeof data?.copyCode === "string") {
    return <CodeBlockCopyButton code={data.copyCode} />;
  }
  if (data?.mermaidSignals) {
    return <MermaidDiagramView signals={data.mermaidSignals} />;
  }
  if (data?.htmlPreviewSignals) {
    return <MarkdownHtmlPreview signals={data.htmlPreviewSignals} />;
  }
  if (data?.math) {
    return <MathFormulaView formula={data.math} />;
  }
  return <div {...omitMarkdownNodeProp(rest)}>{children}</div>;
}

function MarkdownPreRenderer(props: MarkdownPreProps) {
  const patchSignals = props.node?.data?.patchSignals;
  if (patchSignals) {
    return <PatchPreview signals={patchSignals} />;
  }
  return <MarkdownCodeBlock {...omitMarkdownNodeProp(props)} />;
}

const PLAIN_MARKDOWN_COMPONENTS = {
  table: MarkdownTable,
  pre: MarkdownPreRenderer,
  a: PlainLinkRenderer,
  img: PlainImageRenderer,
  span: MarkdownSpanRenderer,
  time: MarkdownTimeRenderer,
  div: MarkdownDivRenderer,
} as const;

const MEDIA_MARKDOWN_COMPONENTS = {
  table: MarkdownTable,
  pre: MarkdownPreRenderer,
  p: MediaParagraphRenderer,
  a: MediaLinkRenderer,
  img: MediaImageRenderer,
  video: MediaVideoRenderer,
  span: MarkdownSpanRenderer,
  time: MarkdownTimeRenderer,
  div: MarkdownDivRenderer,
} as const;

const MEDIA_HOVER_CARD_MARKDOWN_COMPONENTS = {
  ...MEDIA_MARKDOWN_COMPONENTS,
  a: MediaLinkWithHoverCard,
} as const;

const LINKED_MEDIA_MARKDOWN_COMPONENTS = {
  ...PLAIN_MARKDOWN_COMPONENTS,
  // A site card is a block, so its paragraph has to become a div here too.
  p: MediaParagraphRenderer,
  a: LinkedMediaLinkRenderer,
  img: LinkedMediaImageRenderer,
  video: MediaVideoRenderer,
} as const;

interface MarkdownTreeFrameProps {
  readonly className?: string;
  readonly mediaPreview?: boolean | "link";
  readonly artifactLinkHoverCard?: boolean;
  readonly tree: Root;
}

function MarkdownTreeFrame({
  className,
  mediaPreview = false,
  artifactLinkHoverCard = false,
  tree,
}: MarkdownTreeFrameProps) {
  return (
    <MarkdownFrame className={className}>
      {toJsxRuntime(tree, {
        Fragment,
        components:
          mediaPreview === "link"
            ? LINKED_MEDIA_MARKDOWN_COMPONENTS
            : mediaPreview
              ? artifactLinkHoverCard
                ? MEDIA_HOVER_CARD_MARKDOWN_COMPONENTS
                : MEDIA_MARKDOWN_COMPONENTS
              : PLAIN_MARKDOWN_COMPONENTS,
        ignoreInvalidStyle: true,
        jsx,
        jsxs,
        passKeys: true,
        passNode: true,
      })}
    </MarkdownFrame>
  );
}

/**
 * The chat transcript's entry point: renders the tree an event's signal parsed
 * ahead of time, so opening a thread re-renders without re-parsing.
 */
export function MarkdownEventBody({
  className,
  tree,
  mediaPreview,
  artifactLinkHoverCard = false,
}: {
  readonly className?: string;
  readonly tree: Root;
  readonly mediaPreview: boolean | "link";
  readonly artifactLinkHoverCard?: boolean;
}) {
  return (
    <MarkdownTreeFrame
      className={cn("text-[length:inherit]! leading-[inherit]!", className)}
      tree={tree}
      mediaPreview={mediaPreview}
      artifactLinkHoverCard={artifactLinkHoverCard}
    />
  );
}

/**
 * Parses on render. For one-off documents outside the chat transcript, where
 * there is no signal to hang the parsed tree off.
 */
export function Markdown({
  className,
  mediaPreview = false,
  source,
}: {
  readonly source: string;
  readonly className?: string;
  readonly mediaPreview?: boolean;
}) {
  const tree = parseMarkdownTree(source, {});
  return (
    <MarkdownTreeFrame
      className={className}
      mediaPreview={mediaPreview}
      tree={tree}
    />
  );
}

// The signal layer loads this module as the single rich-content boundary, so
// parsing and rendering arrive together instead of creating a second network
// waterfall after a rich tree has been prepared.
