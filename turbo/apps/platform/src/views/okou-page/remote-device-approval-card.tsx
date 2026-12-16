import type { remoteApprovalScope } from "@okouai/api-contracts/validators/remote-device-approval";
import { computersEnabled$ } from "../../signals/computers.ts";
import {
  serviceGroupLabel,
  serviceLabel,
} from "./remote-service-permissions.tsx";
import {
  Button,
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
import { Laptop, ArrowUpRight } from "lucide-react";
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
  granted,
  unavailable,
  failure,
}: {
  readonly granted: boolean;
  readonly unavailable: boolean;
  readonly failure: "continuation" | "save" | null;
}) {
  const { t } = useTranslation();
  return (
    <>
      {granted && (
        <p className="text-sm">
          {t(($) => {
            return $.remoteDevices.approved;
          })}
        </p>
      )}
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
        variant={presentation === "inline" ? "neutral" : "quiet"}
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
        className={actionClassName}
        onClick={onConfirm}
      >
        {t(($) => {
          return $.remoteDevices.allowOneHour;
        })}
      </Button>
    </>
  );
}

function RemoteDeviceApprovalSummary({
  title,
  scope,
  reason,
  loading,
  status,
}: {
  readonly title: string;
  readonly scope?: string;
  readonly reason: string;
  readonly loading: boolean;
  readonly status: ReactNode;
}) {
  return (
    <div className="flex min-h-0 min-w-0 flex-1 items-center gap-3">
      <div className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-divider/60 bg-gray-50 text-muted-foreground">
        <Laptop size={22} aria-hidden />
      </div>
      <div className="min-w-0 flex-1 text-sm leading-5 text-muted-foreground">
        {loading && <Skeleton className="h-5 w-48 max-w-full" />}
        <Popover>
          <PopoverTrigger
            openOnHover
            delay={240}
            closeDelay={180}
            className="block w-full rounded-md text-left hover:bg-state-hover focus-visible:bg-state-hover"
          >
            {!loading && (
              <span className="mb-0.5 block truncate font-medium text-foreground">
                {title}
              </span>
            )}
            {scope && <span className="block truncate">{scope}</span>}
            <span className="block truncate">{reason}</span>
          </PopoverTrigger>
          <PopoverContent
            side="top"
            align="start"
            className="max-h-[var(--available-height)] w-96 max-w-[var(--available-width)] space-y-1 overflow-y-auto overscroll-contain p-3 text-sm wrap-anywhere"
          >
            <PopoverTitle>{title}</PopoverTitle>
            {scope && <p>{scope}</p>}
            <p className="whitespace-pre-wrap">{reason}</p>
            {status}
          </PopoverContent>
        </Popover>
        <div className="[&>p]:truncate [&>p]:leading-4">{status}</div>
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
        {status}
      </div>
      {actions && <DialogFooter>{actions}</DialogFooter>}
    </>
  );
  if (presentation === "dialog") {
    return detail;
  }
  return (
    <ChatCard
      className="h-[184px] min-w-0 w-full @[640px]:h-[124px]"
      data-testid="remote-device-approval-card"
    >
      <div
        className="flex h-full min-h-0 w-full flex-col justify-between gap-3 px-4 py-3 text-left @[640px]:flex-row @[640px]:items-center"
        aria-busy={busy}
      >
        <RemoteDeviceApprovalSummary
          title={title}
          scope={scope}
          reason={reason}
          loading={showSkeleton}
          status={status}
        />
        {actions && (
          <div className="flex w-full shrink-0 flex-wrap justify-end gap-2 @[640px]:w-auto @[640px]:max-w-[45%]">
            <Dialog>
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
              <DialogContent maxWidth="md">{detail}</DialogContent>
            </Dialog>
            {actions}
          </div>
        )}
      </div>
    </ChatCard>
  );
}

function useApprovalCopy(
  deviceName: string | undefined,
  scope: ReturnType<typeof remoteApprovalScope>,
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
  return { title: group ? group + " · " + title : title, description };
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
  const { title, description } = useApprovalCopy(
    device?.displayName,
    statusData?.scope,
  );
  if (cancelled) {
    return null;
  }
  const status = (
    <RemoteDeviceApprovalStatus
      granted={allowed}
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
