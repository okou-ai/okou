import { messageArtifactKey } from "./attachment-url.ts";
import { useDesktopFileMenu } from "./desktop-menu.ts";
import type { TFunction } from "i18next";
import type { ReactNode } from "react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn } from "@okouai/ui";
import {
  useLastResolved,
  useLoadable,
  useSet,
  type Loadable,
} from "ccstate-react";
import { FileMusic, Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { ApiError } from "../../lib/api-error.ts";
import {
  hostedSiteRecoveryTarget,
  hostedSiteRecoveryReason,
} from "../../lib/hosted-site-access.ts";
import { hostedArtifactReferrerPolicy } from "../../lib/platform-host.ts";
import { artifactVideoFrameRef$ } from "../../signals/artifact-video-frame.ts";
import type { ArtifactRef } from "../../signals/chat-page/thread-panel.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { MarkdownPreviewTreeComputed } from "../../signals/markdown-preview-tree.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
import { ArtifactAccessCard } from "../components/artifact-access-card.tsx";
import {
  ArtifactMarkdownDocument,
  type ArtifactMarkdownSelection,
} from "../components/artifact-markdown-document.tsx";
import { JsonPreview } from "../components/json-preview.tsx";
import { HostedSiteAccessCard } from "../hosted-site-authorization/hosted-site-access-page.tsx";
import {
  ArtifactImageZoomControls,
  type ArtifactImageNavigationActions,
} from "./artifact-actions.tsx";
import { ArtifactImageNavigationRegion } from "./artifact-image-navigation-region.tsx";
import { AutoFocusedArtifactIframe } from "./auto-focused-artifact-iframe.tsx";
import { OfficeDocumentPreview } from "./office-document-preview.tsx";
import {
  isOfficeFilePreview,
  officeFilePreviewKind,
} from "./office-file-preview.ts";
import { PresentationArtifactViewport } from "./presentation-artifact-viewport.tsx";
import { ZoomableArtifactImageCanvas } from "./zoomable-image-canvas.tsx";

type Surface = "dialog" | "sidebar";

interface PreviewProps {
  surface: Surface;
  filename: string;
  fullscreen: boolean;
  url: string;
  artifactKind?: "hosted-site" | "presentation-html";
}

function Stage({
  surface,
  children,
  centered = false,
  flush = false,
  scrollable = true,
}: {
  surface: Surface;
  children: ReactNode;
  centered?: boolean;
  flush?: boolean;
  scrollable?: boolean;
}) {
  return (
    <div
      className={cn(
        "h-full min-h-0 bg-muted/30",
        flush ? "p-0" : "p-5",
        scrollable ? "overflow-auto" : "overflow-hidden",
      )}
      data-testid={`artifact-${surface}-stage`}
      data-slot={surface === "sidebar" ? "artifact-scroll-viewport" : undefined}
    >
      <div
        className={cn(
          "mx-auto flex w-full flex-col",
          flush ? "max-w-none" : "max-w-[900px]",
          scrollable ? "min-h-full" : "h-full min-h-0",
          centered && "items-center justify-center",
        )}
      >
        {children}
      </div>
    </div>
  );
}

function Card({
  surface,
  children,
  fill = false,
  flush = false,
}: {
  surface: Surface;
  children: ReactNode;
  fill?: boolean;
  flush?: boolean;
}) {
  return (
    <Stage surface={surface} scrollable={!fill} flush={flush}>
      <div
        className={cn(
          "flex w-full flex-1 flex-col overflow-hidden",
          fill ? "h-full min-h-0 bg-transparent" : "min-h-[420px]",
          !fill &&
            surface === "sidebar" &&
            "rounded-xl border border-border/70 bg-background shadow-sm",
        )}
        data-testid={surface === "dialog" ? "artifact-dialog-card" : undefined}
      >
        {children}
      </div>
    </Stage>
  );
}

function Spinner({
  surface,
  image,
}: {
  surface: Surface;
  image?: "loading" | "pending";
}) {
  const { t } = useTranslation();
  if (surface === "dialog" && !image) {
    return (
      <div className="flex flex-1 items-center justify-center p-6 text-muted-foreground">
        <Loader2 size={20} className="animate-spin" />
      </div>
    );
  }
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.artifacts.catalog.loading;
      })}
      className={
        surface === "dialog" && image === "pending"
          ? undefined
          : "flex h-full items-center justify-center text-muted-foreground"
      }
    >
      {surface === "dialog" ? (
        <Loader2 className="animate-spin" aria-hidden />
      ) : (
        <Loader2 size={20} className="animate-spin" />
      )}
    </div>
  );
}

function Unavailable({
  surface,
  message,
}: {
  surface: Surface;
  message: string;
}) {
  return (
    <div
      className={cn(
        "flex flex-col items-center justify-center gap-3 p-6 text-sm text-muted-foreground",
        surface === "sidebar" ? "h-full" : "flex-1",
      )}
    >
      <span>{message}</span>
    </div>
  );
}

function ResourceError({
  surface,
  kind,
  url,
  error,
}: {
  surface: Surface;
  kind: ArtifactRef["kind"];
  url: string;
  error: unknown;
}) {
  const { t } = useTranslation();
  const target = kind === "html" ? hostedSiteRecoveryTarget(url) : null;
  if (target) {
    return (
      <HostedSiteAccessCard
        target={target}
        reason={hostedSiteRecoveryReason(error)}
      />
    );
  }
  if (error instanceof ApiError && [401, 403, 404].includes(error.status)) {
    const card = <ArtifactAccessCard />;
    return surface === "sidebar" ? (
      card
    ) : (
      <div className="h-full overflow-y-auto">{card}</div>
    );
  }
  const status = (
    <p role="status" className="text-sm text-muted-foreground">
      {t(($) => {
        return $.artifacts.preview.genericUnavailable;
      })}
    </p>
  );
  return surface === "sidebar" ? (
    status
  ) : (
    <Stage surface={surface} centered>
      {status}
    </Stage>
  );
}

/** Null keeps source visible when CSV cannot form a faithful, bounded table. */
function parseCsvPreviewRows(text: string): string[][] | null {
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = "";
  let quoted = false;
  let closedQuote = false;
  const finishCell = () => {
    row.push(cell);
    cell = "";
    closedQuote = false;
  };
  const finishRow = () => {
    finishCell();
    rows.push(row);
    row = [];
  };
  for (let index = 0; index < text.length; index++) {
    const character = text.charAt(index);
    if (quoted) {
      if (character === '"') {
        if (text.charAt(index + 1) === '"') {
          cell += '"';
          index++;
        } else {
          quoted = false;
          closedQuote = true;
        }
      } else {
        cell += character;
      }
    } else if (character === ",") {
      finishCell();
    } else if (character === "\r" || character === "\n") {
      finishRow();
      if (character === "\r" && text.charAt(index + 1) === "\n") {
        index++;
      }
    } else if (closedQuote) {
      return null;
    } else if (character === '"') {
      if (cell !== "") {
        return null;
      }
      quoted = true;
    } else {
      cell += character;
    }
  }
  if (quoted) {
    return null;
  }
  if (cell !== "" || closedQuote || row.length > 0) {
    finishRow();
  }
  const [header] = rows;
  if (
    header &&
    (rows.length * header.length > 10_000 ||
      rows.some((record) => {
        return record.length !== header.length;
      }))
  ) {
    return null;
  }
  return rows;
}

/** CSV may repeat header labels, cell values and entire records. */
function keyedCsvItems<T>(items: readonly T[], identity: (item: T) => string) {
  const occurrences = new Map<string, number>();
  return items.map((value) => {
    const content = identity(value);
    const occurrence = occurrences.get(content) ?? 0;
    occurrences.set(content, occurrence + 1);
    return { key: JSON.stringify([content, occurrence]), value };
  });
}

function CsvPreviewTable({ rows }: { rows: string[][] }) {
  const [header, ...body] = rows;
  const columns = keyedCsvItems(header, (value) => {
    return value;
  });
  const records = keyedCsvItems(body, (value) => {
    return JSON.stringify(value);
  });

  return (
    <div className="overflow-auto rounded-lg border border-foreground/10">
      <table className="min-w-full divide-y divide-foreground/10 text-sm">
        <thead className="bg-muted/40">
          <tr>
            {columns.map((column) => {
              return (
                <th
                  key={column.key}
                  className="whitespace-pre-wrap px-3 py-2 text-left font-medium text-foreground"
                >
                  {column.value}
                </th>
              );
            })}
          </tr>
        </thead>
        <tbody className="divide-y divide-foreground/10 bg-background">
          {records.map((record) => {
            return (
              <tr key={record.key}>
                {keyedCsvItems(record.value, (value) => {
                  return value;
                }).map((cell) => {
                  return (
                    <td
                      key={cell.key}
                      className="whitespace-pre-wrap px-3 py-2 text-foreground"
                    >
                      {cell.value}
                    </td>
                  );
                })}
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

type ReadingKind = "markdown" | "json" | "csv" | "text";

function unavailableMessage(t: TFunction<"common">, kind: ReadingKind) {
  const label =
    kind === "markdown"
      ? t(($) => {
          return $.artifacts.kinds.markdown;
        })
      : kind === "json"
        ? t(($) => {
            return $.artifacts.kinds.json;
          })
        : kind === "csv"
          ? t(($) => {
              return $.artifacts.kinds.csv;
            })
          : t(($) => {
              return $.artifacts.kinds.text;
            });
  return t(
    ($) => {
      return $.artifacts.preview.unavailable;
    },
    { kind: label },
  );
}

function ReadingCard<T>({
  surface,
  kind,
  content,
  children,
}: {
  surface: Surface;
  kind: ReadingKind;
  content: Loadable<T>;
  children: (data: Awaited<T>) => ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <Card
      surface={surface}
      fill={content.state === "hasData" && kind === "json"}
    >
      {content.state === "loading" ? (
        <Spinner surface={surface} />
      ) : content.state === "hasError" ? (
        <Unavailable surface={surface} message={unavailableMessage(t, kind)} />
      ) : (
        children(content.data)
      )}
    </Card>
  );
}

function MarkdownBody({
  surface,
  tree$,
  selection,
}: {
  surface: Surface;
  tree$: MarkdownPreviewTreeComputed;
  selection?: ArtifactMarkdownSelection;
}) {
  const tree = useLoadable(tree$);
  return (
    <ReadingCard surface={surface} kind="markdown" content={tree}>
      {(data) => {
        return <ArtifactMarkdownDocument tree={data} selection={selection} />;
      }}
    </ReadingCard>
  );
}

function TextBody({
  surface,
  kind,
  text$,
}: {
  surface: Surface;
  kind: "json" | "csv" | "text";
  text$: TextPreviewComputed;
}) {
  const { t } = useTranslation();
  const content = useLoadable(text$);
  const dialog = surface === "dialog";
  function renderText(text: string) {
    const rows = kind === "csv" ? parseCsvPreviewRows(text) : null;
    if (rows === null) {
      return (
        <pre
          className="m-0 h-full overflow-auto whitespace-pre-wrap break-words p-6 text-sm text-foreground"
          data-testid={
            !dialog && kind !== "csv"
              ? `artifact-sidebar-body-${kind}`
              : undefined
          }
        >
          {dialog && text.length > 16_000
            ? `${text.slice(0, 16_000)}\n\n…`
            : text}
        </pre>
      );
    }
    if (rows.length === 0 && !dialog) {
      return (
        <Unavailable
          surface={surface}
          message={t(($) => {
            return $.artifacts.preview.emptyCsv;
          })}
        />
      );
    }
    return (
      <div className="h-full overflow-auto p-5">
        {rows.length > 0 ? (
          <CsvPreviewTable rows={rows} />
        ) : (
          <div className="text-sm text-muted-foreground">
            {unavailableMessage(t, "csv")}
          </div>
        )}
      </div>
    );
  }
  return (
    <ReadingCard surface={surface} kind={kind} content={content}>
      {(data) => {
        return kind === "json" ? (
          <JsonPreview preview={data} />
        ) : (
          renderText(data.text)
        );
      }}
    </ReadingCard>
  );
}

interface ImageProps {
  threadId?: string;
  shareAvailable?: boolean;
  imageCanvasSignals: ZoomableImageCanvasSignals;
  imageNavigation?: ArtifactImageNavigationActions;
}

function ImageBody({
  threadId,
  shareAvailable,
  surface,
  filename,
  imageCanvasSignals,
  imageNavigation,
  fullscreen,
  url,
  src,
  recovery,
}: PreviewProps & ImageProps & { src: string | null; recovery: ReactNode }) {
  const menu = useDesktopFileMenu();
  const dialog = surface === "dialog";
  const prefix = `artifact-${surface}`;
  return (
    <Card surface={surface} fill flush>
      <ArtifactImageNavigationRegion
        signals={imageCanvasSignals}
        filename={filename}
        navigation={imageNavigation}
        testIdPrefix={prefix}
      >
        {recovery ??
          (src === null ? (
            <Spinner surface={surface} image="loading" />
          ) : (
            <ZoomableArtifactImageCanvas
              onContextMenu={(event) => {
                if (event.target instanceof HTMLImageElement) {
                  menu(event, {
                    url,
                    filename,
                    image: true,
                    threadId,
                    shareAvailable,
                  });
                }
              }}
              key={dialog ? src : url}
              src={src}
              alt={filename}
              signals={imageCanvasSignals}
              expanded={fullscreen}
              imageTestId={
                dialog
                  ? "attachment-lightbox-image"
                  : "artifact-sidebar-body-image"
              }
              contentClassName="p-6"
              imageClassName={dialog ? "rounded-lg shadow-sm" : undefined}
              canvasTestId={dialog ? "artifact-dialog-image-stage" : undefined}
              maxUpscale={dialog ? undefined : 2}
              pendingContent={<Spinner surface={surface} image="pending" />}
            >
              {(controls) => {
                return (
                  <ArtifactImageZoomControls
                    controls={controls}
                    showTooltip={dialog ? false : undefined}
                    placement={
                      dialog ? (fullscreen ? "bottom" : "top") : undefined
                    }
                    testIdPrefix={prefix}
                  />
                );
              }}
            </ZoomableArtifactImageCanvas>
          ))}
      </ArtifactImageNavigationRegion>
    </Card>
  );
}

function VideoBody({
  url,
  surface,
  filename,
  src,
}: {
  url: string;
  surface: Surface;
  filename: string;
  src: string | null;
}) {
  const { t } = useTranslation();
  const frameRef = useSet(artifactVideoFrameRef$);
  const dialog = surface === "dialog";
  // Dialog fills the screen. The sidebar sizes to the video's decoded aspect ratio.
  return (
    <Stage surface={surface} flush scrollable={false}>
      <div
        className={
          dialog
            ? "h-full min-h-0 w-full overflow-hidden bg-overlay"
            : "flex min-h-0 flex-1 items-center justify-center p-5 [container-type:size]"
        }
        data-testid={`artifact-${surface}-video-stage`}
      >
        {src !== null && (
          <video
            key={url}
            data-video-key={dialog ? undefined : messageArtifactKey(url)}
            ref={dialog ? undefined : frameRef}
            src={src}
            controls
            autoPlay={dialog || undefined}
            playsInline
            preload={dialog ? "metadata" : undefined}
            className={
              dialog
                ? "block h-full w-full bg-overlay object-contain"
                : "block aspect-[var(--artifact-video-aspect-ratio,16/9)] h-auto w-[min(100cqw,calc(100cqh*var(--artifact-video-aspect-ratio,16/9)))] rounded-xl border border-border/70 bg-overlay object-contain shadow-sm"
            }
            aria-label={t(
              ($) => {
                return $.artifacts.preview.videoLabel;
              },
              { filename },
            )}
            data-testid={dialog ? undefined : "artifact-sidebar-body-video"}
          />
        )}
      </div>
    </Stage>
  );
}

function AudioBody({
  surface,
  filename,
  src,
}: {
  surface: Surface;
  filename: string;
  src: string | null;
}) {
  const { t } = useTranslation();
  const dialog = surface === "dialog";
  return (
    <Stage surface={surface} centered>
      <div
        className={cn(
          "flex w-full max-w-[520px] flex-col items-center gap-4 p-6",
          !dialog &&
            "rounded-xl border border-border/70 bg-background shadow-sm",
        )}
      >
        {dialog && (
          <span className="flex h-14 w-14 items-center justify-center rounded-2xl border border-border/70 bg-muted/50 text-muted-foreground">
            <FileMusic size={28} />
          </span>
        )}
        <p
          className={cn(
            "text-sm text-muted-foreground",
            dialog && "max-w-full truncate",
          )}
        >
          {filename}
        </p>
        {src !== null && (
          <audio
            src={src}
            controls
            autoPlay={dialog || undefined}
            preload="metadata"
            className="w-full"
            aria-label={t(
              ($) => {
                return $.artifacts.preview.audioLabel;
              },
              { filename },
            )}
            data-testid={
              dialog ? "artifact-dialog-audio" : "artifact-sidebar-body-audio"
            }
          />
        )}
      </div>
    </Stage>
  );
}

function HtmlBody({
  surface,
  filename,
  fullscreen,
  url,
  artifactKind,
  src,
  focusOnMount,
}: PreviewProps & { src: string | null; focusOnMount: boolean }) {
  const { t } = useTranslation();
  const dialog = surface === "dialog";
  if (src === null) {
    const spinner = <Spinner surface={surface} />;
    return dialog ? (
      <div
        className="flex h-full w-full items-center justify-center bg-background"
        data-testid="artifact-dialog-site-frame"
      >
        {spinner}
      </div>
    ) : (
      spinner
    );
  }
  const presentation = artifactKind === "presentation-html";
  const frame = (
    <AutoFocusedArtifactIframe
      focusKey={`${dialog ? url : src}:${fullscreen ? "fullscreen" : surface}`}
      focusOnMount={focusOnMount && !presentation}
      src={src}
      title={t(
        ($) => {
          return $.artifacts.preview.dialogLabel;
        },
        { filename },
      )}
      sandbox="allow-same-origin allow-scripts"
      referrerPolicy={dialog ? hostedArtifactReferrerPolicy(src) : undefined}
      tabIndex={presentation ? -1 : undefined}
      scrolling={dialog ? "yes" : undefined}
      className={cn("h-full w-full border-0 bg-background", dialog && "block")}
      data-testid={`artifact-${surface}-body-html`}
    />
  );
  return (
    <div
      className={cn("h-full w-full", dialog && "bg-background")}
      data-testid={dialog ? "artifact-dialog-site-frame" : undefined}
    >
      {presentation ? (
        <PresentationArtifactViewport>{frame}</PresentationArtifactViewport>
      ) : (
        frame
      )}
    </div>
  );
}

function DocumentFrame({
  surface,
  flush,
  children,
  pdf = false,
}: {
  surface: Surface;
  flush: boolean;
  children: ReactNode;
  pdf?: boolean;
}) {
  const dialog = surface === "dialog";
  return (
    <Stage surface={surface} flush={dialog && flush} scrollable={false}>
      <div
        className={cn(
          "flex h-full min-h-0 w-full flex-1 overflow-hidden",
          (!dialog || !pdf) && "bg-background",
          (!dialog || (!pdf && !flush)) &&
            "rounded-xl border border-border/70 shadow-sm",
        )}
        data-testid={
          dialog && pdf ? "artifact-dialog-document-frame" : undefined
        }
      >
        {children}
      </div>
    </Stage>
  );
}

function PdfBody({
  surface,
  fullscreen,
  filename,
  src,
}: {
  surface: Surface;
  fullscreen: boolean;
  filename: string;
  src: string | null;
}) {
  const { t } = useTranslation();
  const dialog = surface === "dialog";
  if (!dialog && src === null) {
    return <Spinner surface={surface} />;
  }
  // Remount on URL changes so iframe navigation doesn't add a second Back step.
  // Hide Chromium's side rail, keeping explicit open parameters in the dialog.
  return (
    <DocumentFrame surface={surface} flush={fullscreen} pdf>
      {src === null ? (
        <Spinner surface={surface} />
      ) : (
        <iframe
          key={src}
          src={dialog && src.includes("#") ? src : `${src}#navpanes=0`}
          title={t(
            ($) => {
              return $.artifacts.preview.dialogLabel;
            },
            { filename },
          )}
          scrolling={dialog ? "yes" : undefined}
          className={cn(
            "h-full min-h-0 w-full border-0 bg-background",
            dialog && "block",
          )}
          data-testid={dialog ? undefined : "artifact-sidebar-body-pdf"}
        />
      )}
    </DocumentFrame>
  );
}

function OfficeBody({
  surface,
  filename,
  url,
  fullscreen,
  src,
  shareUrl,
}: PreviewProps & { src: string | null; shareUrl: string | null | undefined }) {
  const features = useLastResolved(featureSwitches$);
  const fullBleedPresentation =
    officeFilePreviewKind(filename) === "presentation" &&
    features?.[FeatureSwitchKey.FullBleedPresentationPreview] === true;
  return (
    <DocumentFrame
      surface={surface}
      flush={fullscreen || fullBleedPresentation}
    >
      <OfficeDocumentPreview
        resourceUrl={shareUrl === undefined ? null : (shareUrl ?? src)}
        filename={filename}
        focusKey={`${url}:${surface === "sidebar" && fullscreen ? "fullscreen" : surface}`}
        focusOnMount={surface === "sidebar" && fullscreen}
        testId={`artifact-${surface}-body-office`}
      />
    </DocumentFrame>
  );
}

type Resource =
  | {
      surface: "dialog";
      resourceUrl$: ArtifactRef["resourceUrl$"];
      shareUrl$: ArtifactRef["shareUrl$"];
      focusHtmlOnMount: boolean;
    }
  | { surface: "sidebar"; shareUrl: string | null | undefined };

// These readers exist only while the corresponding dialog media is mounted.
// A refresh keeps the last URL, but an access error unmounts the reader.
function DialogMedia({
  resourceUrl$,
  children,
}: {
  resourceUrl$: ArtifactRef["resourceUrl$"];
  children: (src: string | null) => ReactNode;
}) {
  return children(useLastResolved(resourceUrl$) ?? null);
}

function DialogOffice({
  shareUrl$,
  ...props
}: PreviewProps & { shareUrl$: ArtifactRef["shareUrl$"]; src: string | null }) {
  const shareUrl = useLastResolved(shareUrl$);
  return <OfficeBody {...props} shareUrl={shareUrl} />;
}

type ContentProps = PreviewProps &
  ImageProps &
  Resource & {
    kind: ArtifactRef["kind"];
    resource: Loadable<string | null>;
    markdownTree$?: MarkdownPreviewTreeComputed;
    markdownSelection?: ArtifactMarkdownSelection;
    text$?: TextPreviewComputed;
    unsupported: ReactNode;
  };

export function ArtifactPreviewContent(props: ContentProps) {
  const {
    surface,
    kind,
    resource,
    url,
    filename,
    fullscreen,
    markdownTree$,
    text$,
  } = props;
  const { t } = useTranslation();
  const recovery =
    resource.state === "hasError" ? (
      <ResourceError
        surface={surface}
        kind={kind}
        url={url}
        error={resource.error}
      />
    ) : null;
  const src = resource.state === "hasData" ? resource.data : null;
  // The image region owns keyboard navigation even during loading and access errors.
  if (kind === "image") {
    return <ImageBody {...props} src={src} recovery={recovery} />;
  }
  if (recovery) {
    return recovery;
  }
  if (
    kind === "markdown" ||
    kind === "text" ||
    kind === "json" ||
    kind === "csv"
  ) {
    if (kind === "markdown" && markdownTree$) {
      return (
        <MarkdownBody
          surface={surface}
          tree$={markdownTree$}
          selection={props.markdownSelection}
        />
      );
    }
    if (kind !== "markdown" && text$) {
      return (
        <TextBody
          key={surface === "sidebar" && kind === "csv" ? "csv" : "text"}
          kind={kind}
          surface={surface}
          text$={text$}
        />
      );
    }
    return (
      <Unavailable
        surface={surface}
        message={t(($) => {
          return $.artifacts.preview.genericUnavailable;
        })}
      />
    );
  }
  if (kind === "file" && !isOfficeFilePreview(filename)) {
    return (
      <Stage surface={surface} centered>
        {props.unsupported}
      </Stage>
    );
  }
  function renderMedia(mediaUrl: string | null) {
    if (kind === "audio") {
      return <AudioBody surface={surface} filename={filename} src={mediaUrl} />;
    }
    if (kind === "video") {
      return (
        <VideoBody
          surface={surface}
          filename={filename}
          src={mediaUrl}
          url={url}
        />
      );
    }
    if (kind === "html") {
      return (
        <HtmlBody
          {...props}
          src={mediaUrl}
          focusOnMount={
            props.surface === "dialog" ? props.focusHtmlOnMount : fullscreen
          }
        />
      );
    }
    if (kind === "pdf") {
      return (
        <PdfBody
          surface={surface}
          fullscreen={fullscreen}
          filename={filename}
          src={mediaUrl}
        />
      );
    }
    return props.surface === "dialog" ? (
      <DialogOffice {...props} src={mediaUrl} />
    ) : (
      <OfficeBody {...props} src={mediaUrl} />
    );
  }
  return props.surface === "sidebar" ? (
    renderMedia(src)
  ) : (
    <DialogMedia key={kind} resourceUrl$={props.resourceUrl$}>
      {renderMedia}
    </DialogMedia>
  );
}
