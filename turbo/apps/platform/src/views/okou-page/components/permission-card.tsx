import { Ban, Check, ShieldCheck, X } from "lucide-react";
import {
  cn,
  Button,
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
import { ChatNoticeCard } from "./chat-notice-card.tsx";
import { ConnectorIcon } from "./settings/connector-icons.tsx";

export function PermissionIcon({
  children,
  icon,
}: {
  readonly children?: ReactNode;
  readonly icon?: PlatformConnectorPermissionMetadata["icon"];
}) {
  return (
    <span className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
      {children ??
        (icon ? (
          <ConnectorIcon icon={icon} size={22} />
        ) : (
          <ShieldCheck
            aria-hidden
            className="size-[22px] text-muted-foreground"
          />
        ))}
    </span>
  );
}

export function PermissionCard({
  testId,
  busy,
  icon,
  connectorName,
  description,
  detail,
  children,
}: {
  readonly testId: string;
  readonly busy: boolean;
  readonly icon: PlatformConnectorPermissionMetadata["icon"] | undefined;
  readonly connectorName?: string;
  readonly description: ReactNode;
  readonly detail?: ReactNode;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const title = connectorName
    ? t(
        ($) => {
          return $.chat.permissions.connectorTitle;
        },
        { connectorName },
      )
    : t(($) => {
        return $.authorization.permissionBatch.review;
      });
  return (
    <ChatNoticeCard data-testid={testId}>
      <div
        data-testid="permission-action-card"
        aria-busy={busy}
        className="flex h-full w-full flex-col justify-between gap-3 px-4 py-3 text-left @[640px]:flex-row @[640px]:items-center"
      >
        <div className="flex min-w-0 items-center gap-3 @[640px]:flex-1">
          <PermissionIcon icon={icon} />
          <div className="min-w-0">
            <div
              className="truncate text-[0.9375rem] font-medium leading-5 text-foreground"
              title={title}
            >
              {title}
            </div>
            <div
              className="mt-0.5 truncate text-sm leading-5 text-muted-foreground"
              title={typeof description === "string" ? description : undefined}
            >
              {description}
            </div>
            {detail}
          </div>
        </div>
        {children}
      </div>
    </ChatNoticeCard>
  );
}

export function PermissionDecisionButtons({
  disabled,
  pending,
  deny,
  allow,
  allowLabel,
  allowMenu,
  denyLabel,
}: {
  readonly disabled: boolean;
  readonly pending?: "deny" | "allow";
  readonly deny: () => void;
  readonly allow: () => void;
  readonly allowLabel: string;
  /** Broader permissions, each granted as soon as it is picked. */
  readonly allowMenu?: ReactNode;
  readonly denyLabel?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="ml-auto flex shrink-0 items-center gap-2 @max-xs:gap-1">
      <Button
        type="button"
        size="sm"
        variant="quiet"
        className="h-9 px-2"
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
          variant="neutral"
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
          variant="neutral"
          className="min-w-0 px-3"
          disabled={disabled}
          pending={pending === "allow"}
          onClick={allow}
        >
          {allowLabel}
        </Button>
      )}
    </div>
  );
}

export function PermissionResult({
  allowed,
  className,
  children,
}: {
  readonly allowed: boolean;
  /** Positions the result where its card had the buttons. */
  readonly className?: string;
  readonly children: ReactNode;
}) {
  return (
    <span
      role="status"
      className={cn(
        "inline-flex min-w-0 shrink-0 items-center gap-1.5 text-sm font-medium leading-5",
        allowed ? "text-foreground" : "text-muted-foreground",
        className,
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
        <DialogTitle className="min-w-0 flex-1 leading-6">{title}</DialogTitle>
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
          <Button
            type="button"
            variant="neutral"
            size="sm"
            className="shrink-0 self-end @[640px]:self-auto"
          />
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
