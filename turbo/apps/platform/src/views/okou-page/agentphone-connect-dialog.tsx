/**
 * The AgentPhone connect dialog: the code to text, and the ways to send it.
 *
 * Three places offer the same link -- the Integrations card, the source-first
 * onboarding step and the Get started iMessage quest -- so the code, the QR,
 * the number and the copy affordances live here rather than once per entry
 * point. It takes the quest dialogs' two-panel shell, because from Get started
 * it is the quest's own screen, and it states the reward wherever the quest can
 * still be earned.
 */
import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import type { AgentPhoneLinkCodeResponse } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { Check, Copy } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { cn, buttonVariants, Skeleton } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { useTranslation } from "react-i18next";
import {
  selectsControlText,
  startControlSelection,
} from "../components/selects-control-text.ts";
import { i18n } from "../../i18n/index.ts";
import { assistantName$ } from "../../signals/branding.ts";
import {
  agentPhoneConnectDialogOpen$,
  agentPhoneLinkStatus$,
  setAgentPhoneConnectDialogOpen$,
} from "../../signals/okou-page/agentphone.ts";
import { imessageQuestReward$ } from "../../signals/okou-page/get-started.ts";
import { writeToClipboard } from "../../signals/okou-page/clipboard.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { IconTooltipButton } from "../components/icon-tooltip.tsx";
import {
  QuestFigure,
  QuestRewardBadge,
  QuestSplitLayout,
} from "./get-started-quest-shell.tsx";

const agentPhoneNumberPattern = /^\+1(\d{3})(\d{3})(\d{4})$/u;

/** Render a US/Canada E.164 number as `+1 (NXX) NXX-XXXX`; other formats are
 *  returned unchanged. */
function formatAgentPhoneNumber(raw: string): string {
  const match = agentPhoneNumberPattern.exec(raw);
  if (!match) {
    return raw;
  }
  return `+1 (${match[1]}) ${match[2]}-${match[3]}`;
}

function CopyTextButton({
  value,
  label,
  ariaLabel,
  successMessage,
  errorMessage,
  className,
}: {
  readonly value: string;
  readonly label: string;
  readonly ariaLabel: string;
  readonly successMessage: string;
  readonly errorMessage: string;
  readonly className?: string;
}) {
  return (
    <IconTooltipButton
      type="button"
      aria-label={ariaLabel}
      className={cn(
        "group inline-flex items-center gap-1 rounded font-medium text-foreground transition-colors hover:text-foreground/70 focus:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1",
        className,
      )}
      onPointerDown={startControlSelection}
      onClick={(event) => {
        if (selectsControlText(event)) {
          return;
        }
        const button = event.currentTarget;
        detach(
          (async () => {
            const copySucceeded = await writeToClipboard(value);
            if (copySucceeded) {
              button.dataset.copied = "true";
              toast.success(successMessage);
            } else {
              toast.error(errorMessage);
            }
          })(),
          Reason.DomCallback,
        );
      }}
    >
      <span className="mac-window:select-text">{label}</span>
      <Copy
        size={13}
        className="shrink-0 text-muted-foreground group-data-[copied=true]:hidden"
      />
      <Check
        size={13}
        className="hidden shrink-0 text-green-600 group-data-[copied=true]:block"
      />
    </IconTooltipButton>
  );
}

export function PhoneNumberCopyButton({
  phoneNumber,
  className,
}: {
  readonly phoneNumber: string;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  const formatted = formatAgentPhoneNumber(phoneNumber);

  return (
    <CopyTextButton
      value={phoneNumber}
      label={formatted}
      ariaLabel={t(
        ($) => {
          return $.connectors.providerSettings.agentphone.copyAria;
        },
        { phone: formatted },
      )}
      successMessage={i18n.t(($) => {
        return $.connectors.providerSettings.agentphone.copySuccess;
      })}
      errorMessage={i18n.t(($) => {
        return $.connectors.providerSettings.agentphone.copyError;
      })}
      className={className}
    />
  );
}

function agentPhoneMessageHref(phoneNumber: string, code: string): string {
  return `sms:${phoneNumber}?body=${encodeURIComponent(code)}`;
}

/** A small muted label over the value it names. */
function ConnectionDetail({
  label,
  children,
}: {
  readonly label: string;
  readonly children: ReactNode;
}) {
  return (
    <div className="flex flex-col items-start gap-0.5">
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd>{children}</dd>
    </div>
  );
}

/**
 * The code, and the two ways to send it.
 *
 * Scanning is the way from a computer, so the QR leads and the code and number
 * sit beside it for anyone who would rather type. A phone cannot scan its own
 * screen, so on a narrow or touch viewport the QR gives way to a button that
 * opens Messages with the same prefilled text. In chat we keep the QR visible
 * alongside the Messages shortcut so a second device can still scan it.
 */
export function AgentPhoneConnectionCodeContent({
  phoneNumber,
  connectionCode,
  onOpenMessages,
  inline = false,
}: {
  readonly phoneNumber: string;
  readonly connectionCode: AgentPhoneLinkCodeResponse;
  readonly onOpenMessages?: () => void;
  readonly inline?: boolean;
}) {
  const { t } = useTranslation();
  const messageHref = agentPhoneMessageHref(phoneNumber, connectionCode.code);

  return (
    <div className="flex flex-col gap-3">
      <div
        className={
          inline
            ? "flex flex-col items-center gap-3 @[420px]:flex-row @[420px]:gap-4"
            : "flex flex-col gap-4 sm:flex-row sm:items-center"
        }
      >
        <div
          className={cn(
            "w-fit shrink-0 rounded-xl bg-gray-50 p-3",
            !inline && "max-sm:hidden pointer-coarse:hidden",
          )}
        >
          <QRCodeSVG
            value={messageHref}
            size={136}
            level="M"
            marginSize={1}
            bgColor="#ffffff"
            fgColor="#000000"
            aria-label={t(($) => {
              return $.connectors.providerSettings.agentphone.qrTitle;
            })}
            data-testid="agentphone-link-qr"
            data-sms-href={messageHref}
          />
        </div>
        <div
          className={
            inline
              ? "w-full @[420px]:hidden @[420px]:pointer-coarse:block"
              : "hidden max-sm:block pointer-coarse:block"
          }
        >
          <a
            data-mac-app-link=""
            href={messageHref}
            onClick={onOpenMessages}
            className={cn(
              buttonVariants(),
              inline ? "w-full" : "w-full sm:w-auto",
            )}
            data-testid="agentphone-open-messages"
          >
            {t(($) => {
              return $.connectors.providerSettings.agentphone.openMessages;
            })}
          </a>
        </div>
        <div
          className={cn(
            "min-w-0 flex-col gap-3",
            inline
              ? "hidden @[420px]:flex @[420px]:pointer-coarse:hidden"
              : "flex",
          )}
        >
          <dl className="flex flex-col gap-3">
            <ConnectionDetail
              label={t(($) => {
                return $.connectors.providerSettings.agentphone.codeLabel;
              })}
            >
              <CopyTextButton
                value={connectionCode.code}
                label={connectionCode.code}
                ariaLabel={t(
                  ($) => {
                    return $.connectors.providerSettings.agentphone
                      .copyCodeAria;
                  },
                  { code: connectionCode.code },
                )}
                successMessage={t(($) => {
                  return $.connectors.providerSettings.agentphone
                    .copyCodeSuccess;
                })}
                errorMessage={t(($) => {
                  return $.connectors.providerSettings.agentphone.copyCodeError;
                })}
                className="-mx-1.5 rounded-md px-1.5 py-0.5 font-mono text-sm tracking-wide hover:bg-gray-50 hover:text-foreground"
              />
            </ConnectionDetail>
            <ConnectionDetail
              label={t(($) => {
                return $.connectors.providerSettings.agentphone.sendToLabel;
              })}
            >
              <PhoneNumberCopyButton
                phoneNumber={phoneNumber}
                className="-mx-1.5 rounded-md px-1.5 py-0.5 text-sm hover:bg-gray-50 hover:text-foreground"
              />
            </ConnectionDetail>
          </dl>
          <p className="text-xs text-muted-foreground">
            <time dateTime={connectionCode.expiresAt}>
              {t(($) => {
                return $.connectors.providerSettings.agentphone.codeExpiry;
              })}
            </time>
          </p>
        </div>
      </div>
      <p className="text-xs text-muted-foreground mac-window:select-text">
        {t(($) => {
          return $.connectors.providerSettings.agentphone.risk;
        })}
      </p>
    </div>
  );
}

export function AgentPhoneConnectionCodeLoading() {
  const { t } = useTranslation();
  return (
    <div
      className="min-h-40"
      role="status"
      aria-busy="true"
      aria-label={t(($) => {
        return $.connectors.providerSettings.agentphone.creatingCode;
      })}
    >
      <div aria-hidden="true" className="flex items-center gap-5">
        <Skeleton className="hidden size-40 shrink-0 sm:block" />
        <div className="min-w-0 flex-1 space-y-3">
          <Skeleton className="h-3 w-20" />
          <Skeleton className="h-5 w-32" />
          <Skeleton className="h-3 w-20" />
          <Skeleton className="h-5 w-40 max-w-full" />
          <Skeleton className="h-3 w-24" />
        </div>
      </div>
    </div>
  );
}

export function AgentPhoneConnectionCodeError() {
  const { t } = useTranslation();
  return (
    <div className="flex min-h-40 flex-col items-center justify-center gap-3 text-center">
      <p className="max-w-72 text-sm text-muted-foreground" role="alert">
        {t(($) => {
          return $.connectors.providerSettings.agentphone.createCodeError;
        })}
      </p>
    </div>
  );
}

function AgentPhoneConnectDialogBody({
  connectionCode,
  connectionCodeFailed,
}: {
  readonly connectionCode: AgentPhoneLinkCodeResponse | null;
  readonly connectionCodeFailed: boolean;
}) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  const status = useLastResolved(agentPhoneLinkStatus$);
  const reward = useLastResolved(imessageQuestReward$) ?? null;
  const phoneNumber = status?.agentPhoneNumber ?? null;

  return (
    <QuestSplitLayout
      figure={
        // On a narrow viewport the code needs the full width.
        <div className="hidden sm:contents">
          <QuestFigure art="slack" />
        </div>
      }
    >
      <DialogHeader>
        {/* Clear of the close button, which is absolutely placed. */}
        <DialogTitle className="pr-7">
          {t(
            ($) => {
              return $.connectors.providerSettings.agentphone.connectTitle;
            },
            { assistantName },
          )}
        </DialogTitle>
        <DialogDescription className="mac-window:select-text">
          {t(($) => {
            return $.connectors.providerSettings.agentphone.connectDescription;
          })}
        </DialogDescription>
      </DialogHeader>
      {reward !== null && <QuestRewardBadge amount={reward} />}
      {phoneNumber && connectionCode ? (
        <AgentPhoneConnectionCodeContent
          phoneNumber={phoneNumber}
          connectionCode={connectionCode}
        />
      ) : connectionCodeFailed ? (
        <AgentPhoneConnectionCodeError />
      ) : (
        <AgentPhoneConnectionCodeLoading />
      )}
    </QuestSplitLayout>
  );
}

export function AgentPhoneConnectDialog({
  connectionCode,
  connectionCodeFailed,
}: {
  readonly connectionCode: AgentPhoneLinkCodeResponse | null;
  readonly connectionCodeFailed: boolean;
}) {
  const open = useGet(agentPhoneConnectDialogOpen$);
  const setOpen = useSet(setAgentPhoneConnectDialogOpen$);

  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        setOpen(nextOpen);
      }}
    >
      {/* The quest dialogs' width, so the two panels hold the same shape. */}
      <DialogContent smMaxWidth={680}>
        <AgentPhoneConnectDialogBody
          connectionCode={connectionCode}
          connectionCodeFailed={connectionCodeFailed}
        />
      </DialogContent>
    </Dialog>
  );
}
