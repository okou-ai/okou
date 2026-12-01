import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { mountRemoteControlPanel$ } from "../../signals/remote-management-realtime.ts";
import { searchParams$ } from "../../signals/route.ts";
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
import { ArrowLeft } from "lucide-react";
import { Button, LoadErrorRow } from "@okouai/ui";
import {
  remoteResource$,
  closeRemoteResource$,
  mountDeviceConnectionAction$,
  remoteNetworkPage$,
  closeRemoteNetworkPage$,
  saveRemoteTailscale$,
  saveRemoteCloudflare$,
} from "../../signals/remote-resource-detail.ts";
import { sshConnections$, sshDialog$ } from "../../signals/ssh.ts";
import { vncConnections$, vncDialog$ } from "../../signals/vnc.ts";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { SelectedRemoteDevice } from "./remote-device-directory.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { RemoteResourceMove } from "./remote-device-connection-actions.tsx";
import { SshHostCard, SshDialog } from "./ssh-management.tsx";
import { VncHostCard } from "./vnc-management.tsx";
import { VncDialog } from "./vnc-dialog.tsx";
import { TailscaleSection, TailscaleDialog } from "./tailscale-management.tsx";
import {
  CloudflareAccessSection,
  CloudflareAccessDialog,
  CloudflareAccessDeletionDialog,
} from "./cloudflare-access.tsx";
import { NetworkProviderPicker } from "./remote-network-picker.tsx";

function useRemoteResourceRecords() {
  const resource = useGet(remoteResource$);
  const ssh = useLastLoadable(sshConnections$);
  const vnc = useLastLoadable(vncConnections$);
  const tailscale = useLastLoadable(tailscaleConfigs$);
  const access = useLastLoadable(cloudflareAccessConfigs$);
  const sshHost =
    ssh.state === "hasData"
      ? ssh.data?.find((host) => {
          return resource?.kind === "ssh" && host.id === resource?.id;
        })
      : null;
  const vncHost =
    vnc.state === "hasData"
      ? vnc.data?.find((host) => {
          return resource?.kind === "vnc" && host.id === resource?.id;
        })
      : null;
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
  return { sshHost, vncHost, ts, cf };
}

function useRemoteResourceEditing() {
  const sessionKey = useGet(authenticatedSessionKey$);
  const sshDialog = useLastResolved(sshDialog$);
  const vncDialog = useLastResolved(vncDialog$);
  const sshEdit =
    sshDialog?.sessionKey === sessionKey && sshDialog?.kind === "edit";
  const vncEdit =
    vncDialog?.sessionKey === sessionKey && vncDialog?.kind === "edit";
  return { sshEdit, vncEdit };
}

function useRemoteResourceState() {
  const resource = useGet(remoteResource$);
  const ssh = useLastLoadable(sshConnections$);
  const vnc = useLastLoadable(vncConnections$);
  const tailscale = useLastLoadable(tailscaleConfigs$);
  const access = useLastLoadable(cloudflareAccessConfigs$);
  const admin = useLoadable(isOrgAdmin$);
  const data =
    resource?.kind === "ssh"
      ? ssh
      : resource?.kind === "vnc"
        ? vnc
        : resource?.kind === "tailscale"
          ? tailscale
          : access;
  return { resource, data, admin };
}

function RemoteResourceLoadError() {
  const { t } = useTranslation();
  const resource = useGet(remoteResource$);
  return (
    <LoadErrorRow
      message={t(($) => {
        return resource?.kind === "ssh"
          ? $.ssh.loadFailed
          : resource?.kind === "vnc"
            ? $.vnc.loadFailed
            : resource?.kind === "tailscale"
              ? $.tailscale.loadFailed
              : $.cloudflareAccess.loadFailed;
      })}
    />
  );
}

function RemoteResourceDetails() {
  const records = useRemoteResourceRecords();
  const { t } = useTranslation();
  const { resource, data, admin } = useRemoteResourceState();
  if (!resource) {
    return null;
  }
  if (data.state !== "hasData") {
    if (data.state === "hasError") {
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
  const { sshHost, vncHost, ts, cf } = records;
  const canManageOrg = admin.state === "hasData" && admin.data;
  return (
    <>
      {sshHost && <SshHostCard connection={sshHost} />}
      {vncHost && <VncHostCard connection={vncHost} />}
      {ts && (
        <TailscaleSection
          scope={ts.scope}
          configs={[ts]}
          admin={canManageOrg}
        />
      )}
      {cf && (
        <CloudflareAccessSection
          scope={cf.scope}
          configs={[cf]}
          canManage={cf.scope === "personal" || canManageOrg}
        />
      )}
      {!sshHost && !vncHost && !ts && !cf && (
        <p role="status">
          {t(($) => {
            return $.remoteControlSetup.resourceUnavailable;
          })}
        </p>
      )}
    </>
  );
}

function RemoteResourceContent() {
  return (
    <>
      <RemoteResourceDetails />
      <SshDialog />
      <VncDialog />
      <TailscaleDialog />
      <CloudflareAccessDialog />
      <CloudflareAccessDeletionDialog />
    </>
  );
}
function RemoteResourceSummary() {
  const returnToNetwork = useGet(searchParams$).has("returnNetwork");
  const { t } = useTranslation();
  const resource = useGet(remoteResource$);
  const close = useSet(closeRemoteResource$);
  if (!resource) {
    return null;
  }
  const network =
    resource.kind === "tailscale" || resource.kind === "cloudflare";
  return (
    <RemoteEditorFrame
      title={t(($) => {
        return network
          ? $.remoteControlSetup.networkSettings
          : $.remoteControlSetup.connectionDetails;
      })}
      onClose={close}
    >
      <RemoteResourceContent />
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Button size="sm" variant="quiet" onClick={close}>
          <ArrowLeft size={14} aria-hidden />
          {t(($) => {
            return network || returnToNetwork
              ? $.remoteControlSetup.backToNetworks
              : $.remoteControlSetup.backToConnections;
          })}
        </Button>
        {(resource.kind === "ssh" || resource.kind === "vnc") && (
          <RemoteResourceMove connectionId={resource.id} kind={resource.kind} />
        )}
      </div>
    </RemoteEditorFrame>
  );
}

export function RemoteResourcePage() {
  const resource = useGet(remoteResource$);
  const sessionKey = useGet(authenticatedSessionKey$);
  const devicesEnabled = useLastResolved(remoteDevicesEnabled$);
  const mountRemote = useSet(mountRemoteControlPanel$);
  const mountAction = useSet(mountDeviceConnectionAction$);
  const { sshEdit, vncEdit } = useRemoteResourceEditing();
  if (!sessionKey || !resource) {
    return null;
  }
  const { kind, id } = resource;
  if (kind === "desktop" || kind === "ios") {
    return devicesEnabled ? (
      <SelectedRemoteDevice connection={{ kind, id }} />
    ) : null;
  }
  const connection = kind === "ssh" || kind === "vnc";
  return (
    <div
      className="contents"
      key={`${sessionKey}:${kind}:${id}`}
      ref={devicesEnabled && connection ? mountRemote : undefined}
    >
      <div className="contents" ref={mountAction}>
        {kind === "ssh" && sshEdit ? (
          <SshDialog inline />
        ) : kind === "vnc" && vncEdit ? (
          <VncDialog inline />
        ) : (
          <RemoteResourceSummary />
        )}
      </div>
    </div>
  );
}

export function RemoteNetworkPage() {
  const { t } = useTranslation();
  const page = useGet(remoteNetworkPage$);
  const initialization = useLoadable(remoteNetworkInitialization$);
  const close = useSet(closeRemoteNetworkPage$);
  if (initialization.state !== "hasData") {
    return (
      <RemoteEditorFrame
        title={t(($) => {
          return $.remoteControlSetup.networkSettings;
        })}
        onClose={close}
      >
        {initialization.state === "hasError" ? (
          <p role="alert">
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
        <Button
          variant="quiet"
          size="sm"
          className="self-start"
          onClick={close}
        >
          <ArrowLeft size={14} aria-hidden />
          {t(($) => {
            return $.remoteControlSetup.back;
          })}
        </Button>
      </RemoteEditorFrame>
    );
  }
  if (page === "provider") {
    return <NetworkProviderPicker />;
  }
  return page === "tailscale" ? (
    <TailscaleDialog
      inline
      onCancel={close}
      saveAction={saveRemoteTailscale$}
    />
  ) : (
    <CloudflareAccessDialog
      inline
      onCancel={close}
      saveAction={saveRemoteCloudflare$}
    />
  );
}
