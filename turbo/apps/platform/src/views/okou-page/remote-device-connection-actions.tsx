import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  RemoteActionsMenu,
  RemoteDeleteMenuItem,
} from "./remote-actions-menu.tsx";
import { pageSignal$ } from "../../signals/page-signal.ts";
import type { RemoteConnectionEditor } from "../../signals/remote-resource-detail.ts";
import { openSshDialog$ } from "../../signals/ssh.ts";
import { openVncDialog$ } from "../../signals/vnc.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function RemoteConnectionFooterActions({
  resource,
  disabled = false,
}: {
  readonly resource: RemoteConnectionEditor;
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
  return (
    <div className="mr-auto -ml-2 flex flex-wrap items-center gap-1">
      <Button
        type="button"
        variant="quiet"
        size="sm"
        disabled={disabled}
        className="px-2 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
        onClick={() => {
          detach(
            resource.kind === "ssh"
              ? ssh("delete", resource.connection, signal)
              : vnc("delete", resource.connection, signal),
            Reason.DomCallback,
          );
        }}
      >
        <Trash2 size={14} aria-hidden />
        {t("remoteControlSetup.deleteConnection")}
      </Button>
    </div>
  );
}

export function RemoteResourceConnectionMenu({
  resource,
  disabled = false,
}: {
  readonly resource: RemoteConnectionEditor;
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
  const { kind, connection } = resource;
  return (
    <RemoteActionsMenu
      name={connection.displayName}
      id={`remote-resource-options-${kind}-${connection.id}`}
    >
      <RemoteDeleteMenuItem
        label={t("remoteControlSetup.deleteConnection")}
        disabled={disabled}
        onClick={() => {
          detach(
            resource.kind === "ssh"
              ? ssh("delete", resource.connection, signal)
              : vnc("delete", resource.connection, signal),
            Reason.DomCallback,
          );
        }}
      />
    </RemoteActionsMenu>
  );
}
