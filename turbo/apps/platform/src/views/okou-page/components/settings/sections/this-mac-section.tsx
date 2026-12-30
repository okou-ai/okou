import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  cn,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  Laptop,
  LockKeyhole,
  MoreHorizontal,
  MousePointer2,
  Puzzle,
  Settings,
  SquareTerminal,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { DesktopComputer } from "../../../../../lib/desktop-chat.ts";
import {
  thisMac$,
  openMacPanel$,
} from "../../../../../signals/desktop-computer.ts";
import { PreferenceCardRow } from "../preference-card-row.tsx";

export function useMacStatus(mac: DesktopComputer) {
  const { t } = useTranslation();
  if (!mac.permissionsReady) {
    return t(($) => {
      return $.thisMac.needsSetup;
    });
  }
  switch (mac.status) {
    case "online": {
      return t(($) => {
        return $.remoteDevices.online;
      });
    }
    case "connecting": {
      return t(($) => {
        return $.thisMac.connecting;
      });
    }
    case "stopping": {
      return t(($) => {
        return $.thisMac.disconnecting;
      });
    }
    case "error": {
      return t(($) => {
        return $.thisMac.error;
      });
    }
    case "disabled": {
      return t(($) => {
        return $.thisMac.disabled;
      });
    }
    default: {
      return t(($) => {
        return $.remoteDevices.offline;
      });
    }
  }
}

export function macStatusDot(mac: DesktopComputer) {
  return !mac.permissionsReady || mac.status === "error"
    ? "bg-amber-500"
    : mac.status === "online"
      ? "bg-emerald-500"
      : "bg-muted-foreground";
}

export function canReconnectMac(mac: DesktopComputer) {
  return (
    mac.permissionsReady && (mac.status === "offline" || mac.status === "error")
  );
}

function MacActions({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  const reconnect = canReconnectMac(mac);
  return (
    <>
      <Button
        variant="quiet"
        size="sm"
        onClick={() => {
          open("logs");
        }}
      >
        <SquareTerminal size={15} />
        {t(($) => {
          return $.thisMac.logs;
        })}
      </Button>
      <Button
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.appShell.sidebar.navigation.settings;
        })}
        onClick={() => {
          open("settings");
        }}
      >
        <Settings />
      </Button>
      {(reconnect || mac.canCheckForUpdates) && (
        <DropdownMenu>
          <DropdownMenuTrigger
            render={
              <Button
                variant="quiet"
                size="icon-sm"
                aria-label={t(($) => {
                  return $.settings.shared.moreOptions;
                })}
              />
            }
          >
            <MoreHorizontal />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            {reconnect && (
              <DropdownMenuItem
                disabled={mac.busy}
                onClick={() => {
                  open("online");
                }}
              >
                {t(($) => {
                  return $.thisMac.reconnect;
                })}
              </DropdownMenuItem>
            )}
            {mac.canCheckForUpdates && (
              <DropdownMenuItem
                onClick={() => {
                  open("updates");
                }}
              >
                {t(($) => {
                  return $.thisMac.updates;
                })}
              </DropdownMenuItem>
            )}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </>
  );
}

function MacSetupAction({
  mac,
  action,
}: {
  readonly mac: DesktopComputer;
  readonly action: "permissions" | "chrome";
}) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  const chrome = action === "chrome";
  const ready = chrome ? mac.chromeProfiles > 0 : mac.permissionsReady;
  return (
    <PreferenceCardRow
      icon={chrome ? Puzzle : MousePointer2}
      title={t(($) => {
        return chrome ? $.thisMac.chrome : $.remoteControlSetup.computerUse;
      })}
      description={t(($) => {
        return chrome
          ? ready
            ? $.thisMac.connected
            : $.thisMac.chromeHint
          : ready
            ? $.thisMac.granted
            : $.thisMac.permissionHint;
      })}
    >
      <Button
        variant="neutral"
        size="sm"
        onClick={() => {
          open(action);
        }}
      >
        {t(($) => {
          return ready
            ? $.thisMac.manage
            : chrome
              ? mac.status === "online"
                ? $.thisMac.install
                : $.thisMac.setUpChrome
              : $.thisMac.setUp;
        })}
      </Button>
    </PreferenceCardRow>
  );
}

function MacStatus({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const status = useMacStatus(mac);
  const open = useSet(openMacPanel$);
  return (
    <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
      <span className={cn("size-1.5 rounded-full", macStatusDot(mac))} />
      {status}
      <span>·</span>
      <span>
        {t(
          ($) => {
            return $.thisMac.version;
          },
          { version: mac.version },
        )}
      </span>
      {mac.access && (
        <Button
          variant="quiet"
          size="sm"
          onClick={() => {
            open("permissions");
          }}
        >
          <LockKeyhole size={12} />
          {mac.access}
        </Button>
      )}
    </div>
  );
}

export function ThisMacSection() {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  if (!mac) {
    return null;
  }
  return (
    <section
      className="flex flex-col gap-3"
      aria-label={t(($) => {
        return $.thisMac.title;
      })}
    >
      <PreferenceCardRow
        icon={Laptop}
        title={
          <div className="truncate mac-window:select-text" title={mac.name}>
            {mac.name}
          </div>
        }
        description={<MacStatus mac={mac} />}
      >
        <div className="flex shrink-0 items-center gap-1">
          <MacActions mac={mac} />
        </div>
      </PreferenceCardRow>
      <MacSetupAction mac={mac} action="permissions" />
      {mac.chromeAvailable && <MacSetupAction mac={mac} action="chrome" />}
    </section>
  );
}
