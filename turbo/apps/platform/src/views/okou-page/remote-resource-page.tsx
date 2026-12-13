import {
  privateNetworkSettingsEnabled$,
  closePrivateNetworkConnection$,
  backPrivateNetworkConnection$,
  cancelPrivateNetworkDeletion$,
  savePrivateNetworkCloudflare$,
  deletePrivateNetworkCloudflare$,
  savePrivateNetworkTailscale$,
} from "../../signals/private-network-settings.ts";
import { PrivateNetworkReadOnlyFields } from "./private-network-settings.tsx";
import { searchParams$ } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { remoteNetworkLocation$ } from "../../signals/remote-network-location.ts";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { remoteDevicesEnabled$ } from "../../signals/remote-devices.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { remoteNetworkInitialization$ } from "../../signals/remote-network-page-setup.ts";
import {
  useLastLoadable,
  useLastResolved,
  useGet,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { DialogBody, LoadErrorRow } from "@okouai/ui";
import {
  remoteResource$,
  closeRemoteResource$,
  remoteNetworkPage$,
  closeRemoteNetworkPage$,
  backRemoteNetworkPage$,
  saveRemoteTailscale$,
  saveRemoteCloudflare$,
} from "../../signals/remote-resource-detail.ts";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { SelectedRemoteDevice } from "./remote-device-directory.tsx";
import { RemoteBackButton, RemoteDialogFooter } from "./remote-form-footer.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import {
  NetworkEditButton,
  type PrivateNetworkResource,
} from "./remote-network-actions.tsx";
import { RemoteNetworkSummary } from "./remote-network-summary.tsx";
import { TailscaleDialog } from "./tailscale-management.tsx";
import {
  CloudflareAccessDialog,
  CloudflareAccessDeletionDialog,
} from "./cloudflare-access.tsx";
import { NetworkProviderPicker } from "./remote-network-picker.tsx";

function useRemoteResourceRecords() {
  const resource = useGet(remoteResource$);
  const tailscale = useLastLoadable(tailscaleConfigs$);
  const access = useLastLoadable(cloudflareAccessConfigs$);
  const ts =
    tailscale.state === "hasData"
      ? tailscale.data?.find((config) => {
          return resource?.kind === "tailscale" && config.id === resource?.id;
        })
      : null;
  const cf =
    access.state === "hasData"
      ? access.data?.find((config) => {
          return resource?.kind === "cloudflare" && config.id === resource?.id;
        })
      : null;
  const network: PrivateNetworkResource | null = ts
    ? { kind: "tailscale", config: ts }
    : cf
      ? { kind: "cloudflare", config: cf }
      : null;
  const state = resource?.kind === "tailscale" ? tailscale.state : access.state;
  return { resource, state, network };
}

function RemoteResourceLoadError() {
  const { t } = useTranslation();
  const resource = useGet(remoteResource$);
  return (
    <LoadErrorRow
      message={t(($) => {
        return resource?.kind === "tailscale"
          ? $.tailscale.loadFailed
          : $.cloudflareAccess.loadFailed;
      })}
    />
  );
}

function RemoteResourceDetails({
  network,
  state,
  canManage,
}: ReturnType<typeof useRemoteResourceRecords> & {
  readonly canManage: boolean;
}) {
  const { t } = useTranslation();
  if (state !== "hasData") {
    if (state === "hasError") {
      return <RemoteResourceLoadError />;
    }
    return (
      <LoadingSkeleton
        label={t(($) => {
          return $.remoteControlSetup.loading;
        })}
        variant="fields"
        count={2}
      />
    );
  }
  return (
    <>
      {network && (
        <RemoteNetworkSummary resource={network} canManage={canManage} />
      )}
      {!network && (
        <p role="status">
          {t(($) => {
            return $.remoteControlSetup.resourceUnavailable;
          })}
        </p>
      )}
    </>
  );
}

function RemoteResourceSummary() {
  const records = useRemoteResourceRecords();
  const standard = useLastResolved(privateNetworkSettingsEnabled$);
  const backConnection = useSet(backPrivateNetworkConnection$);
  const signal = useGet(pageSignal$);
  const dismissConnection = useSet(closePrivateNetworkConnection$);
  const returnNetwork = useGet(searchParams$).has("returnNetwork");
  const { t } = useTranslation();
  const { resource, network } = records;
  const admin = useLoadable(isOrgAdmin$);
  const canManage =
    network?.config.scope === "personal" ||
    (admin.state === "hasData" && admin.data);
  const close = useSet(closeRemoteResource$);
  if (!resource) {
    return null;
  }
  if (standard && network && canManage) {
    return (
      <RemoteEditorFrame
        formLayout
        title={t(($) => {
          return $.remoteControlSetup.networkSettings;
        })}
        onClose={close}
      >
        <DialogBody>
          <LoadingSkeleton
            variant="fields"
            count={2}
            label={t(($) => {
              return $.remoteControlSetup.loading;
            })}
          />
        </DialogBody>
      </RemoteEditorFrame>
    );
  }
  if (standard && network) {
    return (
      <RemoteEditorFrame
        formLayout
        title={t(($) => {
          return $.remoteControlSetup.networkSettings;
        })}
        description={t(($) => {
          return network.kind === "tailscale"
            ? $.tailscale.title
            : $.cloudflareAccess.title;
        })}
        onClose={close}
      >
        <PrivateNetworkReadOnlyFields resource={network} />
      </RemoteEditorFrame>
    );
  }
  return (
    <RemoteEditorFrame
      formLayout
      title={t(($) => {
        return $.remoteControlSetup.networkSettings;
      })}
      onClose={standard && returnNetwork ? dismissConnection : close}
    >
      <DialogBody>
        <RemoteResourceDetails {...records} canManage={canManage} />
      </DialogBody>
      <RemoteDialogFooter>
        <RemoteBackButton
          onClick={
            standard && returnNetwork
              ? () => {
                  detach(backConnection(signal), Reason.DomCallback);
                }
              : close
          }
        />
        {network && canManage && <NetworkEditButton resource={network} />}
      </RemoteDialogFooter>
      <TailscaleDialog />
      <CloudflareAccessDialog />
      <CloudflareAccessDeletionDialog />
    </RemoteEditorFrame>
  );
}

export function RemoteResourcePage() {
  const resource = useGet(remoteResource$);
  const sessionKey = useGet(authenticatedSessionKey$);
  const devicesEnabled = useLastResolved(remoteDevicesEnabled$);
  if (!sessionKey || !resource) {
    return null;
  }
  const { kind, id } = resource;
  if (kind === "desktop" || kind === "ios") {
    return devicesEnabled ? (
      <SelectedRemoteDevice connection={{ kind, id }} />
    ) : null;
  }
  return <RemoteResourceSummary key={sessionKey} />;
}

export function RemoteNetworkPage() {
  const { t } = useTranslation();
  const page = useGet(remoteNetworkPage$);
  const location = useGet(remoteNetworkLocation$);
  const parent = useGet(remoteResource$);
  const initialization = useLoadable(remoteNetworkInitialization$);
  const close = useSet(closeRemoteNetworkPage$);
  const dismissSettings = useSet(closeRemoteResource$);
  const back = useSet(backRemoteNetworkPage$);
  const cancelDeletion = useSet(cancelPrivateNetworkDeletion$);
  const signal = useGet(pageSignal$);
  const enabled = useLastResolved(privateNetworkSettingsEnabled$);
  const standard = Boolean(enabled && location?.id);
  const cancelSettingsDeletion = () => {
    detach(cancelDeletion(signal), Reason.DomCallback);
  };
  const nested = !location?.id || Boolean(parent);
  if (initialization.state !== "hasData") {
    return (
      <RemoteEditorFrame
        formLayout
        title={t(($) => {
          return $.remoteControlSetup.networkSettings;
        })}
        onClose={standard ? dismissSettings : close}
      >
        <DialogBody>
          {initialization.state === "hasError" ? (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.remoteControlSetup.failedLoad;
              })}
            </p>
          ) : (
            <LoadingSkeleton
              variant="fields"
              count={2}
              label={t(($) => {
                return $.remoteControlSetup.loading;
              })}
            />
          )}
        </DialogBody>
        {!standard && (
          <RemoteDialogFooter>
            <RemoteBackButton onClick={back} />
          </RemoteDialogFooter>
        )}
      </RemoteEditorFrame>
    );
  }
  if (page === "provider") {
    return <NetworkProviderPicker />;
  }
  return page === "tailscale" ? (
    <TailscaleDialog
      inline
      standard={standard}
      onCancel={standard ? cancelSettingsDeletion : close}
      onBack={standard ? cancelSettingsDeletion : nested ? back : undefined}
      saveAction={
        standard ? savePrivateNetworkTailscale$ : saveRemoteTailscale$
      }
    />
  ) : (
    <>
      <CloudflareAccessDialog
        inline
        standard={standard}
        onCancel={standard ? cancelSettingsDeletion : close}
        onBack={standard ? cancelSettingsDeletion : nested ? back : undefined}
        saveAction={
          standard ? savePrivateNetworkCloudflare$ : saveRemoteCloudflare$
        }
      />
      <CloudflareAccessDeletionDialog
        confirmAction={standard ? deletePrivateNetworkCloudflare$ : undefined}
      />
    </>
  );
}
