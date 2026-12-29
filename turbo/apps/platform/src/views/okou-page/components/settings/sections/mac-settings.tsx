import { Button, Switch, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  ArrowUpRight,
  ChevronDown,
  ChevronRight,
  CircleCheck,
  CircleUserRound,
  Laptop,
  LockKeyhole,
  Monitor,
  Moon,
  MousePointer2,
  Plus,
  Puzzle,
  RefreshCw,
  SquareTerminal,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type {
  DesktopComputer,
  MacSettings,
} from "../../../../../lib/desktop-chat.ts";
import {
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
import { PreferenceCardRow } from "../preference-card-row.tsx";
import { SettingsSectionHeading } from "../settings-section-heading.tsx";
import { macStatusDot, useMacStatus } from "./this-mac-section.tsx";

import { MacAccessMenu, MacConfirmButton } from "./mac-settings-actions.tsx";
import { ChromeName, ChromeGuide } from "./mac-chrome-settings.tsx";

const group =
  "divide-y divide-divider overflow-hidden rounded-xl border border-surface-border";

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
  const online = mac.status === "online";
  if (!mac.permissionsReady) {
    return (
      <Button variant="neutral" size="sm" onClick={permissions}>
        {t(($) => {
          return $.thisMac.setupComputer;
        })}
      </Button>
    );
  }
  return (
    <MacConfirmButton
      request={{ action: online ? "goOffline" : "goOnline" }}
      disabled={["disabled", "connecting", "stopping"].includes(mac.status)}
      label={t(($) => {
        return online ? $.thisMac.goOffline : $.thisMac.goOnline;
      })}
      description={t(($) => {
        return online ? $.thisMac.offlineHint : $.thisMac.permissionNotice;
      })}
    />
  );
}

function DeviceRow({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const status = useMacStatus(mac);
  const show = useShowComputerUse();
  return (
    <PreferenceCardRow
      grouped
      icon={Laptop}
      title={
        <div className="truncate" title={mac.name}>
          {mac.name}
        </div>
      }
      description={
        <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
          <span className={cn("size-1.5 rounded-full", macStatusDot(mac))} />
          {status}
          {mac.access && (
            <Button
              variant="quiet"
              size="xs"
              className="h-auto min-h-7 max-w-full whitespace-normal text-left"
              onClick={show}
            >
              <LockKeyhole />
              <span>
                {t(($) => {
                  return $.remoteDevices.quickAccess;
                })}{" "}
                · {mac.access}
              </span>
              <ChevronRight />
            </Button>
          )}
        </div>
      }
    >
      <ConnectionButton mac={mac} />
    </PreferenceCardRow>
  );
}

function MacIcon() {
  return <OkouLogomark className="size-6 text-primary" />;
}

interface MacAccountProps {
  readonly settings: MacSettings;
  readonly busy: boolean;
}

function MacSubscription({ settings, busy }: MacAccountProps) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  return (
    <section className="flex flex-col gap-3">
      <SettingsSectionHeading
        title={t(($) => {
          return $.thisMac.subscriptions;
        })}
      />
      <PreferenceCardRow
        icon={RefreshCw}
        title={t(($) => {
          return $.thisMac.antigravity;
        })}
        description={
          settings.syncMessage ??
          t(($) => {
            return $.thisMac.syncHint;
          })
        }
        status={
          settings.syncError && (
            <p role="alert" className="text-sm text-destructive">
              {settings.syncError}
            </p>
          )
        }
      >
        <Button
          size="sm"
          variant="neutral"
          disabled={settings.syncing || busy}
          onClick={() => {
            open("confirmSync");
          }}
        >
          {t(($) => {
            return settings.syncing ? $.thisMac.syncing : $.thisMac.sync;
          })}
        </Button>
      </PreferenceCardRow>
    </section>
  );
}

function MacAccount({ settings, busy }: MacAccountProps) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  return (
    <section className="flex flex-col gap-3">
      <SettingsSectionHeading
        title={t(($) => {
          return $.thisMac.account;
        })}
      />
      <PreferenceCardRow
        icon={CircleUserRound}
        title={
          <div className="truncate" title={settings.workspace}>
            {settings.workspace}
          </div>
        }
        description={
          <div className="truncate" title={settings.email}>
            {settings.email}
          </div>
        }
      >
        <div className="flex flex-wrap items-center gap-2 sm:max-w-1/2 sm:justify-end">
          <Button
            variant="neutral"
            size="sm"
            disabled={busy}
            onClick={() => {
              open("confirmWorkspace");
            }}
          >
            {t(($) => {
              return $.appShell.sidebar.workspaceSwitcher.switch;
            })}
          </Button>
          <Button
            variant="quiet"
            size="sm"
            className="text-destructive hover:text-destructive"
            disabled={busy}
            onClick={() => {
              open("confirmSignOut");
            }}
          >
            {t(($) => {
              return $.settings.accountMenu.signOut;
            })}
          </Button>
        </div>
      </PreferenceCardRow>
    </section>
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
      <div className={group}>
        <DeviceRow mac={mac} />
        <PreferenceCardRow
          grouped
          icon={Moon}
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
        </PreferenceCardRow>
        <PreferenceCardRow
          grouped
          icon={SquareTerminal}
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
        </PreferenceCardRow>
      </div>
      {settings.antigravity && (
        <MacSubscription settings={settings} busy={mac.busy} />
      )}
      <MacAccount settings={settings} busy={mac.busy} />
      <section className="flex flex-col gap-3">
        <SettingsSectionHeading
          title={t(($) => {
            return $.thisMac.about;
          })}
        />
        <PreferenceCardRow
          icon={MacIcon}
          iconContainerClassName="rounded-lg bg-gray-50"
          title={t(($) => {
            return $.thisMac.product;
          })}
          description={t(
            ($) => {
              return $.thisMac.version;
            },
            { version: mac.version },
          )}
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
        </PreferenceCardRow>
      </section>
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
    <PreferenceCardRow
      grouped
      icon={screen ? Monitor : MousePointer2}
      title={title}
      description={t(($) => {
        return screen ? $.thisMac.recordingHint : $.thisMac.accessibilityHint;
      })}
    >
      <div
        className="flex flex-wrap items-center gap-2 sm:max-w-1/2 sm:justify-end"
        role="group"
        aria-label={title}
      >
        {enabled ? (
          <span className="inline-flex items-center gap-2 text-sm text-muted-foreground">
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
          onClick={() => {
            open(screen ? "recordingSettings" : "accessibilitySettings");
          }}
        >
          {t(($) => {
            return $.thisMac.systemSettings;
          })}
          <ArrowUpRight />
        </Button>
      </div>
    </PreferenceCardRow>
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
        <PreferenceCardRow
          icon={LockKeyhole}
          title={accessLabel}
          description={t(($) => {
            return mac.status === "online"
              ? $.thisMac.accessHint
              : $.thisMac.offlineAccess;
          })}
          status={
            settings.accessError && (
              <p role="alert" className="text-sm text-destructive">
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
        </PreferenceCardRow>
      )}
      <section className="flex flex-col gap-3">
        <SettingsSectionHeading
          title={t(($) => {
            return $.thisMac.permissions;
          })}
        />
        <div className={group}>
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
        </div>
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return mac.permissionsReady
              ? $.thisMac.permissionNotice
              : $.thisMac.setupNotice;
          })}
        </p>
      </section>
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
    <PreferenceCardRow
      grouped
      icon={CircleUserRound}
      title={<ChromeName profile={profile} />}
      description={
        <span>
          {profile.profileId.slice(0, 6)} ·{" "}
          {t(
            ($) => {
              return $.thisMac.version;
            },
            { version: profile.version },
          )}
        </span>
      }
    >
      <div
        role="group"
        aria-label={profile.name}
        className="flex items-center gap-2 text-sm text-muted-foreground"
      >
        <span
          className={cn(
            "size-1.5 shrink-0 rounded-full",
            profile.compatible && !profile.active
              ? "bg-emerald-500"
              : "bg-amber-500",
          )}
        />
        {status}
        {profile.active > 0 && (
          <MacConfirmButton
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
      </div>
    </PreferenceCardRow>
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
  return (
    <section ref={mount} className="flex flex-col gap-3">
      {online && <ChromeGuide settings={mac.settings} busy={mac.busy} />}
      {online && add ? (
        <>
          <div className="flex items-center justify-between gap-3">
            <SettingsSectionHeading
              title={t(($) => {
                return $.remoteDevices.chromeProfiles;
              })}
            />
            {guide}
          </div>
          <div className={group}>
            {profiles.map((profile) => {
              return (
                <ChromeProfileRow key={profile.profileId} profile={profile} />
              );
            })}
          </div>
          {active.length > 1 && (
            <div className="self-end">
              <MacConfirmButton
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
            </div>
          )}
        </>
      ) : (
        <PreferenceCardRow
          icon={Puzzle}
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
        </PreferenceCardRow>
      )}
      {online && chromeNotice && (
        <p role="status" className="text-sm text-muted-foreground">
          {chromeNotice}
        </p>
      )}
    </section>
  );
}
