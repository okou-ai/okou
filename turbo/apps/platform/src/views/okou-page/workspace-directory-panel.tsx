import {
  relativeTimeFormat$,
  monthDayTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { formatRelativeTimestamp } from "../../i18n/format.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { WorkspaceDeviceControls } from "./workspace-device-controls.tsx";
import { Button, FullscreenPanel, PanelBody, Skeleton } from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { panelSearchParams$ } from "../../signals/route.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  directoryFullscreen$,
  toggleDirectoryFullscreen$,
  sharedThreadPreview$,
} from "../../signals/okou-page/workspace-directory-panel.ts";
import { useDeviceHost } from "./remote-device-directory.tsx";
import { useTogglePanelFullscreen } from "./use-panel-actions.ts";
import { openDirectoryResource$ } from "../../signals/okou-page/workspace-directory.ts";
import { WorkflowDetailPanel } from "../workflows-page/workflow-detail-page.tsx";
import { workflowPanelId$ } from "../../signals/workflows-page/workflows-signals.ts";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";

function Unavailable({ loading }: { readonly loading: boolean }) {
  const { t } = useTranslation();
  return loading ? (
    <Skeleton className="h-24 w-full rounded-xl" />
  ) : (
    <p role="status" className="text-sm text-muted-foreground">
      {t(($) => {
        return $.appShell.sidebar.workspace.unavailable;
      })}
    </p>
  );
}

function SharedThreadDetail() {
  const { t } = useTranslation();
  const preview = useLoadable(sharedThreadPreview$);
  if (preview.state !== "hasData" || !preview.data) {
    return <Unavailable loading={preview.state === "loading"} />;
  }
  return (
    <>
      <h2 className="text-xl font-semibold">{preview.data.title}</h2>
      <a
        href={
          "/share/threads/" + encodeURIComponent(preview.data.sharedThread.id)
        }
        target="_blank"
        rel="noopener noreferrer"
        className="text-sm text-link hover:underline"
      >
        {t(($) => {
          return $.appShell.sidebar.workspace.openInNewTab;
        })}
      </a>
    </>
  );
}

function DeviceDetail() {
  const { t } = useTranslation();
  const id = useGet(panelSearchParams$).get("pnl_deviceId");
  const devices = useLastLoadable(computerCatalog$);
  const device =
    devices.state === "hasData"
      ? devices.data.find((item) => {
          return item.id === id;
        })
      : undefined;
  const connection = device?.connections[0];
  const host = useDeviceHost(connection);
  const relative = useGet(relativeTimeFormat$);
  const date = useGet(monthDayTimeFormat$);
  const lastSeen = host?.lastSeenAt ?? connection?.lastSeenAt;
  const open = useSet(openDirectoryResource$);
  if (!device) {
    return <Unavailable loading={devices.state === "loading"} />;
  }
  return (
    <>
      <h2 className="text-xl font-semibold">{device.displayName}</h2>
      <WorkspaceDeviceControls
        key={device.id}
        device={device}
        connection={connection}
      />
      {connection && host?.status === "online" ? (
        <Button
          variant="outline"
          className="justify-self-start"
          onClick={() => {
            open({ type: "dashboard", connectionId: connection.id });
          }}
        >
          {t(($) => {
            return $.remoteDevices.dashboard;
          })}
        </Button>
      ) : (
        <>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return connection
                ? $.remoteDevices.offline
                : $.remoteDevices.noConnectionsHelp;
            })}
          </p>
          {lastSeen && (
            <p className="text-xs text-muted-foreground">
              {t(
                ($) => {
                  return $.remoteDevices.lastSeen;
                },
                { time: formatRelativeTimestamp(lastSeen, relative, date) },
              )}
            </p>
          )}
          {connection ? (
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return $.computers.reconnect;
              })}
            </p>
          ) : (
            !device.sharedWithMe && (
              <div>
                <AddNodeDialog />
              </div>
            )
          )}
        </>
      )}
    </>
  );
}

export function DirectoryPanel({
  type,
  onClose,
}: {
  readonly type: "device" | "sharedThread" | "skill";
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const fullscreen = useGet(directoryFullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(toggleDirectoryFullscreen$);
  const workflowId = useGet(workflowPanelId$);
  const label = t(($) => {
    if (type === "skill") {
      return $.workflows.common.workflow;
    }
    return type === "device"
      ? $.computers.devices
      : $.appShell.sidebar.navigation.artifacts;
  });
  return (
    <FullscreenPanel
      aria-label={label}
      fullscreen={fullscreen}
      onExitFullscreen={toggleFullscreen}
    >
      <ThreadPanelHeader
        title={label}
        fullscreen={fullscreen}
        onToggleFullscreen={toggleFullscreen}
        onClose={onClose}
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      />
      {type === "skill" ? (
        <WorkflowDetailPanel key={workflowId} />
      ) : (
        <PanelBody>
          <div className="mx-auto grid max-w-xl gap-4 px-6 py-7">
            {type === "device" ? <DeviceDetail /> : <SharedThreadDetail />}
          </div>
        </PanelBody>
      )}
    </FullscreenPanel>
  );
}
