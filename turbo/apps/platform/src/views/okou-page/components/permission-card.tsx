import { Ban, Check, CircleMinus, ShieldCheck, X } from "lucide-react";
import {
  cn,
  Button,
  ButtonGroup,
  Dialog,
  DialogTrigger,
  DialogClose,
  DialogContent,
  DialogHeader,
  DialogTitle,
  IconButton,
  SplitButton,
} from "@okouai/ui";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { PlatformConnectorPermissionMetadata } from "../../../signals/connector-domain.ts";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardIcon,
} from "./chat-action-card.tsx";
import { ConnectorIcon } from "./settings/connector-icons.tsx";

export function PermissionIcon({
  children,
  icon,
}: {
  readonly children?: ReactNode;
  readonly icon?: PlatformConnectorPermissionMetadata["icon"];
}) {
  return (
    <ChatActionCardIcon>
      {children ?? <PermissionGlyph icon={icon} />}
    </ChatActionCardIcon>
  );
}

function PermissionGlyph({
  icon,
}: {
  readonly icon?: PlatformConnectorPermissionMetadata["icon"];
}) {
  return icon ? (
    <ConnectorIcon icon={icon} size={22} />
  ) : (
    <ShieldCheck aria-hidden className="size-[22px] text-muted-foreground" />
  );
}

/** A connector asking to do one thing. */
export function PermissionCard({
  testId,
  busy,
  icon,
  connectorName,
  question,
  deny = false,
  description,
  details,
  error,
  children,
}: {
  readonly testId: string;
  readonly busy: boolean;
  readonly icon: PlatformConnectorPermissionMetadata["icon"] | undefined;
  readonly connectorName?: string;
  /** Asks for a known operation by name instead of for the connector. */
  readonly question?: string;
  /** The request is to block the action rather than to allow it. */
  readonly deny?: boolean;
  readonly description: ReactNode;
  readonly details?: ReactNode;
  readonly error?: ReactNode;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <ChatActionCard data-testid={testId}>
      <ChatActionCardBody
        data-testid="permission-action-card"
        aria-busy={busy}
        icon={<PermissionGlyph icon={icon} />}
        title={
          question ??
          (connectorName
            ? t(
                ($) => {
                  return deny
                    ? $.chat.permissions.connectorDenyTitle
                    : $.chat.permissions.operationTitle;
                },
                { connectorName },
              )
            : t(($) => {
                return $.authorization.permissionBatch.review;
              }))
        }
        description={description}
        details={details}
        error={error}
      >
        {children}
      </ChatActionCardBody>
    </ChatActionCard>
  );
}

/** Keep the touch targets outside the visual edge. SplitButton owns the
 * inner seam and the menu trigger, so only its leading corners need joining. */
export function PermissionButtonGroup({
  children,
}: {
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <ButtonGroup
      aria-label={t(($) => {
        return $.authorization.permissionBatch.review;
      })}
      className="ml-auto max-w-full overflow-visible *:first:h-auto *:first:shrink-0 *:first:rounded-l-lg *:first:border-r-0 *:first:px-2.5 *:last:rounded-r-lg [&_[data-slot=split-button]>button:first-child]:rounded-l-none"
    >
      {children}
    </ButtonGroup>
  );
}

export function PermissionCancelled() {
  const { t } = useTranslation();
  return (
    <span
      role="status"
      className="inline-flex items-center gap-1.5 text-sm font-medium leading-5 text-muted-foreground"
    >
      <CircleMinus size={15} aria-hidden />
      {t(($) => {
        return $.chat.permissions.cancelled;
      })}
    </span>
  );
}

export function PermissionDecisionButtons({
  inline,
  disabled,
  pending,
  deny,
  allow,
  allowLabel,
  allowMenu,
  denyLabel,
}: {
  readonly inline: boolean;
  readonly disabled: boolean;
  readonly pending?: "deny" | "allow";
  readonly deny: () => void;
  readonly allow: () => void;
  readonly allowLabel: string;
  /** Changes the duration shown on the Allow button. */
  readonly allowMenu?: ReactNode;
  readonly denyLabel?: string;
}) {
  const { t } = useTranslation();
  const buttons = (
    <>
      <Button
        type="button"
        variant={inline ? "neutral" : "quiet"}
        className={inline ? undefined : "px-2"}
        disabled={disabled}
        pending={pending === "deny"}
        onClick={deny}
      >
        {denyLabel ??
          t(($) => {
            return $.chat.permissions.deny;
          })}
      </Button>
      {allowMenu ? (
        <SplitButton
          menuLabel={t(($) => {
            return $.chat.elicitation.more;
          })}
          menu={allowMenu}
          disabled={disabled}
          pending={pending === "allow"}
          onClick={allow}
        >
          {allowLabel}
        </SplitButton>
      ) : (
        <Button
          type="button"
          className="min-w-0 px-3"
          disabled={disabled}
          pending={pending === "allow"}
          onClick={allow}
        >
          {allowLabel}
        </Button>
      )}
    </>
  );
  return inline ? (
    <PermissionButtonGroup>{buttons}</PermissionButtonGroup>
  ) : (
    <div className="ml-auto flex shrink-0 items-center gap-2 @max-xs:gap-1">
      {buttons}
    </div>
  );
}

export function PermissionResult({
  allowed,
  children,
}: {
  readonly allowed: boolean;
  readonly children: ReactNode;
}) {
  return (
    <span
      role="status"
      className={cn(
        "inline-flex min-w-0 shrink-0 items-center gap-1.5 text-sm font-medium leading-5",
        allowed ? "text-foreground" : "text-muted-foreground",
      )}
    >
      {allowed ? (
        <Check
          size={16}
          className="shrink-0 text-emerald-600 dark:text-emerald-400"
          aria-hidden
        />
      ) : (
        // Refusing is an answer, not a failure.
        <Ban size={15} className="shrink-0" aria-hidden />
      )}
      {children}
    </span>
  );
}

export function PermissionReviewDialogContent({
  title,
  children,
}: {
  readonly title: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <DialogContent maxWidth={640} position="top" showCloseButton={false}>
      <DialogHeader className="flex-row items-center gap-3 text-left">
        <DialogTitle className="min-w-0 flex-1 leading-6 mac-window:select-text">
          {title}
        </DialogTitle>
        {/* Initial focus stays above the list instead of scrolling to duration. */}
        <DialogClose
          render={
            <IconButton
              className="shrink-0"
              aria-label={t(($) => {
                return $.connectors.actions.close;
              })}
            />
          }
        >
          <X size={20} />
        </DialogClose>
      </DialogHeader>
      {children}
    </DialogContent>
  );
}

export function ProviderReviewDialog({
  defaultOpen,
  resume,
  children,
}: {
  readonly defaultOpen?: boolean;
  readonly resume?: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.authorization.permissionBatch.review;
  });
  return (
    <Dialog defaultOpen={defaultOpen}>
      <DialogTrigger
        render={
          <Button type="button" variant="neutral" className="shrink-0 px-3" />
        }
      >
        {resume
          ? t(($) => {
              return $.chat.actions.continue;
            })
          : title}
      </DialogTrigger>
      <PermissionReviewDialogContent title={title}>
        {children}
      </PermissionReviewDialogContent>
    </Dialog>
  );
}
