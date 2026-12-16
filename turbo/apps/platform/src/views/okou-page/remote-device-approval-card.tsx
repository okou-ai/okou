import type { remoteApprovalScope } from "@okouai/api-contracts/validators/remote-device-approval";
import { computersEnabled$ } from "../../signals/computers.ts";
import {
  serviceGroupLabel,
  serviceLabel,
} from "./remote-service-permissions.tsx";
import {
  Button,
  cn,
  Dialog,
  DialogContent,
  DialogTrigger,
  IconButton,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Popover,
  PopoverContent,
  PopoverTitle,
  PopoverTrigger,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowUpRight, Check, ChevronRight, Laptop } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  closeRemoteDeviceApprovalLink$,
  mountRemoteDeviceApprovalLink$,
  remoteDeviceApprovalLink$,
  remoteDeviceApprovalLinkSignals$,
  type RemoteDeviceApprovalSignals,
} from "../../signals/chat-page/remote-device-approval-block.ts";
import { mountRemoteHostStatus$ } from "../../signals/remote-devices.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "./components/chat-card.tsx";

function RemoteDeviceApprovalStatus({
  unavailable,
  failure,
}: {
  readonly unavailable: boolean;
  readonly failure: "continuation" | "save" | null;
}) {
  const { t } = useTranslation();
  return (
    <>
      {unavailable && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.unavailable;
          })}
        </p>
      )}
      {failure && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return failure === "continuation"
              ? $.remoteDevices.continuationFailed
              : $.remoteDevices.saveFailed;
          })}
        </p>
      )}
    </>
  );
}

function RemoteDeviceApprovalActions({
  confirmAccess,
  pending,
  presentation,
  onCancel,
  onConfirm,
}: {
  readonly confirmAccess: boolean;
  readonly pending: boolean;
  readonly presentation: "inline" | "dialog";
  readonly onCancel: () => void;
  readonly onConfirm: () => void;
}) {
  const { t } = useTranslation();
  const actionClassName =
    presentation === "inline" ? "flex-1 @[640px]:flex-none" : undefined;
  const buttonSize = presentation === "inline" ? "sm" : "default";
  if (!confirmAccess) {
    return (
      <Button size={buttonSize} className={actionClassName} onClick={onConfirm}>
        {t(($) => {
          return $.remoteDevices.continueTask;
        })}
      </Button>
    );
  }
  return (
    <>
      <Button
        size={buttonSize}
        variant="quiet"
        className={actionClassName}
        disabled={pending}
        onClick={onCancel}
      >
        {t(($) => {
          return $.remoteDevices.cancel;
        })}
      </Button>
      <Button
        size={buttonSize}
        pending={pending}
        className={cn(
          actionClassName,
          presentation === "inline" &&
            "bg-foreground text-background hover:bg-foreground-hover active:bg-foreground-pressed",
        )}
        onClick={onConfirm}
      >
        {t(($) => {
          return $.remoteDevices.allowOneHour;
        })}
      </Button>
    </>
  );
}

function ApprovalReason({ reason }: { readonly reason: string }) {
  const { t } = useTranslation();
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={240}
        closeDelay={180}
        className="flex w-full items-center gap-2 rounded-md text-left hover:bg-state-hover focus-visible:bg-state-hover"
      >
        <span className="min-w-0 flex-1 truncate">{reason}</span>
        <span className="flex shrink-0 items-center gap-0.5 text-xs">
          {t(($) => {
            return $.remoteDevices.approvalReasonFull;
          })}
          <ChevronRight size={13} aria-hidden />
        </span>
      </PopoverTrigger>
      <PopoverContent
        align="start"
        sideOffset={7}
        className="max-h-[var(--available-height)] w-[420px] max-w-[var(--available-width)] overflow-y-auto overscroll-contain text-sm leading-relaxed wrap-anywhere"
      >
        <PopoverTitle className="mb-1.5 font-semibold">
          {t(($) => {
            return $.remoteDevices.approvalReason;
          })}
        </PopoverTitle>
        <p className="whitespace-pre-wrap">{reason}</p>
      </PopoverContent>
    </Popover>
  );
}

function RemoteDeviceApprovalSummary({
  title,
  granted,
  scope,
  reason,
  loading,
  status,
}: {
  readonly title: string;
  readonly granted: boolean;
  readonly scope?: string;
  readonly reason: string;
  readonly loading: boolean;
  readonly status: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-h-0 min-w-0 flex-1 items-center gap-3">
      <div className="hidden size-10 shrink-0 items-center justify-center @[640px]:self-start rounded-lg border border-divider/60 bg-gray-50 text-muted-foreground @[360px]:flex">
        <Laptop size={22} aria-hidden />
      </div>
      <div className="min-w-0 flex-1 space-y-1 text-[0.8125rem] leading-5 text-muted-foreground">
        {loading ? (
          <Skeleton className="h-5 w-48 max-w-full" />
        ) : (
          <DialogTrigger className="block w-full space-y-1 rounded-md text-left hover:bg-state-hover focus-visible:bg-state-hover">
            <span className="flex items-center gap-3 font-medium">
              <span className="truncate text-[0.9375rem] leading-[22px] text-foreground">
                {title}
              </span>
              {granted && (
                <span className="flex shrink-0 items-center gap-1 text-emerald-700 dark:text-emerald-400">
                  <Check size={15} aria-hidden />
                  {t(($) => {
                    return $.remoteDevices.approved;
                  })}
                </span>
              )}
            </span>
            {scope && (
              <span className="block truncate @max-[326px]:text-xs">
                {scope}
              </span>
            )}
          </DialogTrigger>
        )}
        <ApprovalReason reason={reason} />
        <div className="empty:hidden [&>p]:truncate [&>p]:leading-4">
          {status}
        </div>
      </div>
    </div>
  );
}

function approvalFailure(
  failed: boolean,
  canContinue: boolean,
): "continuation" | "save" | null {
  if (!failed) {
    return null;
  }
  return canContinue ? "continuation" : "save";
}

function RemoteDeviceApprovalLayout({
  presentation,
  summaryTitle,
  granted,
  title,
  reason,
  scope,
  refreshing,
  showSkeleton,
  busy,
  status,
  actions,
}: {
  readonly presentation: "inline" | "dialog";
  readonly summaryTitle: string;
  readonly granted: boolean;
  readonly title: string;
  readonly reason: string;
  readonly scope?: string;
  readonly refreshing: boolean;
  readonly showSkeleton: boolean;
  readonly busy: boolean;
  readonly status: ReactNode;
  readonly actions: ReactNode;
}) {
  const { t } = useTranslation();
  const detail = (
    <>
      <DialogHeader className="pr-8 text-left">
        <DialogTitle className="leading-snug break-words">{title}</DialogTitle>
      </DialogHeader>
      <div className="space-y-2" aria-busy={refreshing}>
        <DialogDescription className="break-words whitespace-pre-line">
          {scope ? scope + "\n" + reason : reason}
        </DialogDescription>
        {granted && (
          <p className="text-sm">
            {t(($) => {
              return $.remoteDevices.approved;
            })}
          </p>
        )}
        {status}
      </div>
      {actions && <DialogFooter>{actions}</DialogFooter>}
    </>
  );
  if (presentation === "dialog") {
    return detail;
  }
  return (
    <Dialog>
      <ChatCard
        className="h-[184px] min-w-0 w-full @[640px]:h-[112px]"
        data-testid="remote-device-approval-card"
      >
        <div
          className="flex h-full min-h-0 w-full flex-col justify-between gap-3 px-4 py-3 text-left @[640px]:flex-row @[640px]:items-center"
          aria-busy={busy}
        >
          <RemoteDeviceApprovalSummary
            title={summaryTitle}
            granted={granted}
            scope={scope}
            reason={reason}
            loading={showSkeleton}
            status={status}
          />
          {actions && (
            <div className="flex w-full shrink-0 flex-wrap justify-end gap-2 @[640px]:w-auto @[640px]:max-w-[45%]">
              <DialogTrigger
                render={
                  <IconButton
                    aria-label={t(($) => {
                      return $.remoteDevices.approval;
                    })}
                  />
                }
              >
                <ArrowUpRight size={16} />
              </DialogTrigger>
              {actions}
            </div>
          )}
        </div>
      </ChatCard>
      <DialogContent maxWidth="md">{detail}</DialogContent>
    </Dialog>
  );
}

function useApprovalCopy(
  deviceName: string | undefined,
  scope: ReturnType<typeof remoteApprovalScope>,
  granted: boolean,
) {
  const { t } = useTranslation();
  const title = deviceName
    ? t(
        ($) => {
          return $.remoteDevices.approvalTitle;
        },
        { device: deviceName },
      )
    : t(($) => {
        return $.remoteDevices.approval;
      });
  const group =
    scope && scope.target !== "mac"
      ? serviceGroupLabel(scope.target)
      : undefined;
  const description =
    scope?.target === "mac"
      ? t(($) => {
          return $.remoteDevices.macAccessScope;
        })
      : scope?.services
          .map(({ service }) => {
            return serviceLabel(service);
          })
          .join(" · ");
  if (granted && deviceName) {
    return { title: deviceName, summaryTitle: deviceName, description };
  }
  const dialogTitle = group ? group + " · " + title : title;
  return {
    title: dialogTitle,
    summaryTitle: scope?.target === "forward" ? dialogTitle : title,
    description,
  };
}

function useApprovalActions({
  signals,
  presentation,
  onCancel,
  canApprove,
  allowed,
  canRevokeForward,
  loading,
}: {
  readonly signals: RemoteDeviceApprovalSignals;
  readonly presentation: "inline" | "dialog";
  readonly onCancel: (() => void) | undefined;
  readonly canApprove: boolean;
  readonly allowed: boolean;
  readonly canRevokeForward: boolean;
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const needsContinuation = useGet(signals.needsContinuation$);
  const cancel = useSet(signals.cancel$);
  const [operation, confirm] = useLoadableSet(signals.confirm$);
  const [revocation, revokeForward] = useLoadableSet(signals.revokeForward$);
  const pending =
    operation.state === "loading" || revocation.state === "loading";
  const canContinue = allowed && needsContinuation;
  const requestActions = (canApprove || (canContinue && !pending)) && (
    <RemoteDeviceApprovalActions
      confirmAccess={canApprove}
      pending={pending}
      presentation={presentation}
      onCancel={() => {
        cancel();
        onCancel?.();
      }}
      onConfirm={() => {
        detach(confirm(signal), Reason.DomCallback);
      }}
    />
  );
  const actions = canRevokeForward ? (
    <>
      {requestActions}
      <Button
        variant="neutral"
        size={presentation === "inline" ? "sm" : "default"}
        disabled={pending || loading}
        onClick={() => {
          detach(revokeForward(signal), Reason.DomCallback);
        }}
      >
        {t(($) => {
          return $.remoteDevices.stopForwarding;
        })}
      </Button>
    </>
  ) : (
    requestActions
  );

  const failure =
    revocation.state === "hasError"
      ? "save"
      : approvalFailure(operation.state === "hasError", canContinue);
  return { pending, actions, failure } as const;
}

export function RemoteDeviceApprovalCard({
  signals,
  onCancel,
  presentation = "inline",
}: {
  readonly signals: RemoteDeviceApprovalSignals;
  readonly onCancel?: () => void;
  readonly presentation?: "inline" | "dialog";
}) {
  const sidebar = useLastResolved(computersEnabled$);
  const monitor = useSet(mountRemoteHostStatus$);
  const load = useLoadable(signals.status$);
  const lastStatus = useLastResolved(signals.status$);
  const statusData = load.state === "hasData" ? load.data : lastStatus;
  const device = statusData?.device;
  const allowed = statusData?.allowed ?? false;
  const cancelled = useGet(signals.cancelled$);
  const canRevokeForward = allowed && statusData?.scope?.target === "forward";
  const loading = load.state === "loading";
  const { pending, actions, failure } = useApprovalActions({
    signals,
    presentation,
    onCancel,
    canApprove: !allowed && device !== undefined,
    allowed,
    canRevokeForward,
    loading,
  });
  const { title, summaryTitle, description } = useApprovalCopy(
    device?.displayName,
    statusData?.scope,
    allowed,
  );
  if (cancelled) {
    return null;
  }
  const status = (
    <RemoteDeviceApprovalStatus
      unavailable={!allowed && !device && !loading}
      failure={failure}
    />
  );
  return (
    <>
      {sidebar && <span hidden ref={monitor} />}
      <RemoteDeviceApprovalLayout
        presentation={presentation}
        title={title}
        summaryTitle={summaryTitle}
        granted={allowed}
        reason={signals.action.reason}
        scope={description}
        refreshing={loading}
        showSkeleton={loading && !device}
        busy={loading || pending}
        status={status}
        actions={actions}
      />
    </>
  );
}

export function RemoteDeviceApprovalLinkDialog() {
  const { t } = useTranslation();
  const link = useGet(remoteDeviceApprovalLink$);
  const signals = useGet(remoteDeviceApprovalLinkSignals$);
  const mount = useSet(mountRemoteDeviceApprovalLink$);
  const close = useSet(closeRemoteDeviceApprovalLink$);
  if (!link) {
    return null;
  }
  return (
    <>
      <span key={link.originalUrl} hidden ref={mount} />
      <Dialog
        open
        onOpenChange={(open) => {
          if (!open) {
            close();
          }
        }}
      >
        <DialogContent maxWidth="md">
          {"invalid" in link ? (
            <DialogHeader>
              <DialogTitle>
                {t(($) => {
                  return $.remoteDevices.approval;
                })}
              </DialogTitle>
              <DialogDescription>
                {t(($) => {
                  return $.authorization.permissionBatch.invalid;
                })}
              </DialogDescription>
            </DialogHeader>
          ) : signals?.action.originalUrl === link.originalUrl ? (
            <RemoteDeviceApprovalCard
              signals={signals}
              onCancel={close}
              presentation="dialog"
            />
          ) : (
            <DialogHeader>
              <DialogTitle>
                {t(($) => {
                  return $.remoteDevices.approval;
                })}
              </DialogTitle>
            </DialogHeader>
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}
