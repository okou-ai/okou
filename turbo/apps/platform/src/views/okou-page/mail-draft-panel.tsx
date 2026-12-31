import { panelRouter } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { MailConfirmation } from "./mail-confirmation.tsx";
import { GmailBounceAccessCard } from "./gmail-bounce-access.tsx";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { MailDraftRetry } from "./mail-draft-retry.tsx";
import { GmailSendReview } from "./gmail-send-review.tsx";
import { useGoogleRemediation } from "./google-approval.tsx";
import {
  ChevronDown,
  CircleAlert,
  CircleCheck,
  Clock,
  ExternalLink,
  Info,
  Loader2,
  Paperclip,
  Pencil,
  Play,
  RotateCcw,
  Send,
  Trash,
} from "lucide-react";
import type {
  MailAttachment,
  MailBounce,
  MailDraft,
  MailInlineImage,
  ReviewedAttachmentFile,
} from "@okouai/api-contracts/contracts/mail";
import { GMAIL_DRAFT_UNVERIFIED_CODE } from "@okouai/api-contracts/validators/mail";
import {
  Panel,
  PanelHeader,
  PanelTitle,
  PanelBody,
  PanelFooter,
  Button,
  Skeleton,
  buttonVariants,
  cn,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLoadable,
  useSet,
  type Loadable,
  type LoadableState,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { CSSProperties, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { gmailAttachmentMessageId } from "../../signals/chat-page/gmail-preview-attachments.ts";
import { everyRecipientBounced } from "../../signals/chat-page/gmail-bounce-access.ts";
import {
  canRetryMailRead,
  deleteStandaloneMailDraft$,
  isGmailTrashBlock,
  isMailDraftReady,
  type GmailTrashBlock,
  type MailDraftSignals,
  type MailInlineImagePreview,
} from "../../signals/chat-page/mail-draft.ts";
import { classifyChatAttachment } from "../../signals/chat-page/parse-body-blocks.ts";
import { useOpenAttachmentPreview } from "./attachment-link.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  isTextPreviewKind,
  type TextPreviewComputed,
} from "../../signals/text-preview.ts";
import { FileAttachmentChip } from "./attachment-chips.tsx";
import { MailDraftStatusBadge } from "./mail-draft-card.tsx";
import { useMailReconnect } from "./use-mail-reconnect.ts";

export function mailSendClass(google: boolean) {
  return google ? "min-w-28" : undefined;
}

type DeleteMailDraftCommand = typeof deleteStandaloneMailDraft$;

interface MailDraftPanelProps {
  readonly unavailableMessage?: ReactNode;
  readonly signals: MailDraftSignals;
  readonly onClose?: () => void;
  readonly deleteDraft$?: DeleteMailDraftCommand;
  readonly showCloseButton?: boolean;
}

function MailDraftHeader({ close }: { readonly close: () => void }) {
  const { t } = useTranslation();
  return (
    <ThreadPanelHeader
      title={t(($) => {
        return $.chat.mail.email;
      })}
      closeLabel={t(($) => {
        return $.chat.mail.closeDetails;
      })}
      onClose={close}
    />
  );
}

function MailDraftSidebarSkeleton({
  close,
  showCloseButton,
}: {
  readonly close: (() => void) | undefined;
  readonly showCloseButton: boolean;
}) {
  const { t } = useTranslation();

  return (
    <Panel
      render={close ? undefined : <section />}
      aria-busy="true"
      aria-label={t(($) => {
        return $.chat.mail.loadingDetails;
      })}
    >
      {showCloseButton && close && <MailDraftHeader close={close} />}
      <PanelBody scrollable={false} className="px-5 py-5">
        <div className="border-b border-border/60 pb-5">
          <div className="flex min-w-0 items-center gap-2">
            <Skeleton className="h-6 w-52 max-w-full rounded" />
            <Skeleton className="relative top-0.5 h-5 w-12 shrink-0 rounded-full" />
          </div>
          <div className="mt-4 flex items-center gap-3">
            <Skeleton className="size-9 shrink-0 rounded-full" />
            <div className="min-w-0 flex-1 space-y-2">
              <Skeleton className="h-4 w-44 max-w-full rounded" />
              <Skeleton className="h-3 w-64 max-w-full rounded" />
            </div>
          </div>
        </div>
        <div className="space-y-2 py-5">
          <Skeleton className="h-4 w-full rounded" />
          <Skeleton className="h-4 w-5/6 rounded" />
          <Skeleton className="h-4 w-2/3 rounded" />
        </div>
      </PanelBody>
      <PanelFooter className="flex items-center justify-between gap-2 border-t border-border/60 px-4 py-3">
        <Skeleton className="h-8 w-20 rounded-md" />
        <Skeleton className="h-8 w-24 rounded-md" />
      </PanelFooter>
    </Panel>
  );
}

function UnavailableMailDraftSidebar({
  action,
  close,
  message,
  showCloseButton,
}: {
  readonly action?: ReactNode;
  readonly close: (() => void) | undefined;
  readonly message: ReactNode;
  readonly showCloseButton: boolean;
}) {
  const { t } = useTranslation();

  return (
    <Panel
      render={close ? undefined : <section />}
      aria-label={t(($) => {
        return $.chat.mail.details;
      })}
    >
      {showCloseButton &&
        (close ? (
          <MailDraftHeader close={close} />
        ) : (
          <PanelHeader>
            <PanelTitle className="flex-1">
              {t(($) => {
                return $.chat.mail.email;
              })}
            </PanelTitle>
          </PanelHeader>
        ))}
      <PanelBody contentClassName="flex items-center justify-center px-6 text-center">
        <div className="grid max-w-sm justify-items-center gap-4">
          {typeof message === "string" ? (
            <p className="text-sm text-muted-foreground">{message}</p>
          ) : (
            message
          )}
          {action}
        </div>
      </PanelBody>
    </Panel>
  );
}

function MailReconnectButton({ draft }: { readonly draft: MailDraft }) {
  const { t } = useTranslation();
  const { reconnect, reconnectDisabled, reconnecting } =
    useMailReconnect(draft);
  return (
    <Button
      type="button"
      size="sm"
      disabled={reconnectDisabled}
      onClick={reconnect}
    >
      {reconnecting ? <Loader2 size={15} className="animate-spin" /> : null}
      {reconnecting
        ? t(($) => {
            return $.chat.mail.reconnecting;
          })
        : t(
            ($) => {
              return $.chat.mail.reconnectProvider;
            },
            { provider: draft.provider === "gmail" ? "Gmail" : "Outlook" },
          )}
    </Button>
  );
}

function MailMessageHeader({ draft }: { readonly draft: MailDraft }) {
  const { t } = useTranslation();
  const active = draft.status === "draft";
  const bounced = Boolean(draft.bounces?.length);
  const status = bounced ? "bounced" : draft.status;
  const senderName = draft.fromName?.trim() || null;
  const senderInitial = (senderName ?? draft.from).slice(0, 1).toUpperCase();
  return (
    <header className="border-b border-border/60 pb-5 mac-window:select-text">
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <h1 className="break-words text-xl font-semibold leading-7 tracking-[-0.015em] text-foreground">
          {draft.subject ||
            t(($) => {
              return $.chat.mail.noSubject;
            })}
        </h1>
        {/* The same badge as the chat card and batch rows, plus an icon. */}
        <MailDraftStatusBadge
          status={status}
          className="relative top-0.5"
          icon={
            bounced ? (
              <CircleAlert aria-hidden="true" className="shrink-0" />
            ) : draft.status === "sending" ? (
              <Loader2
                aria-hidden="true"
                className="shrink-0 motion-safe:animate-spin"
              />
            ) : draft.status === "queued" ? (
              <Clock aria-hidden="true" className="shrink-0" />
            ) : active ? (
              <Pencil aria-hidden="true" className="shrink-0" />
            ) : (
              <CircleCheck aria-hidden="true" className="shrink-0" />
            )
          }
        >
          {status === "deleted"
            ? t(($) => {
                return $.chat.mail.status.deleted;
              })
            : status === "draft"
              ? t(($) => {
                  return $.chat.mail.status.draft;
                })
              : t(($) => {
                  return $.chat.mail.status[status];
                })}
        </MailDraftStatusBadge>
      </div>
      <div className="mt-4 flex min-w-0 items-center gap-3">
        <div className="flex size-9 shrink-0 items-center justify-center rounded-full bg-foreground/[0.07] text-sm font-semibold text-foreground/75">
          {senderInitial}
        </div>
        <div className="min-w-0 flex-1">
          <div className="flex min-w-0 flex-wrap items-baseline gap-x-1.5 gap-y-0.5">
            {senderName ? (
              <span className="truncate text-sm font-semibold text-foreground">
                {senderName}
              </span>
            ) : null}
            <span
              className={
                senderName
                  ? "truncate text-xs text-muted-foreground"
                  : "truncate text-sm font-semibold text-foreground"
              }
            >
              {draft.from}
            </span>
          </div>
          <div className="mt-0.5 min-w-0 break-words text-xs leading-5 text-muted-foreground">
            <span>
              {t(
                ($) => {
                  return $.chat.mail.recipientsLine;
                },
                {
                  recipients: draft.to.join(", ") || "—",
                },
              )}
            </span>
            {draft.cc.length > 0 ? (
              <>
                <span aria-hidden="true"> · </span>
                <span>
                  {t(($) => {
                    return $.chat.mail.cc;
                  })}{" "}
                  {draft.cc.join(", ")}
                </span>
              </>
            ) : null}
            {draft.bcc.length > 0 ? (
              <>
                <span aria-hidden="true"> · </span>
                <span>
                  {t(($) => {
                    return $.chat.mail.bcc;
                  })}{" "}
                  {draft.bcc.join(", ")}
                </span>
              </>
            ) : null}
          </div>
        </div>
      </div>
      {/* Lined up with the recipients, past the sender's avatar. */}
      <MailBounceNotice draft={draft} className="mt-1 pl-12" />
    </header>
  );
}

/** Bounce lines shown in full; a longer list folds behind a toggle. */
const BOUNCE_LINES_SHOWN = 3;

const BOUNCE_ICON_CLASS_NAME =
  "mt-[3px] size-3.5 shrink-0 text-destructive dark:text-red-300";

function MailBounceLine({ bounce }: { readonly bounce: MailBounce }) {
  const { t } = useTranslation();
  return (
    <li className="flex min-w-0 items-start gap-1.5 text-foreground">
      <CircleAlert aria-hidden="true" className={BOUNCE_ICON_CLASS_NAME} />
      <span className="min-w-0 break-words">
        {bounce.recipient}
        {" · "}
        {t(($) => {
          return $.chat.mail.bounceReason[bounce.reason];
        })}
      </span>
    </li>
  );
}

function MailBounceLines({
  bounces,
}: {
  readonly bounces: readonly MailBounce[];
}) {
  return (
    <ul className="grid gap-0.5">
      {bounces.map((bounce) => {
        return (
          <MailBounceLine
            key={`${bounce.recipient}-${bounce.reason}`}
            bounce={bounce}
          />
        );
      })}
    </ul>
  );
}

/** One line for an email every recipient of which bounced. */
function MailBounceSummary({
  bounces,
  first,
}: {
  readonly bounces: readonly MailBounce[];
  readonly first: MailBounce;
}) {
  const { t } = useTranslation();
  const { reason } = first;
  const sameReason = bounces.every((bounce) => {
    return bounce.reason === reason;
  });
  return (
    <p className="flex min-w-0 items-start gap-1.5 text-foreground">
      <CircleAlert aria-hidden="true" className={BOUNCE_ICON_CLASS_NAME} />
      <span className="min-w-0 break-words">
        {t(
          ($) => {
            return $.chat.mail.bounceAll;
          },
          { count: bounces.length },
        )}
        {sameReason ? (
          <>
            {" · "}
            {t(($) => {
              return $.chat.mail.bounceReason[reason];
            })}
          </>
        ) : null}
      </span>
    </p>
  );
}

/**
 * Names each recipient a delivery status notification reported as failed,
 * with the reason, so a multi-recipient email shows which address bounced.
 * Past three, the first lines (or, when every recipient bounced, one summary
 * line) stay and the rest fold behind a native disclosure.
 */
export function MailBounceNotice({
  draft,
  className,
}: {
  readonly draft: MailDraft;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  const bounces = draft.bounces;
  const first = bounces?.[0];
  if (!bounces || !first) {
    return null;
  }
  if (bounces.length <= BOUNCE_LINES_SHOWN) {
    return (
      <div className={cn("text-xs leading-5", className)}>
        <MailBounceLines bounces={bounces} />
      </div>
    );
  }
  const everyone = everyRecipientBounced(draft);
  const lead = everyone ? [] : bounces.slice(0, BOUNCE_LINES_SHOWN - 1);
  const folded = bounces.slice(lead.length);
  return (
    <div className={cn("grid gap-0.5 text-xs leading-5", className)}>
      {everyone ? (
        <MailBounceSummary bounces={bounces} first={first} />
      ) : (
        <MailBounceLines bounces={lead} />
      )}
      {/* The toggle follows the lines it opens, so it ends the list either way. */}
      <details className="group flex flex-col gap-0.5">
        <summary className="order-last flex w-fit cursor-default list-none items-center gap-1 rounded-sm pl-5 text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring [&::-webkit-details-marker]:hidden">
          <span className="group-open:hidden">
            {everyone
              ? t(($) => {
                  return $.chat.mail.bounceShowAddresses;
                })
              : t(
                  ($) => {
                    return $.chat.mail.bounceMore;
                  },
                  { count: folded.length },
                )}
          </span>
          <span className="hidden group-open:inline">
            {t(($) => {
              return $.chat.mail.bounceShowLess;
            })}
          </span>
          <ChevronDown
            aria-hidden="true"
            className="size-3.5 motion-safe:transition-transform group-open:rotate-180"
          />
        </summary>
        <MailBounceLines bounces={folded} />
      </details>
    </div>
  );
}

function AttachmentSummary({
  attachment,
}: {
  readonly attachment: MailAttachment;
}) {
  return (
    <div className="inline-flex h-7 max-w-[240px] items-center gap-1.5 rounded-md border border-foreground/15 bg-background/80 px-1.5">
      <Paperclip size={14} className="shrink-0" />
      <span className="min-w-0 truncate text-xs font-medium">
        {attachment.filename}
      </span>
    </div>
  );
}

function MailAttachmentPreview({
  attachment,
  text$,
  url,
}: {
  readonly attachment: MailAttachment;
  readonly text$?: TextPreviewComputed;
  readonly url: string | null | undefined;
}) {
  if (!url) {
    return <AttachmentSummary attachment={attachment} />;
  }
  const kind = classifyChatAttachment({
    filename: attachment.filename,
    contentType: attachment.contentType,
    url,
  });
  if (kind === "image" || kind === "video") {
    return (
      <MailMediaAttachmentPreview
        filename={attachment.filename}
        kind={kind}
        url={url}
      />
    );
  }
  // HTML mail attachments follow the generic file action and never open as a site.
  if (kind === "html" || kind === "file") {
    return (
      <FileAttachmentChip
        kind="file"
        contentType={attachment.contentType}
        filename={attachment.filename}
        url={url}
      />
    );
  }
  return (
    <FileAttachmentChip
      kind={kind}
      contentType={attachment.contentType}
      filename={attachment.filename}
      url={url}
      shareAvailable={false}
      splitViewAvailable={false}
      text$={isTextPreviewKind(kind) ? text$ : undefined}
    />
  );
}

function MailMediaAttachmentPreview({
  filename,
  kind,
  url,
}: {
  readonly filename: string;
  readonly kind: "image" | "video";
  readonly url: string;
}) {
  const { t } = useTranslation();
  const openPreview = useOpenAttachmentPreview();
  const onPreview = () => {
    const media = {
      url,
      filename,
      shareAvailable: false,
      splitViewAvailable: false,
    };
    openPreview(
      kind === "image"
        ? { ...media, kind: "image" }
        : { ...media, kind: "video" },
    );
  };
  return (
    <button
      type="button"
      onClick={onPreview}
      aria-label={t(
        ($) => {
          return $.chat.attachments.previewFile;
        },
        { filename },
      )}
      className="group relative aspect-[10/9] w-[50px] max-w-full overflow-hidden rounded-lg border border-foreground/10 bg-muted/30 shadow-sm transition-[scale,border-color,box-shadow] duration-200 hover:scale-[1.015] hover:border-foreground/20 hover:shadow-lg hover:shadow-overlay/10 dark:hover:shadow-overlay/30"
    >
      {kind === "image" ? (
        <img
          src={url}
          alt={filename}
          className="block h-full w-full object-contain"
        />
      ) : (
        <>
          <video
            src={`${url}#t=0.001`}
            preload="metadata"
            muted
            playsInline
            aria-hidden="true"
            className="h-full w-full object-contain"
          />
          <span className="absolute inset-0 flex items-center justify-center bg-overlay/10 text-on-filled transition-colors group-hover:bg-overlay/30">
            <Play size={16} />
          </span>
        </>
      )}
    </button>
  );
}

function MailDraftInlineImage({
  image,
  imageUrl,
}: {
  readonly image: MailInlineImage;
  readonly imageUrl: string | null | undefined;
}) {
  const { t } = useTranslation();
  if (imageUrl === undefined) {
    return (
      <span
        aria-label={t(
          ($) => {
            return $.chat.attachments.loadingFile;
          },
          {
            filename: image.alt,
          },
        )}
        className="my-2 inline-block aspect-video w-full rounded-lg bg-skeleton align-middle motion-safe:animate-skeleton-pulse"
      />
    );
  }
  if (imageUrl === null) {
    return (
      <span className="text-sm text-muted-foreground">
        {t(
          ($) => {
            return $.chat.attachments.imageUnavailable;
          },
          {
            filename: image.alt,
          },
        )}
      </span>
    );
  }
  return (
    <img
      src={imageUrl}
      alt={image.alt}
      className="max-h-80 max-w-full rounded-lg object-contain"
    />
  );
}

const BLOCKED_MAIL_HTML_ELEMENTS = [
  "audio",
  "button",
  "canvas",
  "embed",
  "form",
  "head",
  "iframe",
  "input",
  "link",
  "math",
  "meta",
  "object",
  "option",
  "script",
  "select",
  "source",
  "style",
  "svg",
  "textarea",
  "title",
  "video",
] as const;

function blockedMailHtmlElement(value: string): boolean {
  return BLOCKED_MAIL_HTML_ELEMENTS.some((candidate) => {
    return candidate === value;
  });
}

const ALLOWED_MAIL_HTML_ELEMENTS = [
  "a",
  "abbr",
  "b",
  "blockquote",
  "br",
  "center",
  "code",
  "del",
  "div",
  "em",
  "font",
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
  "hr",
  "i",
  "ins",
  "li",
  "ol",
  "p",
  "pre",
  "s",
  "small",
  "span",
  "strike",
  "strong",
  "sub",
  "sup",
  "table",
  "tbody",
  "td",
  "tfoot",
  "th",
  "thead",
  "tr",
  "u",
  "ul",
] as const;

type AllowedMailHtmlElement = (typeof ALLOWED_MAIL_HTML_ELEMENTS)[number];

function allowedMailHtmlElement(value: string): AllowedMailHtmlElement | null {
  return (
    ALLOWED_MAIL_HTML_ELEMENTS.find((candidate) => {
      return candidate === value;
    }) ?? null
  );
}

function normalizedContentId(value: string): string {
  return value
    .trim()
    .replace(/^cid:/iu, "")
    .replace(/^<|>$/gu, "")
    .toLowerCase();
}

function safeMailHref(value: string | null): string | undefined {
  if (!value || !URL.canParse(value)) {
    return undefined;
  }
  const protocol = new URL(value).protocol;
  return ["http:", "https:", "mailto:", "tel:"].includes(protocol)
    ? value
    : undefined;
}

function safeMailImageSrc(value: string | null): string | undefined {
  if (!value || !URL.canParse(value)) {
    return undefined;
  }
  return new URL(value).protocol === "https:" ? value : undefined;
}

function supportedFontSize(value: string): string | undefined {
  const keywordSizes = new Set([
    "xx-small",
    "x-small",
    "small",
    "medium",
    "large",
    "x-large",
    "xx-large",
    "smaller",
    "larger",
  ]);
  if (keywordSizes.has(value)) {
    return value;
  }
  const match = value.match(/^(\d+(?:\.\d+)?)(px|pt|em|rem|%)$/u);
  if (!match?.[1] || !match[2]) {
    return undefined;
  }
  const size = Number.parseFloat(match[1]);
  const limits: Readonly<Record<string, number>> = {
    px: 72,
    pt: 54,
    em: 4,
    rem: 4,
    "%": 400,
  };
  return size > 0 && size <= (limits[match[2]] ?? 0) ? value : undefined;
}

const MAIL_FONT_WEIGHTS: Readonly<Record<string, CSSProperties["fontWeight"]>> =
  {
    normal: "normal",
    bold: "bold",
    bolder: "bolder",
    lighter: "lighter",
  };
const MAIL_FONT_STYLES: Readonly<Record<string, CSSProperties["fontStyle"]>> = {
  normal: "normal",
  italic: "italic",
  oblique: "oblique",
};
const MAIL_TEXT_ALIGNMENTS: Readonly<
  Record<string, CSSProperties["textAlign"]>
> = {
  left: "left",
  right: "right",
  center: "center",
  justify: "justify",
};
const MAIL_TEXT_DIRECTIONS: Readonly<
  Record<string, CSSProperties["direction"]>
> = {
  ltr: "ltr",
  rtl: "rtl",
};
const MAIL_LEGACY_FONT_SIZES: Readonly<Record<string, string>> = {
  "1": "0.625rem",
  "2": "0.8125rem",
  "3": "1rem",
  "4": "1.125rem",
  "5": "1.5rem",
  "6": "2rem",
  "7": "3rem",
};

function mailTypographyStyle(source: CSSStyleDeclaration): CSSProperties {
  const style: CSSProperties = {};
  const fontWeight = MAIL_FONT_WEIGHTS[source.fontWeight];
  if (fontWeight) {
    style.fontWeight = fontWeight;
  } else if (/^[1-9]00$/u.test(source.fontWeight)) {
    style.fontWeight = Number.parseInt(source.fontWeight, 10);
  }
  const fontStyle = MAIL_FONT_STYLES[source.fontStyle];
  if (fontStyle) {
    style.fontStyle = fontStyle;
  }
  if (
    /^(?:none|underline|line-through|underline line-through|line-through underline)$/u.test(
      source.textDecorationLine,
    )
  ) {
    style.textDecorationLine = source.textDecorationLine;
  }
  const fontSize = supportedFontSize(source.fontSize);
  if (fontSize) {
    style.fontSize = fontSize;
  }
  return style;
}

function mailColorStyle(element: HTMLElement): CSSProperties {
  const style: CSSProperties = {};
  const source = element.style;
  if (source.color && source.color.length <= 100) {
    style.color = source.color;
  }
  if (source.backgroundColor && source.backgroundColor.length <= 100) {
    style.backgroundColor = source.backgroundColor;
  }
  const legacyColor = element.getAttribute("color");
  if (!style.color && legacyColor && legacyColor.length <= 100) {
    style.color = legacyColor;
  }
  return style;
}

function mailLayoutStyle(element: HTMLElement): CSSProperties {
  const source = element.style;
  const textAlign = MAIL_TEXT_ALIGNMENTS[source.textAlign];
  const direction = MAIL_TEXT_DIRECTIONS[source.direction];
  return {
    ...(textAlign ? { textAlign } : {}),
    ...(direction ? { direction } : {}),
    ...(element.tagName.toLowerCase() === "center"
      ? { textAlign: "center" }
      : {}),
  };
}

function mailLegacyFontStyle(element: HTMLElement): CSSProperties {
  const legacySize = element.getAttribute("size");
  const fontSize = legacySize ? MAIL_LEGACY_FONT_SIZES[legacySize] : undefined;
  return fontSize ? { fontSize } : {};
}

function mailRichTextStyle(element: HTMLElement): CSSProperties | undefined {
  const style: CSSProperties = {
    ...mailLegacyFontStyle(element),
    ...mailTypographyStyle(element.style),
    ...mailColorStyle(element),
    ...mailLayoutStyle(element),
  };
  return Object.keys(style).length > 0 ? style : undefined;
}

interface MailHtmlElementProps {
  readonly className?: string;
  readonly colSpan?: number;
  readonly href?: string;
  readonly rel?: string;
  readonly rowSpan?: number;
  readonly start?: number;
  readonly style?: CSSProperties;
  readonly target?: string;
}

function positiveIntegerAttribute(
  element: Element,
  name: string,
): number | undefined {
  const parsed = Number.parseInt(element.getAttribute(name) ?? "", 10);
  return Number.isInteger(parsed) && parsed > 0 ? parsed : undefined;
}

function isElementNode(node: ChildNode): node is Element {
  return node.nodeType === 1;
}

function renderMailImage(args: {
  readonly element: Element;
  readonly key: string;
  readonly inlineImages: ReadonlyMap<string, MailInlineImagePreview>;
  readonly inlineImagesLoading: boolean;
}): ReactNode {
  const source = args.element.getAttribute("src");
  const preview = source?.toLowerCase().startsWith("cid:")
    ? args.inlineImages.get(normalizedContentId(source))
    : undefined;
  if (preview) {
    const imageUrl = args.inlineImagesLoading ? undefined : preview.url;
    return (
      <MailDraftInlineImage
        key={args.key}
        image={preview.image}
        imageUrl={imageUrl}
      />
    );
  }
  const remoteSource = safeMailImageSrc(source);
  if (!remoteSource) {
    return null;
  }
  return (
    <img
      key={args.key}
      src={remoteSource}
      alt={args.element.getAttribute("alt") ?? ""}
      width={positiveIntegerAttribute(args.element, "width")}
      height={positiveIntegerAttribute(args.element, "height")}
      loading="lazy"
      decoding="async"
      referrerPolicy="no-referrer"
      className="my-2 inline-block max-h-80 max-w-full object-contain align-middle"
    />
  );
}

function mailHtmlElementProps(args: {
  readonly element: Element;
  readonly tag: AllowedMailHtmlElement;
  readonly href?: string;
}): MailHtmlElementProps {
  return {
    ...(args.element instanceof HTMLElement
      ? { style: mailRichTextStyle(args.element) }
      : {}),
    ...(args.href
      ? {
          href: args.href,
          target: "_blank",
          rel: "noreferrer",
        }
      : {}),
    ...(args.tag === "td" || args.tag === "th"
      ? {
          colSpan: positiveIntegerAttribute(args.element, "colspan"),
          rowSpan: positiveIntegerAttribute(args.element, "rowspan"),
        }
      : {}),
    ...(args.tag === "ol"
      ? { start: positiveIntegerAttribute(args.element, "start") }
      : {}),
    ...(!args.href && args.tag === "a" ? { className: "contents" } : {}),
  };
}

function renderAllowedMailElement(args: {
  readonly tag: AllowedMailHtmlElement;
  readonly key: string;
  readonly href?: string;
  readonly props: MailHtmlElementProps;
  readonly children: readonly ReactNode[];
}): ReactNode {
  if (args.tag === "br") {
    return <br key={args.key} {...args.props} />;
  }
  if (args.tag === "hr") {
    return <hr key={args.key} {...args.props} />;
  }
  if (args.tag === "a" && !args.href) {
    return (
      <span key={args.key} {...args.props}>
        {args.children}
      </span>
    );
  }
  const MailElement =
    args.tag === "font"
      ? "span"
      : args.tag === "center"
        ? "div"
        : args.tag === "strike"
          ? "s"
          : args.tag;
  return (
    <MailElement key={args.key} {...args.props}>
      {args.children}
    </MailElement>
  );
}

function renderMailHtmlNode(args: {
  readonly node: ChildNode;
  readonly key: string;
  readonly inlineImages: ReadonlyMap<string, MailInlineImagePreview>;
  readonly inlineImagesLoading: boolean;
}): ReactNode {
  if (args.node.nodeType === 3) {
    return args.node.textContent;
  }
  if (!isElementNode(args.node)) {
    return null;
  }
  const element = args.node;
  const tag = element.tagName.toLowerCase();
  if (blockedMailHtmlElement(tag)) {
    return null;
  }
  if (tag === "img") {
    return renderMailImage({
      element,
      key: args.key,
      inlineImages: args.inlineImages,
      inlineImagesLoading: args.inlineImagesLoading,
    });
  }
  const children = Array.from(element.childNodes).map((child, index) => {
    return renderMailHtmlNode({
      node: child,
      key: `${args.key}-${index}`,
      inlineImages: args.inlineImages,
      inlineImagesLoading: args.inlineImagesLoading,
    });
  });
  const allowedTag = allowedMailHtmlElement(tag);
  if (!allowedTag) {
    return children;
  }

  const href =
    allowedTag === "a" ? safeMailHref(element.getAttribute("href")) : undefined;
  return renderAllowedMailElement({
    tag: allowedTag,
    key: args.key,
    href,
    props: mailHtmlElementProps({
      element,
      tag: allowedTag,
      href,
    }),
    children,
  });
}

function parseDraftHtml(draft: MailDraft) {
  return draft.bodyHtml && typeof DOMParser !== "undefined"
    ? new DOMParser().parseFromString(draft.bodyHtml, "text/html").body
    : null;
}

// The HTML alternative can differ from the plain part. Use the same parsed
// nodes and filtering as the preview. textContent alone joins words across breaks.
function visibleMailText(element: Element): string {
  return Array.from(element.childNodes, (node) => {
    if (!isElementNode(node)) {
      return node.nodeType === 3 ? node.textContent : "";
    }
    if (blockedMailHtmlElement(node.tagName.toLowerCase())) {
      return "";
    }
    const text = visibleMailText(node);
    return node.matches(
      "br, p, div, li, blockquote, pre, h1, h2, h3, h4, h5, h6, hr, tr, td, th",
    )
      ? ` ${text} `
      : text;
  }).join("");
}

function MailDraftRichMessage({
  htmlBody,
  inlineImages,
  inlineImagesLoading,
  draft,
  signals,
}: {
  readonly htmlBody: HTMLElement;
  readonly inlineImages: readonly MailInlineImagePreview[] | null;
  readonly inlineImagesLoading: boolean;
  readonly draft: MailDraft;
  readonly signals: MailDraftSignals;
}) {
  // While previews load, the draft's own list stands in so cid: images render
  // their placeholders; the walk keys its own input by content id.
  const inlineImagePreviews =
    inlineImages ??
    (draft.inlineImages ?? []).map((image): MailInlineImagePreview => {
      return { image, url: null };
    });
  const inlineImagesByContentId = new Map(
    inlineImagePreviews.map((preview) => {
      return [normalizedContentId(preview.image.contentId), preview] as const;
    }),
  );
  return (
    <div
      data-feedback-source
      data-feedback-source-type="mail"
      data-feedback-source-id={signals.mailDraftId}
      data-feedback-source-status={draft.status === "sent" ? "sent" : "draft"}
      data-feedback-source-sent-id={
        draft.provider === "gmail"
          ? draft.sentGmailMessageId
          : draft.status === "sent"
            ? draft.outlookMessageId
            : undefined
      }
      className="break-words text-sm leading-6 text-foreground [&_a]:text-brand-text [&_a]:underline [&_blockquote]:my-2 [&_blockquote]:border-l-2 [&_blockquote]:border-border [&_blockquote]:pl-3 [&_code]:rounded [&_code]:bg-muted [&_code]:px-1 [&_h1]:text-xl [&_h1]:font-semibold [&_h2]:text-lg [&_h2]:font-semibold [&_h3]:font-semibold [&_hr]:my-3 [&_li]:ml-5 [&_ol]:list-decimal [&_p]:my-2 [&_pre]:my-2 [&_pre]:overflow-x-auto [&_pre]:whitespace-pre-wrap [&_pre]:rounded [&_pre]:bg-muted [&_pre]:p-2 [&_table]:my-2 [&_table]:block [&_table]:max-w-full [&_table]:overflow-x-auto [&_td]:border [&_td]:border-border [&_td]:px-2 [&_td]:py-1 [&_th]:border [&_th]:border-border [&_th]:px-2 [&_th]:py-1 [&_ul]:list-disc"
    >
      {Array.from(htmlBody.childNodes).map((node, index) => {
        return renderMailHtmlNode({
          node,
          key: `mail-html-${index}`,
          inlineImages: inlineImagesByContentId,
          inlineImagesLoading,
        });
      })}
    </div>
  );
}

function MailDraftMessage({
  htmlBody,
  inlineImages,
  inlineImagesLoading,
  draft,
  signals,
}: {
  readonly htmlBody: HTMLElement | null;
  readonly inlineImages: readonly MailInlineImagePreview[] | null;
  readonly inlineImagesLoading: boolean;
  readonly draft: MailDraft;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  if (htmlBody) {
    return (
      <MailDraftRichMessage
        htmlBody={htmlBody}
        inlineImages={inlineImages}
        inlineImagesLoading={inlineImagesLoading}
        draft={draft}
        signals={signals}
      />
    );
  }
  return (
    <div
      data-feedback-source
      data-feedback-source-type="mail"
      data-feedback-source-id={signals.mailDraftId}
      data-feedback-source-status={draft.status === "sent" ? "sent" : "draft"}
      data-feedback-source-sent-id={
        draft.provider === "gmail"
          ? draft.sentGmailMessageId
          : draft.status === "sent"
            ? draft.outlookMessageId
            : undefined
      }
      className="whitespace-pre-wrap break-words text-sm leading-6 text-foreground"
    >
      {draft.body ||
        t(($) => {
          return $.chat.mail.noMessage;
        })}
    </div>
  );
}

type GmailDraft = Extract<MailDraft, { provider: "gmail" }>;

function namedGmailAttachments(
  draft: GmailDraft,
): ReviewedAttachmentFile[] | null {
  if (!draft.gmailAttachmentMetadata) {
    return null;
  }
  const files: ReviewedAttachmentFile[] = [];
  const names = new Set<string>();
  for (const { filename, partId } of draft.gmailAttachmentMetadata) {
    if (!filename?.trim() || names.has(filename)) {
      return null;
    }
    names.add(filename);
    files.push({ filename, partId });
  }
  return files;
}

function ReviewedGmailAttachments({
  draft,
  signals,
}: {
  readonly draft: GmailDraft;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const google = useGoogleRemediation();
  const files = google ? namedGmailAttachments(draft) : null;
  if (files?.length === 0) {
    return null;
  }
  const messageId = gmailAttachmentMessageId(draft);
  if (google && messageId) {
    return (
      <GmailPreviewAttachments
        key={signals.mailDraftId + "/" + messageId}
        initialFiles={files}
        messageId={messageId}
        signals={signals.gmailAttachments}
      />
    );
  }
  return (
    <div className="space-y-1 break-words border-t border-border/60 pt-3 text-sm text-muted-foreground">
      {draft.gmailAttachmentMetadata?.map((part, index) => {
        return (
          <p key={part.id ?? part.partId ?? index}>
            {part.filename ??
              part.mimeType ??
              t(($) => {
                return $.chat.attachments.title;
              })}
          </p>
        );
      })}
      <p>
        {t(($) => {
          return $.chat.mail.gmailAttachments;
        })}
      </p>
    </div>
  );
}

function sameAttachment(
  file: ReviewedAttachmentFile,
  other?: ReviewedAttachmentFile,
) {
  return file.filename === other?.filename && file.partId === other.partId;
}

function GmailAttachmentPermission({
  filename,
  email,
  busy,
  onContinue,
}: {
  readonly filename: string | undefined;
  readonly email: string;
  readonly busy: boolean;
  readonly onContinue: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-border/60 bg-muted/30 p-3">
      <div
        role="status"
        className="min-w-0 flex-1 basis-64 space-y-1 break-words"
      >
        <p>
          {filename
            ? t(
                ($) => {
                  return $.chat.mail.connectForAttachment;
                },
                { filename },
              )
            : t(($) => {
                return $.chat.mail.connectForAttachments;
              })}
        </p>
        <p className="text-xs text-muted-foreground">
          {t(
            ($) => {
              return $.chat.mail.connectedAccountNotice;
            },
            { email },
          )}
        </p>
      </div>
      <Button type="button" size="sm" pending={busy} onClick={onContinue}>
        {t(($) => {
          return $.chat.mail.attachmentAccessAction;
        })}
      </Button>
    </div>
  );
}

function GmailPreviewAttachments({
  initialFiles,
  messageId,
  signals,
}: {
  readonly initialFiles: readonly ReviewedAttachmentFile[] | null;
  readonly messageId: string;
  readonly signals: MailDraftSignals["gmailAttachments"];
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const page = panelRouter.useSignal() ?? pageSignal;
  const selection = useGet(signals.selection$);
  // The retained draft can still be visible while a new revision loads.
  const current = selection?.messageId === messageId ? selection : null;
  const listed = current?.files;
  const prompt = current?.prompt;
  const [operation, load] = useLoadableSet(signals.load$);
  const busy = operation.state === "loading";
  const failed =
    operation.state === "hasError" ||
    (operation.state === "hasData" && operation.data === "failed");
  if (listed?.length === 0) {
    return (
      <div role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.chat.mail.noAttachments;
        })}
      </div>
    );
  }
  const files = listed ?? initialFiles;
  return (
    <div className="grid gap-2 border-t border-border/60 pt-3 text-sm">
      <div className="flex flex-wrap items-center gap-2 empty:hidden">
        {files?.map((file) => {
          const { filename, partId } = file;
          const key =
            partId === undefined ? "name:" + filename : "part:" + partId;
          const preview = current?.previews.find(({ attachment }) => {
            return sameAttachment(file, attachment);
          });
          if (preview) {
            return <MailAttachmentPreview key={key} {...preview} />;
          }
          return (
            <Button
              key={key}
              type="button"
              size="sm"
              variant="outline"
              className={cn(
                "min-w-0 max-w-full",
                sameAttachment(file, prompt?.request.file) &&
                  "border-primary bg-primary/5",
              )}
              disabled={busy}
              pending={busy && !prompt && sameAttachment(file, current?.file)}
              onClick={() => {
                detach(
                  load({ messageId, file: { filename, partId } }, page),
                  Reason.DomCallback,
                );
              }}
            >
              <Paperclip size={14} className="shrink-0" />
              <bdi className="truncate">{filename}</bdi>
            </Button>
          );
        })}
        {!listed && (!files || failed) && !prompt && (
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={busy}
            pending={busy}
            onClick={() => {
              detach(load({ messageId }, page), Reason.DomCallback);
            }}
          >
            <Paperclip size={14} />
            {t(($) => {
              return $.chat.mail.loadAttachments;
            })}
          </Button>
        )}
      </div>
      {prompt && (
        <GmailAttachmentPermission
          filename={prompt.request.file?.filename}
          email={prompt.email}
          busy={busy}
          onContinue={() => {
            detach(load(prompt, page), Reason.DomCallback);
          }}
        />
      )}
      {failed && (
        <p role="alert" className="text-destructive">
          {t(($) => {
            return $.chat.mail.attachmentsFailed;
          })}
        </p>
      )}
    </div>
  );
}

export function MailDraftDetails({
  compactHeader,
  draft,
  htmlBody = parseDraftHtml(draft),
  signals,
}: {
  readonly compactHeader?: ReactNode;
  readonly draft: MailDraft;
  readonly htmlBody?: HTMLElement | null;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const previews = useLoadable(signals.attachmentPreviews$);
  const attachmentPreviews =
    previews.state === "hasData" ? previews.data : null;
  const attachmentPreviewsLoading = previews.state === "loading";
  const attachments =
    draft.version === 3 && !draft.gmailReview ? draft.attachments : [];
  // While previews load, the draft's own list stands in with loading tiles.
  const previewedAttachments =
    attachmentPreviews?.attachments ??
    attachments.map((attachment) => {
      return { attachment, url: undefined, text$: undefined };
    });
  return (
    <PanelBody scrollable={false} className="flex flex-col overflow-visible">
      {compactHeader ?? (
        <div className="shrink-0 px-5 pt-5">
          <MailMessageHeader draft={draft} />
        </div>
      )}
      <div
        className={
          compactHeader ? undefined : "min-h-0 flex-1 overflow-y-auto px-5 pb-5"
        }
      >
        <GmailBounceAccessCard signals={signals} />
        <div className={compactHeader ? "py-2" : "py-5"}>
          <MailDraftMessage
            htmlBody={htmlBody}
            inlineImages={attachmentPreviews?.inlineImages ?? null}
            inlineImagesLoading={attachmentPreviewsLoading}
            draft={draft}
            signals={signals}
          />
        </div>
        {draft.provider === "gmail" && draft.gmailReview === "ready" && (
          <ReviewedGmailAttachments draft={draft} signals={signals} />
        )}
        {attachments.length > 0 ? (
          <div className="grid gap-2.5 border-t border-border/60 pt-4">
            <div className="text-xs font-medium text-muted-foreground">
              {t(($) => {
                return $.chat.attachments.title;
              })}
            </div>
            <div className="flex flex-wrap gap-3">
              {previewedAttachments.map(({ attachment, text$, url }) => {
                const key = `${attachment.filename}-${attachment.contentType}-${attachment.size}`;
                return attachment.partId ? (
                  <MailAttachmentPreview
                    key={key}
                    attachment={attachment}
                    text$={text$}
                    url={url}
                  />
                ) : (
                  <AttachmentSummary key={key} attachment={attachment} />
                );
              })}
            </div>
          </div>
        ) : null}
      </div>
    </PanelBody>
  );
}

export function getMailDraftProviderUrl(draft: MailDraft): string | undefined {
  return draft.provider === "outlook"
    ? draft.outlookWebLink
    : draft.status === "draft" || draft.status === "queued"
      ? `https://mail.google.com/mail/?authuser=${encodeURIComponent(draft.from)}#drafts?compose=${encodeURIComponent(draft.gmailMessageId)}`
      : `https://mail.google.com/mail/?authuser=${encodeURIComponent(draft.from)}#all/${encodeURIComponent(draft.gmailThreadId)}`;
}

export function GmailTrashRecovery({
  block,
  signals,
}: {
  readonly block: GmailTrashBlock;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const refresh = useSet(signals.reloadDraft$);
  return (
    <div className="flex flex-wrap items-center gap-3 rounded-lg bg-muted/40 px-3 py-2.5">
      <p
        role="status"
        className="flex min-w-0 flex-1 basis-56 items-start gap-2 text-sm"
      >
        <CircleAlert
          aria-hidden="true"
          className="mt-0.5 size-4 shrink-0 text-muted-foreground"
        />
        {block === GMAIL_DRAFT_UNVERIFIED_CODE
          ? t(($) => {
              return $.chat.mail.gmailTrashUnverified;
            })
          : t(($) => {
              return $.chat.mail.gmailTrashStale;
            })}
      </p>
      <Button
        type="button"
        variant="neutral"
        size="sm"
        className="ml-auto"
        onClick={() => {
          refresh();
        }}
      >
        <RotateCcw size={15} />
        {t(($) => {
          return $.chat.mail.refreshDraft;
        })}
      </Button>
    </div>
  );
}

function GmailSendRefresh({
  state,
}: {
  readonly state: LoadableState | "approval";
}) {
  const { t } = useTranslation();
  const Icon =
    state === "loading" ? Loader2 : state === "hasError" ? CircleAlert : Info;
  return (
    <p
      role="status"
      aria-atomic="true"
      className="flex w-full items-start gap-2 text-sm text-pretty text-muted-foreground"
    >
      {state !== "approval" && (
        <Icon
          aria-hidden="true"
          className={cn(
            "mt-0.5 size-4 shrink-0",
            state === "loading" && "animate-spin",
          )}
        />
      )}
      <span className={state === "approval" ? "grid gap-2" : undefined}>
        <span className="inline-block font-medium text-foreground">
          {t(($) => {
            return $.chat.mail.gmailSendStale.reason;
          })}
        </span>{" "}
        <span className="inline-block">
          {state === "approval"
            ? t(($) => {
                return $.chat.mail.gmailSendStale.permission;
              })
            : state === "loading"
              ? t(($) => {
                  return $.chat.mail.gmailSendStale.refreshing;
                })
              : state === "hasError"
                ? t(($) => {
                    return $.chat.mail.gmailSendStale.failed;
                  })
                : t(($) => {
                    return $.chat.mail.gmailSendStale.refreshed;
                  })}
        </span>
      </span>
    </p>
  );
}

function MailSendAction({
  draft,
  signals,
  canWrite,
  refresh,
}: {
  readonly draft: MailDraft;
  readonly signals: MailDraftSignals;
  readonly canWrite: boolean;
  readonly refresh: LoadableState | null;
}) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const send = useSet(signals.send$);
  const writing = useGet(signals.writing$);
  const retry = useSet(signals.refreshStaleSend$);
  const google = useGoogleRemediation() && draft.provider === "gmail";
  if (refresh === "hasError") {
    return (
      <Button
        key="refresh"
        type="button"
        size="sm"
        className="min-w-28 gap-1.5 px-2"
        onClick={() => {
          retry(draft);
        }}
      >
        <RotateCcw size={15} />
        {t(($) => {
          return $.chat.mail.gmailSendStale.retry;
        })}
      </Button>
    );
  }
  return (
    <MailConfirmation
      sending
      draft={draft}
      disabled={!canWrite || !isMailDraftReady(draft)}
      confirm={() => {
        detach(send(draft, rootSignal), Reason.DomCallback);
      }}
    >
      <Button
        key="send"
        type="button"
        size="sm"
        className={mailSendClass(google || refresh !== null)}
      >
        {writing === "send" ? (
          <Loader2 size={15} className="animate-spin" />
        ) : (
          <Send size={15} />
        )}
        {t(($) => {
          return $.chat.actions.send;
        })}
      </Button>
    </MailConfirmation>
  );
}

function useDraftAvailability(signals: MailDraftSignals, draft: MailDraft) {
  const active = draft.status === "draft";
  const outcome = useGet(signals.outcome$);
  const writable = useLoadable(signals.writableDraft$);
  const staleSend = useGet(signals.staleSend$);
  const refresh = active && staleSend ? writable.state : null;
  const unresolved = outcome === "unknown" && draft.status !== "sent";
  const writing = useGet(signals.writing$);
  const canWrite =
    writing === null && writable.state === "hasData" && writable.data === draft;
  return { active, refresh, unresolved, writing, canWrite };
}

function MailDraftActions({
  draft,
  htmlBody,
  signals,
  deleteDraft$,
}: {
  readonly draft: MailDraft;
  readonly htmlBody: HTMLElement | null;
  readonly signals: MailDraftSignals;
  readonly deleteDraft$: DeleteMailDraftCommand | undefined;
}) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const deleteDraft = useSet(deleteDraft$ ?? deleteStandaloneMailDraft$);
  const approval = useGet(signals.approval$);
  const { active, refresh, unresolved, writing, canWrite } =
    useDraftAvailability(signals, draft);
  const reloadDraft = useSet(signals.reloadDraft$);
  const providerName = draft.provider === "gmail" ? "Gmail" : "Outlook";
  const openInProvider = getMailDraftProviderUrl(draft);

  const onDelete = () => {
    detach(deleteDraft(signals, draft, rootSignal), Reason.DomCallback);
  };
  if (approval) {
    return (
      <GmailSendReview
        visibleDraft={{
          draft,
          bodyText: htmlBody ? visibleMailText(htmlBody) : draft.body,
        }}
        review$={signals.approval$}
      />
    );
  }
  return (
    <PanelFooter
      className={cn(
        "flex flex-wrap items-center justify-between gap-2 border-t border-border/60 px-4 py-3",
        refresh && "@container/mail-refresh gap-y-3",
      )}
    >
      {refresh && <GmailSendRefresh state={refresh} />}
      {active ? (
        <MailConfirmation
          sending={false}
          draft={draft}
          disabled={!canWrite}
          confirm={onDelete}
        >
          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={!canWrite}
            className="text-destructive hover:text-destructive @max-[28rem]/mail-refresh:w-8 @max-[28rem]/mail-refresh:px-0"
          >
            {writing === "delete" ? (
              <Loader2 size={15} className="animate-spin" />
            ) : (
              <Trash size={15} />
            )}
            <span className="@max-[28rem]/mail-refresh:sr-only">
              {draft.gmailReview
                ? t(($) => {
                    return $.chat.mail.gmailTrash;
                  })
                : t(($) => {
                    return $.chat.actions.delete;
                  })}
            </span>
          </Button>
        </MailConfirmation>
      ) : (
        <span />
      )}
      <div className="ml-auto flex flex-wrap items-center justify-end gap-2">
        {draft.status === "sending" || unresolved ? (
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => {
              return reloadDraft();
            }}
          >
            {t(($) => {
              return $.chat.mail.refreshStatus;
            })}
          </Button>
        ) : null}
        {openInProvider ? (
          <a
            href={openInProvider}
            inert={refresh === "loading"}
            target="_blank"
            rel="noreferrer"
            className={buttonVariants({
              variant: "outline",
              size: "sm",
              className:
                "inert:opacity-50 @max-[22rem]/mail-refresh:w-8 @max-[22rem]/mail-refresh:px-0",
            })}
          >
            <ExternalLink size={15} />
            <span className="@max-[22rem]/mail-refresh:sr-only">
              {t(
                ($) => {
                  return $.chat.mail.openInProvider;
                },
                { provider: providerName },
              )}
            </span>
          </a>
        ) : null}
        {active && (
          <MailSendAction
            draft={draft}
            signals={signals}
            canWrite={canWrite}
            refresh={refresh}
          />
        )}
      </div>
    </PanelFooter>
  );
}

export function GmailReadApproval({
  signals,
}: {
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const signal = panelRouter.useSignal() ?? pageSignal;
  const approval = useGet(signals.approval$);
  const [read, request] = useLoadableSet(signals.readGmail$);
  if (approval) {
    return <GmailSendReview review$={signals.approval$} />;
  }
  if (read.state === "hasError") {
    return (
      <p role="alert">
        {t(($) => {
          return $.chat.mail.manager.loadError;
        })}
      </p>
    );
  }
  return (
    <Button
      type="button"
      variant="outline"
      size="sm"
      disabled={read.state === "loading"}
      onClick={() => {
        detach(request(signal), Reason.DomCallback);
      }}
    >
      {read.state === "loading" && (
        <Loader2 size={15} className="animate-spin" />
      )}
      {t(($) => {
        return $.chat.mail.gmailRead;
      })}
    </Button>
  );
}

function MailDraftDetail({
  draft,
  signals,
  close,
  deleteDraft$,
  showCloseButton,
}: {
  readonly draft: MailDraft;
  readonly signals: MailDraftSignals;
  readonly close: (() => void) | undefined;
  readonly deleteDraft$: DeleteMailDraftCommand | undefined;
  readonly showCloseButton: boolean;
}) {
  const { t } = useTranslation();
  const outcome = useGet(signals.outcome$);
  const htmlBody = parseDraftHtml(draft);
  return (
    <Panel
      render={close ? undefined : <section />}
      aria-label={t(($) => {
        return $.chat.mail.details;
      })}
      data-chat-thread-container-id={signals.threadId}
      data-testid={close ? "mail-draft-sidebar" : undefined}
    >
      {showCloseButton && close && <MailDraftHeader close={close} />}
      <MailDraftDetails draft={draft} htmlBody={htmlBody} signals={signals} />
      {draft.status === "sending" ? (
        <p role="status" className="px-4 py-3 text-sm text-muted-foreground">
          {t(
            ($) => {
              return $.chat.mail.sendingDescription;
            },
            { provider: draft.provider === "gmail" ? "Gmail" : "Outlook" },
          )}
        </p>
      ) : draft.status === "queued" ? (
        <p role="status" className="px-4 py-3 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.mail.queuedDescription;
          })}
        </p>
      ) : null}
      {draft.status === "draft" && isGmailTrashBlock(outcome) ? (
        <div className="shrink-0 px-4 py-3">
          <GmailTrashRecovery block={outcome} signals={signals} />
        </div>
      ) : null}
      <MailDraftActions
        draft={draft}
        htmlBody={htmlBody}
        signals={signals}
        deleteDraft$={deleteDraft$}
      />
    </Panel>
  );
}

function mailDraftPreview(
  read: Loadable<MailDraft | null>,
  staleSend: MailDraft | null,
) {
  if (read.state === "hasData") {
    return read.data;
  }
  return read.state === "hasError" && canRetryMailRead(read.error)
    ? staleSend
    : null;
}

export function MailDraftPanel({
  signals,
  unavailableMessage,
  onClose,
  deleteDraft$,
  showCloseButton = true,
}: MailDraftPanelProps) {
  const { t } = useTranslation();
  const draftLoadable = useLastLoadable(signals.draft$);
  const staleSend = useGet(signals.staleSend$);
  const draft = mailDraftPreview(draftLoadable, staleSend);
  if (draftLoadable.state === "loading") {
    return (
      <MailDraftSidebarSkeleton
        close={onClose}
        showCloseButton={showCloseButton}
      />
    );
  }
  if (!draft) {
    return (
      <UnavailableMailDraftSidebar
        close={onClose}
        showCloseButton={showCloseButton}
        message={
          draftLoadable.state === "hasError" &&
          canRetryMailRead(draftLoadable.error) ? (
            <MailDraftRetry signals={signals} error={draftLoadable.error} />
          ) : draftLoadable.state === "hasData" && unavailableMessage ? (
            unavailableMessage
          ) : (
            t(($) => {
              return $.chat.mail.unavailable;
            })
          )
        }
      />
    );
  }
  if (draft.accessStatus === "reconnect") {
    return (
      <UnavailableMailDraftSidebar
        close={onClose}
        showCloseButton={showCloseButton}
        message={t(
          ($) => {
            return $.chat.mail.reconnectDescription;
          },
          {
            provider: draft.provider === "gmail" ? "Gmail" : "Outlook",
          },
        )}
        action={<MailReconnectButton draft={draft} />}
      />
    );
  }
  if (draft.gmailReview === "approval" || draft.gmailReview === "trashing") {
    const needsApproval = draft.gmailReview === "approval";
    return (
      <UnavailableMailDraftSidebar
        close={onClose}
        showCloseButton={showCloseButton}
        message={
          needsApproval && staleSend ? (
            <GmailSendRefresh state="approval" />
          ) : needsApproval ? (
            t(($) => {
              return $.chat.mail.gmailReadRequired;
            })
          ) : (
            t(($) => {
              return $.chat.mail.gmailTrashUnknown;
            })
          )
        }
        action={
          needsApproval ? (
            <>
              <GmailReadApproval signals={signals} />
              <GmailBounceAccessCard signals={signals} />
            </>
          ) : undefined
        }
      />
    );
  }
  if (draft.status === "deleted") {
    return (
      <UnavailableMailDraftSidebar
        close={onClose}
        showCloseButton={showCloseButton}
        message={
          draft.gmailReview === "trashed"
            ? t(($) => {
                return $.chat.mail.gmailTrashed;
              })
            : t(($) => {
                return $.chat.mail.deleted;
              })
        }
      />
    );
  }
  return (
    <MailDraftDetail
      draft={draft}
      signals={signals}
      close={onClose}
      deleteDraft$={deleteDraft$}
      showCloseButton={showCloseButton}
    />
  );
}
