import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  DialogBody,
  DialogStep,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { FormEvent } from "react";
import { now } from "../../lib/time.ts";
import { setComputerUseSetupStep$ } from "../../signals/computer-use-setup.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { durationUnitFormats$ } from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { permissionGrantExpiryText } from "../../signals/permission-allow/permission-grant-expiration.ts";
import {
  attachPairedConnection$,
  choosePairedConnectionKind$,
  leaveRemoteSetup$,
  type PairedConnectionKind,
} from "../../signals/remote-control-setup.ts";
import {
  composerRemoteDeviceClock$,
  deviceAccessAllowed,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { searchParams$ } from "../../signals/route.ts";
import { onDomEventFn } from "../../signals/utils.ts";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { ComputerUseGuideContent } from "./computer-use-download-dialog.tsx";
import {
  RemoteDeviceLoadError,
  connectionKindLabel,
} from "./remote-device-directory.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

interface PairedConnectionChoice {
  readonly value: string;
  readonly label: string;
  readonly sourceId: string;
}

function pairedConnections(
  devices: readonly RemoteDeviceDirectoryItem[],
  deviceId: string,
  kind: PairedConnectionKind,
): PairedConnectionChoice[] {
  return devices
    .filter((item) => {
      return item.id !== deviceId;
    })
    .flatMap((source) => {
      return source.connections
        .filter((item) => {
          return item.kind === kind;
        })
        .map((item) => {
          return {
            value: item.id,
            label: `${item.displayName} · ${source.displayName}`,
            sourceId: source.id,
          };
        });
    });
}

function PairedConnectionChoices({
  kind,
  device,
  choices,
  busy,
}: {
  readonly kind: PairedConnectionKind;
  readonly device: RemoteDeviceDirectoryItem;
  readonly choices: PairedConnectionChoice[];
  readonly busy: boolean;
}) {
  const { t } = useTranslation();
  const install = useSet(setComputerUseSetupStep$);
  const durationUnits = useGet(durationUnitFormats$);
  useGet(composerRemoteDeviceClock$);
  const time = now();
  return (
    <>
      {choices.length === 0 ? (
        <div className="grid gap-1.5 rounded-xl border border-dashed border-divider bg-gray-50 p-4">
          {kind === "desktop" && (
            <p className="font-medium text-foreground">
              {t(($) => {
                return $.remoteDevices.noPairedMacTitle;
              })}
            </p>
          )}
          <p className="text-muted-foreground">
            {t(($) => {
              return kind === "desktop"
                ? $.remoteDevices.pairDesktopHelp
                : $.chat.phoneUse.openAppDescription;
            })}
          </p>
        </div>
      ) : (
        <div className="grid gap-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label htmlFor="paired-device-connection" className="font-medium">
              {t(($) => {
                return $.remoteDevices.choosePaired;
              })}
            </label>
            {kind === "desktop" && (
              <Button
                type="button"
                size="sm"
                variant="link"
                className="h-auto px-0 text-sm"
                disabled={busy}
                onClick={() => {
                  return install("install");
                }}
              >
                {t(($) => {
                  return $.chat.computerUse.setupSteps.installTitle;
                })}
                <ChevronRight size={14} aria-hidden />
              </Button>
            )}
          </div>
          <Select items={choices} name="connection" required disabled={busy}>
            <SelectTrigger id="paired-device-connection">
              <SelectValue
                placeholder={t(($) => {
                  return $.remoteDevices.choosePaired;
                })}
              />
            </SelectTrigger>
            <SelectContent>
              {choices.map((item) => {
                return (
                  <SelectItem key={item.value} value={item.value}>
                    {item.label}
                  </SelectItem>
                );
              })}
            </SelectContent>
          </Select>
          <p className="text-muted-foreground">
            {t(
              ($) => {
                return $.remoteDevices.attachPairedHelp;
              },
              {
                device: device.displayName,
              },
            )}{" "}
            {t(
              ($) => {
                return $.remoteDevices.policy;
              },
              {
                device: device.displayName,
                status: deviceAccessAllowed(device, time)
                  ? (permissionGrantExpiryText(
                      device.accessExpiresAt,
                      time,
                      durationUnits,
                    ) ??
                    t(($) => {
                      return $.connectors.permissions.always;
                    }))
                  : t(($) => {
                      return $.remoteDevices.off;
                    }),
              },
            )}
          </p>
        </div>
      )}
    </>
  );
}

export function RemotePairedConnectionSetup({
  kind,
  deviceId,
}: {
  readonly kind: PairedConnectionKind;
  readonly deviceId: string;
}) {
  const { t } = useTranslation();
  const directory = useLastLoadable(remoteDeviceDirectory$);
  const devices = directory.state === "hasData" ? directory.data : [];
  const device = devices.find((item) => {
    return item.id === deviceId;
  });
  const select = useSet(choosePairedConnectionKind$);
  const leave = useSet(leaveRemoteSetup$);
  const install = useSet(setComputerUseSetupStep$);
  const inGuide = useGet(searchParams$).has("computerUseStep");
  const phoneEnabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.PhoneUse];
  const [saving, attach] = useLoadableSet(attachPairedConnection$);
  const signal = useGet(pageSignal$);
  const busy = saving.state === "loading";
  const choices = pairedConnections(devices, deviceId, kind);
  if (kind === "desktop" && inGuide) {
    const backToPairing = () => {
      return select("desktop");
    };
    return (
      <DialogStep
        contentClassName="flex flex-col gap-0 p-0"
        scrollable={false}
        onOpenChange={(open) => {
          if (!open) {
            backToPairing();
          }
        }}
      >
        <ComputerUseGuideContent
          downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
          onBack={backToPairing}
        />
      </DialogStep>
    );
  }
  const enabled = kind === "desktop" || phoneEnabled;
  return (
    <RemoteEditorFrame
      title={connectionKindLabel(kind)}
      formLayout
      busy={busy}
      onClose={leave}
    >
      <form
        className="flex min-h-0 flex-1 flex-col gap-4"
        onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
          event.preventDefault();
          const id = new FormData(event.currentTarget).get("connection");
          const choice = choices.find((item) => {
            return item.value === id;
          });
          if (enabled && device && choice && !busy) {
            await attach(kind, choice.value, choice.sourceId, signal);
          }
        })}
      >
        <DialogBody className="space-y-4 text-sm">
          {directory.state === "loading" ? (
            <LoadingSkeleton
              variant="fields"
              count={1}
              label={t(($) => {
                return $.remoteControlSetup.loading;
              })}
            />
          ) : directory.state === "hasError" ? (
            <RemoteDeviceLoadError />
          ) : !device || !enabled ? (
            <p role="status">
              {t(($) => {
                return $.remoteControlSetup.resourceUnavailable;
              })}
            </p>
          ) : (
            <PairedConnectionChoices
              kind={kind}
              device={device}
              choices={choices}
              busy={busy}
            />
          )}
          {saving.state === "hasError" && (
            <p role="alert" className="text-destructive">
              {t(($) => {
                return $.remoteDevices.saveFailed;
              })}
            </p>
          )}
        </DialogBody>
        <RemoteDialogFooter>
          <RemoteCancelButton onClick={leave} disabled={busy} />
          {device && enabled && choices.length > 0 && (
            <Button type="submit" pending={busy}>
              {t(($) => {
                return $.remoteDevices.addConnection;
              })}
            </Button>
          )}
          {device && enabled && kind === "desktop" && choices.length === 0 && (
            <Button
              type="button"
              disabled={busy}
              onClick={() => {
                return install("install");
              }}
            >
              {t(($) => {
                return $.chat.computerUse.setupSteps.installTitle;
              })}
            </Button>
          )}
        </RemoteDialogFooter>
      </form>
    </RemoteEditorFrame>
  );
}
