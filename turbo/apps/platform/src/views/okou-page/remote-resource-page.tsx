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
  const { sshEdit, vncEdit } = useRemoteResourceEditing();
  const data =
    resource?.kind === "ssh"
      ? ssh
      : resource?.kind === "vnc"
        ? vnc
        : resource?.kind === "tailscale"
          ? tailscale
          : access;
  return { resource, sshEdit, vncEdit, data, admin };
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
  const { resource, sshEdit, vncEdit, data, admin } = useRemoteResourceState();
  if (!resource) {
    return null;
  }
  if (data.state !== "hasData" && !sshEdit && !vncEdit) {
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
      {sshHost && !sshEdit && <SshHostCard connection={sshHost} />}
      {vncHost && !vncEdit && <VncHostCard connection={vncHost} />}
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
      {!sshHost && !vncHost && !ts && !cf && !sshEdit && !vncEdit && (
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
  const { sshEdit, vncEdit } = useRemoteResourceEditing();
  return (
    <>
      <RemoteResourceDetails />
      <SshDialog inline={sshEdit} />
      <VncDialog inline={vncEdit} />
      <TailscaleDialog />
      <CloudflareAccessDialog />
      <CloudflareAccessDeletionDialog />
    </>
  );
}
export function RemoteResourcePage() {
  const returnToNetwork = useGet(searchParams$).has("returnNetwork");
  const devicesEnabled = useLastResolved(remoteDevicesEnabled$);
  const mountRemote = useSet(mountRemoteControlPanel$);
  const mountAction = useSet(mountDeviceConnectionAction$);
  const { t } = useTranslation();
  const resource = useGet(remoteResource$);
  const close = useSet(closeRemoteResource$);
  const sessionKey = useGet(authenticatedSessionKey$);
  if (!sessionKey || !resource) {
    return null;
  }
  const network =
    resource.kind === "tailscale" || resource.kind === "cloudflare";
  return (
    <RemoteEditorFrame
      key={`${sessionKey}:${resource.kind}:${resource.id}`}
      title={t(($) => {
        return network
          ? $.remoteControlSetup.networkSettings
          : $.remoteControlSetup.connectionDetails;
      })}
      onClose={close}
    >
      <div ref={devicesEnabled && !network ? mountRemote : undefined}>
        <RemoteResourceContent />
      </div>
      <div
        ref={mountAction}
        className="flex flex-wrap items-center justify-between gap-2"
      >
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
