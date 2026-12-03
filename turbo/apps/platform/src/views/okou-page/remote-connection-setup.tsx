import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { ArrowRight, Check, Laptop, Monitor, Terminal } from "lucide-react";
import { Button, DialogBody } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import {
  chooseRemoteProtocol$,
  choosePairedConnectionKind$,
  pairedConnectionKind$,
  closeRemoteComputerUseSetup$,
  leaveRemoteSetup$,
  openRemoteLogin$,
  remoteSetup$,
  remoteSetupSavedName$,
  saveRemoteSsh$,
  saveRemoteVnc$,
  type RemoteSetup,
} from "../../signals/remote-control-setup.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { searchParams$ } from "../../signals/route.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import { SshDialog } from "./ssh-management.tsx";
import { VncDialog } from "./vnc-dialog.tsx";
import {
  RemoteEditorFrame,
  type RemoteSetupEntry,
} from "./remote-editor-frame.tsx";
import { RemoteComputerNetwork } from "./remote-computer-setup.tsx";
import { ComputerUseDownloadDialog } from "./computer-use-download-dialog.tsx";
import { RemotePairedConnectionSetup } from "./remote-paired-connection-setup.tsx";
import { PhoneUseDeviceSetup } from "./phone-use-connector-menu.tsx";
import {
  remoteDeviceDirectory$,
  remoteDevicesEnabled$,
  selectedRemoteDeviceId$,
} from "../../signals/remote-devices.ts";
import { RemoteBackButton, RemoteDialogFooter } from "./remote-form-footer.tsx";
import { RemoteSetupNavigation } from "./remote-setup-navigation.tsx";

function ComputerUseChoice({ attaching }: { readonly attaching: boolean }) {
  const { t } = useTranslation();
  const params = useGet(searchParams$);
  const closeComputerUse = useSet(closeRemoteComputerUseSetup$);
  const select = useSet(choosePairedConnectionKind$);
  const className = cn(
    buttonVariants({ variant: "outline" }),
    "h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left",
  );
  const content = (
    <>
      <span className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
        <Laptop size={18} aria-hidden />
      </span>
      <span className="grid min-w-0 flex-1 gap-1.5">
        <span className="text-sm font-medium">
          {t(($) => {
            return $.remoteControlSetup.computerUse;
          })}
        </span>
        <span className="text-xs font-normal leading-relaxed text-muted-foreground">
          {t(($) => {
            return $.remoteControlSetup.computerUseDescription;
          })}
        </span>
      </span>
      <ArrowRight size={16} className="shrink-0" aria-hidden />
    </>
  );
  if (attaching) {
    return (
      <Button
        variant="outline"
        className={className}
        onClick={() => {
          return select("desktop");
        }}
      >
        {content}
      </Button>
    );
  }
  return (
    <>
      <Link
        pathname="/connectors"
        options={{
          searchParams: new URLSearchParams({
            scope: "remote-control",
            setup: "computer-use",
            computerUseStep: "install",
          }),
        }}
        className={className}
      >
        {content}
      </Link>
      {params.get("setup") === "computer-use" && (
        <ComputerUseDownloadDialog
          open
          downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
          onBack={closeComputerUse}
          onOpenChange={(open) => {
            if (!open) {
              closeComputerUse();
            }
          }}
        />
      )}
    </>
  );
}

function ProtocolChoice({
  setup,
  deviceMode,
  attaching,
}: {
  readonly setup: RemoteSetup;
  readonly deviceMode: boolean;
  readonly attaching: boolean;
}) {
  const { t } = useTranslation();
  const choose = useSet(chooseRemoteProtocol$);
  const leave = useSet(leaveRemoteSetup$);
  const selectPaired = useSet(choosePairedConnectionKind$);
  const [opening, open] = useLoadableSet(openRemoteLogin$);
  const signal = useGet(pageSignal$);
  const options = [
    {
      value: "ssh" as const,
      label: t(($) => {
        return setup.fromComputer
          ? $.remoteComputerSetup.commands
          : $.ssh.label;
      }),
      description: t(($) => {
        return $.remoteControlSetup.sshDescription;
      }),
      icon: <Terminal size={18} aria-hidden />,
    },
    {
      value: "vnc" as const,
      label: t(($) => {
        return setup.fromComputer ? $.remoteComputerSetup.screen : $.vnc.label;
      }),
      description: t(($) => {
        return $.remoteControlSetup.vncDescription;
      }),
      icon: <Monitor size={18} aria-hidden />,
    },
  ];
  return (
    <>
      <DialogBody>
        <div className="grid gap-2">
          {!setup.sourceNetwork && <ComputerUseChoice attaching={attaching} />}
          {deviceMode && !setup.sourceNetwork && (
            <PhoneUseDeviceSetup
              onSelect={
                attaching
                  ? () => {
                      return selectPaired("ios");
                    }
                  : undefined
              }
            />
          )}
          {options.map((option) => {
            return (
              <Button
                key={option.value}
                variant="outline"
                disabled={opening.state === "loading"}
                className="h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left"
                onClick={() => {
                  choose(option.value);
                  detach(open(signal), Reason.DomCallback);
                }}
              >
                <span className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
                  {option.icon}
                </span>
                <span className="grid min-w-0 flex-1 gap-1.5">
                  <span className="text-sm font-medium">{option.label}</span>
                  <span className="text-xs font-normal leading-relaxed text-muted-foreground">
                    {option.description}
                  </span>
                </span>
                <ArrowRight size={16} className="shrink-0" aria-hidden />
              </Button>
            );
          })}
          {opening.state === "hasError" && (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.remoteControlSetup.failedLoad;
              })}
            </p>
          )}
        </div>
      </DialogBody>
      <RemoteDialogFooter>
        {attaching || setup.fromComputer || setup.sourceNetwork ? (
          <RemoteSetupNavigation />
        ) : (
          <Button variant="quiet" className="mr-auto" onClick={leave}>
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </Button>
        )}
      </RemoteDialogFooter>
    </>
  );
}

function AttachConnectionTitle({ deviceId }: { readonly deviceId: string }) {
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find(({ id }) => {
    return id === deviceId;
  });
  return device
    ? t(
        ($) => {
          return $.remoteDevices.addConnectionTo;
        },
        { device: device.displayName },
      )
    : t(($) => {
        return $.remoteDevices.addConnection;
      });
}

function RemoteSetupForms({
  setup,
  entry,
}: {
  readonly setup: RemoteSetup;
  readonly entry?: RemoteSetupEntry;
}) {
  const leave = useSet(leaveRemoteSetup$);
  return setup.protocol === "ssh" ? (
    <SshDialog
      inline
      entry={entry}
      saveAction={saveRemoteSsh$}
      onCancel={leave}
      initialHost={setup.address}
      initialPort={setup.port}
    />
  ) : (
    <>
      <VncDialog
        inline
        entry={entry}
        saveAction={saveRemoteVnc$}
        onCancel={leave}
      />
      <SshDialog />
    </>
  );
}
function RemoteSetupSaved({ setup }: { readonly setup: RemoteSetup }) {
  const { t } = useTranslation();
  const params = useGet(searchParams$);
  const leave = useSet(leaveRemoteSetup$);
  const name = useLoadable(remoteSetupSavedName$);
  const savedName = name.state === "hasData" ? name.data : null;
  return (
    <>
      <DialogBody>
        <div className="mx-auto grid w-full max-w-xl justify-items-center gap-5 py-12 text-center">
          {savedName ? (
            <>
              <span className="rounded-full bg-gray-50 p-3">
                <Check size={24} aria-hidden />
              </span>
              <p className="font-medium">{savedName}</p>
              <p className="text-sm text-muted-foreground">
                {t(($) => {
                  return $.remoteControlSetup.savedHelp;
                })}
              </p>
            </>
          ) : name.state === "loading" ? (
            <LoadingSkeleton
              variant="text"
              label={t(($) => {
                return $.remoteControlSetup.loading;
              })}
            />
          ) : (
            <p role="alert" className="text-sm text-muted-foreground">
              {t(($) => {
                return name.state === "hasError"
                  ? setup.protocol === "ssh"
                    ? $.ssh.loadFailed
                    : $.vnc.loadFailed
                  : $.remoteControlSetup.resourceUnavailable;
              })}
            </p>
          )}
        </div>
      </DialogBody>
      <RemoteDialogFooter>
        <RemoteBackButton onClick={leave} />
        {savedName && setup.savedId && (
          <Link
            pathname="/connectors"
            options={{
              searchParams: remoteResourceSearchParams(
                params,
                setup.protocol,
                setup.savedId,
              ),
            }}
            className={buttonVariants()}
          >
            {t(($) => {
              return $.remoteControlSetup.viewConnection;
            })}
          </Link>
        )}
      </RemoteDialogFooter>
    </>
  );
}

function SetupTitle({
  setup,
  deviceId,
  deviceMode,
}: {
  readonly setup: RemoteSetup;
  readonly deviceId?: string;
  readonly deviceMode: boolean;
}) {
  const { t } = useTranslation();
  const saved = useLoadable(remoteSetupSavedName$);
  if (setup.step === "entry" && deviceId) {
    return <AttachConnectionTitle deviceId={deviceId} />;
  }
  if (setup.step === "saved") {
    return t(($) => {
      return saved.state === "hasData" && saved.data
        ? $.remoteControlSetup.saved
        : $.remoteControlSetup.connectionDetails;
    });
  }
  if (setup.step === "computer-network" || setup.fromComputer) {
    return t(($) => {
      return $.remoteComputerSetup.title;
    });
  }
  if (setup.step === "login") {
    return t(($) => {
      return setup.protocol === "ssh"
        ? $.remoteControlSetup.sshSetup
        : $.remoteControlSetup.vncSetup;
    });
  }
  return t(($) => {
    return deviceMode
      ? $.remoteDevices.addConnection
      : $.remoteControlSetup.entryTitle;
  });
}

export function RemoteConnectionSetup() {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  const leave = useSet(leaveRemoteSetup$);
  const enabled = useLastResolved(remoteDevicesEnabled$);
  const selected = useGet(selectedRemoteDeviceId$);
  const pairKind = useGet(pairedConnectionKind$);
  if (!setup) {
    return null;
  }
  const deviceMode =
    enabled === true && !setup.sourceNetwork && !setup.fromComputer;
  const deviceId = deviceMode ? selected : undefined;
  if (deviceId && pairKind) {
    return <RemotePairedConnectionSetup kind={pairKind} deviceId={deviceId} />;
  }
  const title = (
    <SetupTitle setup={setup} deviceId={deviceId} deviceMode={deviceMode} />
  );
  const entry =
    setup.step === "entry"
      ? {
          title,
          content: (
            <ProtocolChoice
              setup={setup}
              deviceMode={deviceMode}
              attaching={deviceId !== undefined}
            />
          ),
        }
      : undefined;
  if (setup.formStarted && (setup.step === "login" || entry)) {
    return <RemoteSetupForms setup={setup} entry={entry} />;
  }
  return (
    <RemoteEditorFrame
      formLayout
      title={title}
      onClose={leave}
      description={
        setup.sourceNetwork && entry
          ? t(($) => {
              return $.remoteControlSetup.entryDescription;
            })
          : undefined
      }
    >
      {entry?.content}
      {(setup.step === "computer-network" || setup.step === "login") && (
        <DialogBody>
          {setup.step === "computer-network" ? (
            <RemoteComputerNetwork />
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
      )}
      {setup.step === "saved" ? (
        <RemoteSetupSaved setup={setup} />
      ) : (
        !entry && (
          <RemoteDialogFooter>
            <RemoteSetupNavigation />
          </RemoteDialogFooter>
        )
      )}
    </RemoteEditorFrame>
  );
}
