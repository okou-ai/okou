import { Button, Switch, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  ArrowUpRight,
  ChevronDown,
  ChevronRight,
  CircleCheck,
  CircleUserRound,
  Laptop,
  Plus,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type {
  DesktopComputer,
  MacSettings,
} from "../../../../../lib/desktop-chat.ts";
import {
  applyMacSetting$,
  reconnectingChrome$,
  mountChromeSettings$,
  showChromeGuide$,
  openMacPanel$,
  thisMac$,
} from "../../../../../signals/desktop-computer.ts";
import {
  setSettingsActiveSection$,
  settingsActionSignal$,
} from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { OkouLogomark } from "../../../../components/okou-logomark.tsx";
import { SettingsGroup, SettingsRow } from "../settings-list.tsx";
import { MacStatusText } from "./this-mac-section.tsx";

import { MacAccessMenu, StopChromeButton } from "./mac-settings-actions.tsx";
import { ChromeName, ChromeGuide } from "./mac-chrome-settings.tsx";

function useShowComputerUse() {
  const setSection = useSet(setSettingsActiveSection$);
  const signal = useGet(settingsActionSignal$);
  return () => {
    if (signal) {
      detach(setSection("computer-use", signal), Reason.DomCallback);
    }
  };
}

function ConnectionButton({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const permissions = useShowComputerUse();
  const apply = useSet(applyMacSetting$);
  if (!mac.permissionsReady) {
    return (
      <Button variant="neutral" size="sm" onClick={permissions}>
        {t(($) => {
          return $.thisMac.setupComputer;
        })}
      </Button>
    );
  }
  if (
    !mac.supportsInWindowSettings ||
    (mac.status !== "offline" && mac.status !== "error")
  ) {
    return null;
  }
  return (
    <Button
      variant="neutral"
      size="sm"
      disabled={mac.busy}
      data-mac-setting="goOnline"
      onClick={() => {
        apply({ action: "goOnline" });
      }}
    >
      {t(($) => {
        return $.thisMac.reconnect;
      })}
    </Button>
  );
}

function DeviceRow({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const show = useShowComputerUse();
  return (
    <SettingsRow
      below
      icon={Laptop}
      title={
        <div className="truncate" title={mac.name}>
          {mac.name}
        </div>
      }
      description={<MacStatusText mac={mac} />}
    >
      {mac.access && (
        <Button
          variant="quiet"
          size="sm"
          className="font-normal text-muted-foreground @max-md/list-group:-ml-3 @md/list-group:-mr-3"
          onClick={show}
        >
          <span>
            {t(($) => {
              return $.remoteDevices.quickAccess;
            })}{" "}
            · {mac.access}
          </span>
          <ChevronRight />
        </Button>
      )}
      <ConnectionButton mac={mac} />
    </SettingsRow>
  );
}

export function MacGeneral() {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const open = useSet(openMacPanel$);
  const settings = mac?.settings;
  if (!mac || !settings) {
    return null;
  }
  const keepAwake = t(($) => {
    return $.thisMac.keepAwake;
  });
  return (
    <div className="flex flex-col gap-8">
      <SettingsGroup
        label={t(($) => {
          return $.thisMac.title;
        })}
      >
        <DeviceRow mac={mac} />
      </SettingsGroup>
      <SettingsGroup>
        <SettingsRow
          setting="keep-awake"
          title={keepAwake}
          description={t(($) => {
            return $.thisMac.awakeHint;
          })}
        >
          <Switch
            size="compact"
            aria-label={keepAwake}
            checked={settings.keepAwake}
            onCheckedChange={(value) => {
              open(value ? "keepAwake" : "allowSleep");
            }}
          />
        </SettingsRow>
        <SettingsRow
          setting="command-logs"
          below
          title={t(($) => {
            return $.thisMac.commands;
          })}
          description={t(($) => {
            return $.thisMac.commandsHint;
          })}
        >
          <Button
            size="sm"
            variant="neutral"
            onClick={() => {
              open("logs");
            }}
          >
            {t(($) => {
              return $.thisMac.openLogs;
            })}
            <ArrowUpRight />
          </Button>
        </SettingsRow>
      </SettingsGroup>
      <SettingsGroup
        title={t(($) => {
          return $.thisMac.about;
        })}
      >
        <SettingsRow
          setting="app-version"
          below
          media={<OkouLogomark className="size-5 shrink-0 text-primary" />}
          title={t(($) => {
            return $.thisMac.product;
          })}
          description={
            <span className="tabular-nums">
              {t(
                ($) => {
                  return $.thisMac.version;
                },
                { version: mac.version },
              )}
            </span>
          }
        >
          {mac.canCheckForUpdates && (
            <Button
              size="sm"
              variant="neutral"
              onClick={() => {
                open("updates");
              }}
            >
              {t(($) => {
                return $.thisMac.updates;
              })}
            </Button>
          )}
        </SettingsRow>
      </SettingsGroup>
    </div>
  );
}

function PermissionRow({
  screen,
  enabled,
  busy,
}: {
  readonly screen: boolean;
  readonly enabled: boolean;
  readonly busy: boolean;
}) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  const title = t(($) => {
    return screen ? $.thisMac.recording : $.thisMac.accessibility;
  });
  return (
    <SettingsRow
      setting={screen ? "screen-recording" : "accessibility"}
      below
      role="group"
      aria-label={title}
      title={title}
      description={t(($) => {
        return screen ? $.thisMac.recordingHint : $.thisMac.accessibilityHint;
      })}
    >
      {enabled ? (
        <span className="inline-flex items-center gap-2 text-[13px] text-muted-foreground">
          <CircleCheck size={16} className="text-emerald-600" />
          {t(($) => {
            return $.thisMac.enabled;
          })}
        </span>
      ) : (
        <Button
          variant="neutral"
          size="sm"
          disabled={busy}
          onClick={() => {
            open(screen ? "enableScreenRecording" : "enableAccessibility");
          }}
        >
          {t(($) => {
            return $.thisMac.enable;
          })}
        </Button>
      )}
      <Button
        variant="quiet"
        size="sm"
        className="@md/list-group:-mr-3"
        onClick={() => {
          open(screen ? "recordingSettings" : "accessibilitySettings");
        }}
      >
        {t(($) => {
          return $.thisMac.systemSettings;
        })}
        <ArrowUpRight />
      </Button>
    </SettingsRow>
  );
}

export function ComputerUse() {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  const mac = useGet(thisMac$);
  const settings = mac?.settings;
  if (!mac || !settings) {
    return null;
  }
  const accessLabel = t(($) => {
    return $.remoteDevices.quickAccess;
  });
  return (
    <div className="flex flex-col gap-8">
      {mac.permissionsReady && (mac.status !== "online" || mac.access) && (
        <SettingsGroup>
          <SettingsRow
            setting="computer-access"
            below
            title={accessLabel}
            description={t(($) => {
              return mac.status === "online"
                ? $.thisMac.accessHint
                : $.thisMac.offlineAccess;
            })}
            status={
              settings.accessError && (
                <p role="alert" className="text-[13px] text-destructive">
                  {settings.accessError}
                </p>
              )
            }
          >
            {mac.status !== "online" ? (
              <ConnectionButton mac={mac} />
            ) : mac.supportsInWindowSettings ? (
              <MacAccessMenu mac={mac} label={accessLabel} />
            ) : (
              mac.access && (
                <Button
                  size="sm"
                  variant="neutral"
                  aria-haspopup="menu"
                  aria-label={accessLabel}
                  disabled={settings.accessUpdating}
                  onClick={() => {
                    open("accessMenu");
                  }}
                >
                  {mac.access}
                  <ChevronDown />
                </Button>
              )
            )}
          </SettingsRow>
        </SettingsGroup>
      )}
      <SettingsGroup
        title={t(($) => {
          return $.thisMac.permissions;
        })}
        footer={t(($) => {
          return mac.permissionsReady
            ? $.thisMac.permissionNotice
            : $.thisMac.setupNotice;
        })}
      >
        <PermissionRow
          screen={false}
          enabled={settings.accessibility}
          busy={mac.busy}
        />
        <PermissionRow
          screen
          enabled={settings.screenRecording}
          busy={mac.busy}
        />
      </SettingsGroup>
    </div>
  );
}

function ChromeProfileRow({
  profile,
}: {
  readonly profile: MacSettings["profiles"][number];
}) {
  const { t } = useTranslation();
  const status = !profile.compatible
    ? t(($) => {
        return $.thisMac.incompatible;
      })
    : profile.active
      ? t(
          ($) => {
            return $.thisMac.running;
          },
          { tasks: profile.active },
        )
      : t(($) => {
          return $.thisMac.connected;
        });
  return (
    <SettingsRow
      role="group"
      aria-label={profile.name}
      icon={CircleUserRound}
      title={<ChromeName profile={profile} />}
      description={
        <div className="flex flex-wrap items-center gap-x-1.5">
          <span
            aria-hidden="true"
            className={cn(
              "size-1.5 shrink-0 rounded-full",
              profile.compatible && !profile.active
                ? "bg-emerald-500"
                : "bg-amber-500",
            )}
          />
          <span>{status}</span>
          <span aria-hidden="true">·</span>
          <span className="tabular-nums">
            {profile.profileId.slice(0, 6)} ·{" "}
            {t(
              ($) => {
                return $.thisMac.version;
              },
              { version: profile.version },
            )}
          </span>
        </div>
      }
    >
      {profile.active > 0 && (
        <StopChromeButton
          request={{
            action: "stopChromeProfile",
            profileId: profile.profileId,
          }}
          label={t(($) => {
            return $.chat.actions.stop;
          })}
          description={t(
            ($) => {
              return $.thisMac.chromeStopHint;
            },
            { profile: profile.name },
          )}
        />
      )}
    </SettingsRow>
  );
}

export function ChromeExtension() {
  const { t } = useTranslation();
  const mount = useSet(mountChromeSettings$);
  const show = useSet(showChromeGuide$);
  const reconnecting = useGet(reconnectingChrome$);
  const mac = useGet(thisMac$);
  if (!mac?.settings || !mac.chromeAvailable) {
    return null;
  }
  const { profiles, chromeNotice } = mac.settings;
  const online = mac.status === "online";
  const add = profiles.length > 0;
  const active = profiles.filter((profile) => {
    return profile.active > 0;
  });
  const guide = (
    <Button
      variant="neutral"
      size="sm"
      onClick={() => {
        show(true);
      }}
    >
      {add && <Plus />}
      {t(($) => {
        return add ? $.thisMac.addProfile : $.thisMac.setUpChrome;
      })}
    </Button>
  );
  const notice =
    online && chromeNotice ? <p role="status">{chromeNotice}</p> : undefined;
  return (
    <div ref={mount}>
      {online && <ChromeGuide settings={mac.settings} busy={mac.busy} />}
      {online && add ? (
        <SettingsGroup
          title={t(($) => {
            return $.remoteDevices.chromeProfiles;
          })}
          action={
            <>
              {active.length > 1 && (
                <StopChromeButton
                  key={active
                    .map((p) => {
                      return p.profileId;
                    })
                    .join(",")}
                  request={{ action: "stopAllChrome" }}
                  label={t(($) => {
                    return $.thisMac.stopAll;
                  })}
                  description={t(($) => {
                    return $.thisMac.chromeStopAllHint;
                  })}
                />
              )}
              {guide}
            </>
          }
          footer={notice}
        >
          {profiles.map((profile) => {
            return (
              <ChromeProfileRow key={profile.profileId} profile={profile} />
            );
          })}
        </SettingsGroup>
      ) : (
        <SettingsGroup footer={notice}>
          <SettingsRow
            below
            title={t(($) => {
              return $.thisMac.chrome;
            })}
            description={t(($) => {
              return online
                ? reconnecting
                  ? $.thisMac.reconnectHint
                  : $.thisMac.installHint
                : mac.permissionsReady
                  ? $.thisMac.chromeOffline
                  : $.thisMac.permissionHint;
            })}
          >
            {online ? guide : <ConnectionButton mac={mac} />}
          </SettingsRow>
        </SettingsGroup>
      )}
    </div>
  );
}
