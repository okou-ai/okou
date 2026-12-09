import type { ReactNode, Ref } from "react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Lock, Trash2 } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Input,
} from "@okouai/ui";
import {
  mountPrivateNetworkSettingsCredentials$,
  mountPrivateNetworkSettingsForm$,
  privateNetworkSettingsExit$,
  privateNetworkSettingsStatus$,
  requestPrivateNetworkSettingsExit$,
  cancelPrivateNetworkSettingsExit$,
  discardPrivateNetworkSettings$,
} from "../../signals/private-network-settings.ts";
import { privateNetworkHostCount } from "../../lib/private-network-references.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { PrivateNetworkResource } from "./remote-network-actions.tsx";
import { RemoteDialogFooter } from "./remote-form-footer.tsx";
import { RemoteNetworkScopeField } from "./remote-network-scope.tsx";
import { useRemoteNetworkGuidePage } from "./remote-network-help.tsx";
import { RemoteNetworkConnections } from "./remote-network-summary.tsx";

function useClosePrivateNetworkSettings() {
  const request = useSet(requestPrivateNetworkSettingsExit$);
  const signal = useGet(pageSignal$);
  return () => {
    detach(request({ type: "close" }, signal), Reason.DomCallback);
  };
}

export function PrivateNetworkCredentials({
  replacing,
  onReplace,
  children,
}: {
  readonly replacing: boolean;
  readonly onReplace: (replace: boolean) => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountPrivateNetworkSettingsCredentials$);
  return (
    <section className="grid gap-2">
      <h3 className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.remoteControlSetup.networkCredentials;
        })}
      </h3>
      <div className="overflow-hidden rounded-xl border border-divider bg-gray-50">
        <div className="flex items-center justify-between gap-3 px-3.5 py-2.5">
          <div className="flex min-w-0 items-center gap-2 text-sm text-foreground">
            <Lock
              size={14}
              className="shrink-0 text-muted-foreground"
              aria-hidden
            />
            <span className="truncate">
              {t(($) => {
                return $.remoteControlSetup.securelySaved;
              })}
            </span>
          </div>
          <Button
            type="button"
            variant="quiet"
            size="xs"
            className="text-brand-text hover:text-brand-text"
            onClick={() => {
              return onReplace(!replacing);
            }}
          >
            {t(($) => {
              return replacing
                ? $.privateNetworkSettings.cancelReplacement
                : $.privateNetworkSettings.replace;
            })}
          </Button>
        </div>
        {replacing && (
          <div
            ref={mount}
            className="grid gap-4 border-t border-divider bg-card p-3.5"
          >
            {children}
          </div>
        )}
      </div>
    </section>
  );
}

export function PrivateNetworkSettingsFooter({
  resource,
  busy,
  disabled,
}: {
  readonly resource: PrivateNetworkResource;
  readonly busy: boolean;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const status = useGet(privateNetworkSettingsStatus$);
  const request = useSet(requestPrivateNetworkSettingsExit$);
  const signal = useGet(pageSignal$);
  const close = useClosePrivateNetworkSettings();
  const hasConnectors =
    resource.kind === "cloudflare" &&
    Boolean(resource.config.customConnectors?.length);
  const inUse = privateNetworkHostCount(resource.config) > 0 || hasConnectors;
  const inUseReason = inUse
    ? t(($) => {
        return hasConnectors ? $.cloudflareAccess.inUse : $.vnc.native.inUse;
      })
    : undefined;
  return (
    <>
      <div className="grid shrink-0 gap-2">
        <RemoteDialogFooter>
          <Button
            type="button"
            variant="quiet"
            className="mr-auto -ml-2 px-2 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
            disabled={busy || inUse}
            aria-description={inUseReason}
            onClick={() => {
              detach(
                request(
                  resource.kind === "tailscale"
                    ? {
                        type: "delete",
                        provider: "tailscale",
                        config: resource.config,
                      }
                    : {
                        type: "delete",
                        provider: "cloudflare",
                        config: resource.config,
                      },
                  signal,
                ),
                Reason.DomCallback,
              );
            }}
          >
            <Trash2 size={14} aria-hidden />
            {t(($) => {
              return $.remoteControlSetup.deleteNetwork;
            })}
          </Button>
          <Button type="button" variant="quiet" disabled={busy} onClick={close}>
            {t(($) => {
              return $.cloudflareAccess.cancel;
            })}
          </Button>
          <Button
            type="submit"
            disabled={disabled || !status.dirty || !status.valid}
          >
            {t(($) => {
              return busy
                ? $.connectors.actions.saving
                : $.privateNetworkSettings.saveChanges;
            })}
          </Button>
        </RemoteDialogFooter>
        {inUseReason && (
          <p className="text-xs leading-5 text-muted-foreground">
            {inUseReason}
          </p>
        )}
      </div>
      <PrivateNetworkDiscardDialog />
    </>
  );
}

function PrivateNetworkDiscardDialog() {
  const { t } = useTranslation();
  const pending = useGet(privateNetworkSettingsExit$);
  const cancel = useSet(cancelPrivateNetworkSettingsExit$);
  const discard = useSet(discardPrivateNetworkSettings$);
  const signal = useGet(pageSignal$);
  return (
    <Dialog
      open={Boolean(pending)}
      onOpenChange={(open) => {
        if (!open) {
          cancel();
        }
      }}
    >
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.privateNetworkSettings.discardTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.privateNetworkSettings.discardDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <RemoteDialogFooter>
          <Button type="button" variant="quiet" onClick={cancel}>
            {t(($) => {
              return $.remoteNetworkScope.keepEditing;
            })}
          </Button>
          <Button
            type="button"
            variant="destructive"
            onClick={() => {
              detach(discard(signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.privateNetworkSettings.discard;
            })}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function PrivateNetworkReadOnlyFields({
  resource,
}: {
  readonly resource: PrivateNetworkResource;
}) {
  const { t } = useTranslation();
  return (
    <DialogBody className="-m-1 grid gap-6 p-1">
      <label className="grid gap-2 text-sm font-medium">
        {t(($) => {
          return $.remoteNetworkScope.networkName;
        })}
        <Input value={resource.config.name} readOnly />
      </label>
      <RemoteNetworkScopeField
        provider={resource.kind}
        config={resource.config}
        disabled
        standard
      />
      <div className="grid gap-2 text-sm">
        <h3 className="font-medium text-foreground">
          {t(($) => {
            return $.remoteControlSetup.networkCredentials;
          })}
        </h3>
        <div className="flex items-center gap-2 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-foreground">
          <Lock
            size={14}
            className="shrink-0 text-muted-foreground"
            aria-hidden
          />
          <span>
            {t(($) => {
              return $.remoteControlSetup.securelySaved;
            })}
          </span>
        </div>
      </div>
      {resource.kind === "tailscale" && (
        <label className="grid gap-2 text-sm font-medium">
          {t(($) => {
            return $.remoteControlSetup.allowedTags;
          })}
          <Input value={resource.config.tags.join(", ")} readOnly />
        </label>
      )}
      <RemoteNetworkConnections config={resource.config} standard />
    </DialogBody>
  );
}

export function usePrivateNetworkForm({
  provider,
  dialog,
  standard,
  inline,
  onCancel,
  close,
  mount,
  title,
  description,
}: {
  readonly provider: "cloudflare" | "tailscale";
  readonly dialog:
    | { readonly kind: string; readonly config: { readonly id: string } | null }
    | null
    | undefined;
  readonly standard: boolean;
  readonly inline: boolean;
  readonly onCancel?: () => void;
  readonly close: () => void;
  readonly mount: Ref<HTMLFormElement>;
  readonly title: ReactNode;
  readonly description: ReactNode;
}) {
  const { t } = useTranslation();
  const mountSettings = useSet(mountPrivateNetworkSettingsForm$);
  const closeSettings = useClosePrivateNetworkSettings();
  const guide = useRemoteNetworkGuidePage(provider);
  const settings =
    standard && dialog?.kind === "edit" && Boolean(dialog.config);
  const hidden = !settings && Boolean(guide);
  return {
    settings,
    dismiss: settings ? closeSettings : (onCancel ?? close),
    frame: {
      wide: inline && !settings,
      entry: settings ? undefined : guide,
      title: settings
        ? t(($) => {
            return $.remoteControlSetup.networkSettings;
          })
        : title,
      description: settings
        ? t(($) => {
            return provider === "tailscale"
              ? $.tailscale.title
              : $.cloudflareAccess.title;
          })
        : description,
    },
    form: {
      ref: settings ? mountSettings : mount,
      hidden,
      className: hidden
        ? "hidden"
        : "flex min-h-0 min-w-0 flex-1 flex-col gap-4",
    },
    bodyClassName: settings ? "-m-1 grid gap-6 p-1" : "-m-1 grid gap-4 p-1",
  };
}
