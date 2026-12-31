import { standaloneTerminal } from "../../signals/remote-terminal.ts";
import { PanelBody, PanelTitle, Button } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { useDeviceAccessTime } from "./device-access-expiry.tsx";
import { confirmMacViewer$ } from "../../signals/remote-desktop.ts";
import { thisMac$ } from "../../signals/desktop-computer.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { getNodeCapabilities } from "./remote-node-actions.tsx";

// A URL from another person must not start a shell. Require a user gesture.
export function MacViewerPrompt({
  connectionId,
  action,
  onConfirm,
  onClose,
}: {
  readonly connectionId: string;
  readonly action: "desktop" | "terminal";
  readonly onConfirm?: () => void;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const open = useSet(confirmMacViewer$);
  const sessionId = useGet(standaloneTerminal.sessionId$);
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
  const connection = device?.connections.find((c) => {
    return c.id === connectionId;
  });
  const available =
    getNodeCapabilities(device, connection, useDeviceAccessTime(), mac)[
      action
    ] &&
    (action !== "terminal" ||
      onConfirm ||
      !sessionId ||
      mac?.supportsTerminalSession);
  return (
    <PanelBody contentClassName="flex flex-col items-center justify-center gap-3 p-5">
      <PanelTitle className="max-w-full text-base">
        {device?.displayName}
      </PanelTitle>
      {available ? (
        <Button
          onClick={() => {
            if (onConfirm) {
              onConfirm();
            } else {
              open(
                action,
                connectionId,
                action === "terminal" ? sessionId : undefined,
              );
            }
          }}
        >
          {t(($) => {
            return action === "desktop"
              ? $.thisMac.openDesktop
              : $.thisMac.openTerminal;
          })}
        </Button>
      ) : (
        devices &&
        mac && (
          <p>
            {t(($) => {
              return $.remoteControlSetup.resourceUnavailable;
            })}
          </p>
        )
      )}
      <Button variant="quiet" onClick={onClose}>
        {t(($) => {
          return $.chat.workspace.back;
        })}
      </Button>
    </PanelBody>
  );
}
