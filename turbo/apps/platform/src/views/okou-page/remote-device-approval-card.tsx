import {
  accessDurations,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import type {
  RemoteDeviceConnectionKind,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { remoteApprovalScope } from "@okouai/api-contracts/validators/remote-device-approval";
import {
  serviceGroupLabel,
  serviceLabel,
} from "./remote-service-permissions.tsx";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Skeleton,
} from "@okouai/ui";
import {
  type Loadable,
  useGet,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Laptop, Smartphone } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  closeRemoteDeviceApprovalLink$,
  mountRemoteDeviceApprovalLink$,
  remoteDeviceApprovalLink$,
  remoteDeviceApprovalLinkSignals$,
  type ApprovalStep,
  type RemoteDeviceApprovalSignals,
} from "../../signals/chat-page/remote-device-approval-block.ts";
import { mountRemoteHostStatus$ } from "../../signals/remote-devices.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { AllowDurationButton } from "./components/allow-duration.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardFacts,
} from "./components/chat-action-card.tsx";
import { PermissionResult } from "./components/permission-card.tsx";

function useApprovalError(
  unavailable: boolean,
  failure: "continuation" | "save" | null,
) {
  const { t } = useTranslation();
  if (failure) {
    return t(($) => {
      return failure === "continuation"
        ? $.remoteDevices.continuationFailed
        : $.remoteDevices.saveFailed;
    });
  }
  return unavailable
    ? t(($) => {
        return $.remoteDevices.unavailable;
      })
    : null;
}

function RemoteDeviceApprovalActions({
  signals,
  step,
  pending,
  presentation,
  onCancel,
  onConfirm,
}: {
  readonly signals: RemoteDeviceApprovalSignals;
  readonly step: ApprovalStep;
  readonly pending: boolean;
  readonly presentation: "inline" | "dialog";
  readonly onCancel: () => void;
  readonly onConfirm: (duration: ComputerAccessDuration) => void;
}) {
  const { t } = useTranslation();
  const duration = useGet(signals.duration$);
  const status = useLastResolved(signals.status$);
  const choices = accessDurations(status?.device?.accessDurations);
  if (step !== "save") {
    return (
      <Button
        onClick={() => {
          onConfirm(duration);
        }}
      >
        {t(($) => {
          return step === "retry"
            ? $.remoteDevices.retry
            : $.remoteDevices.continueTask;
        })}
      </Button>
    );
  }
  return (
    <>
      <Button
        variant={presentation === "inline" ? "quiet" : "neutral"}
        className={presentation === "inline" ? "px-2" : undefined}
        disabled={pending}
        onClick={onCancel}
      >
        {t(($) => {
          return $.remoteDevices.cancel;
        })}
      </Button>
      <AllowDurationButton
        options={status?.scope ? choices : [duration]}
        value={duration}
        disabled={pending}
        pending={pending}
        allow={onConfirm}
      />
    </>
  );
}

function RemoteDeviceApprovalLayout({
  presentation,
  kind,
  summaryTitle,
  granted,
  title,
  reason,
  scope,
  refreshing,
  showSkeleton,
  busy,
  error,
  actions,
}: {
  readonly presentation: "inline" | "dialog";
  readonly kind?: RemoteDeviceConnectionKind;
  readonly summaryTitle: string;
  readonly granted: boolean;
  readonly title: string;
  readonly reason: string;
  readonly scope?: string;
  readonly refreshing: boolean;
  readonly showSkeleton: boolean;
  readonly busy: boolean;
  readonly error: string | null;
  readonly actions: ReactNode;
}) {
  const { t } = useTranslation();
  // While the task still has to be continued, the button takes the result's
  // place, so the second line says access is already there.
  const outstanding =
    granted &&
    actions &&
    t(($) => {
      return $.chat.permissions.allowed;
    });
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
              return $.chat.permissions.allowed;
            })}
          </p>
        )}
        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}
      </div>
      {actions && <DialogFooter>{actions}</DialogFooter>}
    </>
  );
  if (presentation === "dialog") {
    return detail;
  }
  return (
    <ChatActionCard data-testid="remote-device-approval-card">
      <ChatActionCardBody
        aria-busy={busy}
        icon={
          kind === "android" ? (
            <Smartphone size={22} aria-hidden />
          ) : (
            <Laptop size={22} aria-hidden />
          )
        }
        title={
          showSkeleton ? (
            <Skeleton className="h-5 w-48 max-w-full" />
          ) : (
            summaryTitle
          )
        }
        description={
          <ChatActionCardFacts facts={[outstanding, scope, reason]} />
        }
        details={
          <>
            {scope && <p className="font-medium">{scope}</p>}
            <p className="whitespace-pre-wrap text-muted-foreground">
              {reason}
            </p>
          </>
        }
        error={error}
      >
        {actions ||
          (granted && (
            <PermissionResult allowed>
              {t(($) => {
                return $.chat.permissions.allowed;
              })}
            </PermissionResult>
          ))}
      </ChatActionCardBody>
    </ChatActionCard>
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
  const group = scope ? serviceGroupLabel(scope.target) : undefined;
  const description = scope?.services
    .map(({ service }) => {
      return serviceLabel(service);
    })
    .join(" · ");
  if (granted && deviceName) {
    return { title: deviceName, summaryTitle: title, description };
  }
  return scope?.target === "forward"
    ? { title, summaryTitle: title, description: `${group} · ${description}` }
    : {
        title: group ? group + " · " + title : title,
        summaryTitle: title,
        description,
      };
}

function approvalDeviceKind(device: RemoteDirectoryDevice | undefined) {
  return device?.connections[0]?.kind;
}

function approvalStep(
  hasDevice: boolean,
  allowed: boolean,
  continuation: Loadable<boolean>,
) {
  if (!allowed) {
    return hasDevice ? "save" : null;
  }
  if (continuation.state === "hasError") {
    return "retry";
  }
  return continuation.state === "hasData" && continuation.data
    ? "continuation"
    : null;
}

export function RemoteDeviceApprovalCard({
  signals,
  presentation = "inline",
}: {
  readonly signals: RemoteDeviceApprovalSignals;
  readonly presentation?: "inline" | "dialog";
}) {
  const monitor = useSet(mountRemoteHostStatus$);
  const load = useLoadable(signals.status$);
  const lastStatus = useLastResolved(signals.status$);
  const statusData = load.state === "hasData" ? load.data : lastStatus;
  const device = statusData?.device;
  const allowed = statusData?.allowed ?? false;
  const cancelled = useGet(signals.cancelled$);
  const loading = load.state === "loading";
  const signal = useViewSignal();
  const cancel = useSet(signals.cancel$);
  const [operation, confirm] = useLoadableSet(signals.confirm$);
  const pending = operation.state === "loading";
  const continuation = useLoadable(signals.needsContinuation$);
  const refreshing = loading || continuation.state === "loading";
  const errorTarget = useGet(signals.errorTarget$);
  const next = approvalStep(Boolean(device), allowed, continuation);
  const target = next === "retry" ? "continuation" : next;
  const { title, summaryTitle, description } = useApprovalCopy(
    device?.displayName,
    statusData?.scope,
    allowed,
  );
  const error = useApprovalError(
    !allowed && !device && !loading,
    operation.state === "hasError" && target === errorTarget ? target : null,
  );
  if (cancelled) {
    return null;
  }
  const actions = next && (next === "save" || !pending) && (
    <RemoteDeviceApprovalActions
      signals={signals}
      step={next}
      pending={pending}
      presentation={presentation}
      onCancel={cancel}
      onConfirm={(duration) => {
        detach(confirm(next, duration, signal), Reason.DomCallback);
      }}
    />
  );
  return (
    <>
      <span hidden ref={monitor} />
      <RemoteDeviceApprovalLayout
        presentation={presentation}
        kind={approvalDeviceKind(device)}
        title={title}
        summaryTitle={summaryTitle}
        granted={allowed}
        reason={signals.action.reason}
        scope={description}
        refreshing={refreshing}
        showSkeleton={loading && !device}
        busy={refreshing || pending}
        error={error}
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
            <RemoteDeviceApprovalCard signals={signals} presentation="dialog" />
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
