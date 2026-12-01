import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  closeDirectoryCredential$,
  saveDirectoryCredential$,
} from "../../signals/okou-page/settings/remote-control-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  mountSshForm$,
  sshDialog$,
  sshSaveUncertain$,
  sshConflict$,
} from "../../signals/ssh.ts";
import {
  clearVncSaveMessage$,
  mountVncForm$,
  vncDialog$,
  vncSaveUncertain$,
  vncConflict$,
} from "../../signals/vnc.ts";
import { onDomEventFn } from "../../signals/utils.ts";
import { RemoteCredentialProtocol } from "./remote-credential-protocol.tsx";
import { SshCredentialFields, SshSaveNotice } from "./ssh-management.tsx";
import { VncSaveNotice } from "./vnc-dialog.tsx";
import { VncCredentialFields } from "./vnc-fields.tsx";

export function CreateRemoteCredentialDialog({
  protocol,
}: {
  readonly protocol: "ssh" | "vnc";
}) {
  const { t } = useTranslation();
  const ssh = useLastResolved(sshDialog$);
  const vnc = useLastResolved(vncDialog$);
  const mountSsh = useSet(mountSshForm$);
  const mountVnc = useSet(mountVncForm$);
  const clearVncNotice = useSet(clearVncSaveMessage$);
  const sshUncertain = useGet(sshSaveUncertain$);
  const vncUncertain = useGet(vncSaveUncertain$);
  const sshConflict = useGet(sshConflict$);
  const vncConflict = useGet(vncConflict$);
  const [saving, save] = useLoadableSet(saveDirectoryCredential$);
  const close = useSet(closeDirectoryCredential$);
  const signal = useGet(pageSignal$);
  const pending = saving.state === "loading";
  const disabled =
    pending ||
    (protocol === "ssh"
      ? sshUncertain || !!sshConflict
      : vncUncertain || vncConflict);
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (!open && pending) {
          details.cancel();
        } else if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        maxWidth="lg"
        height={720}
        scrollable={false}
        contentClassName="flex flex-col"
      >
        <DialogHeader className="shrink-0 pr-7">
          <DialogTitle>
            {t(($) => {
              return $.ssh.credential.add;
            })}
          </DialogTitle>
        </DialogHeader>
        <div className="shrink-0">
          <RemoteCredentialProtocol protocol={protocol} disabled={disabled} />
        </div>
        <DialogBody className="-m-1 p-1">
          {(["ssh", "vnc"] as const).map((kind) => {
            const editor = kind === "ssh" ? ssh : vnc;
            if (editor?.kind !== "create-credential") {
              return null;
            }
            const inactive = protocol !== kind;
            return (
              <form
                key={kind}
                id={`remote-credential-create-${kind}`}
                ref={kind === "ssh" ? mountSsh : mountVnc}
                hidden={inactive}
                autoComplete="off"
                aria-busy={!inactive && pending}
                onChange={kind === "vnc" ? clearVncNotice : undefined}
                onSubmit={onDomEventFn(async (event) => {
                  event.preventDefault();
                  if (!inactive && !disabled) {
                    await save(event.currentTarget, signal);
                  }
                })}
              >
                <fieldset
                  disabled={inactive || disabled}
                  className="grid min-w-0 gap-5"
                >
                  {kind === "ssh" ? (
                    <SshCredentialFields
                      credential={null}
                      disabled={disabled}
                    />
                  ) : (
                    <VncCredentialFields
                      credential={null}
                      disabled={disabled}
                      showMethodSelection
                    />
                  )}
                </fieldset>
                {!pending &&
                  (kind === "ssh" ? <SshSaveNotice /> : <VncSaveNotice />)}
              </form>
            );
          })}
        </DialogBody>
        <DialogFooter className="shrink-0 border-t border-divider pt-4">
          <Button variant="outline" onClick={close} disabled={pending}>
            {t(($) => {
              return $.ssh.cancel;
            })}
          </Button>
          <Button
            type="submit"
            form={`remote-credential-create-${protocol}`}
            disabled={disabled}
            pending={pending}
          >
            {t(($) => {
              return $.ssh.save;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
