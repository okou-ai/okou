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
import { SettingsGroup, SettingsRow } from "../settings-list.tsx";

function useMacStatus(mac: DesktopComputer) {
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

function macStatusDot(mac: DesktopComputer) {
  return !mac.permissionsReady || mac.status === "error"
    ? "bg-amber-500"
    : mac.status === "online"
      ? "bg-emerald-500"
      : "bg-muted-foreground";
}

/** A computer's state in one line, the same wherever its row appears. */
export function MacStatusText({ mac }: { readonly mac: DesktopComputer }) {
  const status = useMacStatus(mac);
  return (
    <span className="inline-flex items-center gap-1.5">
      <span
        aria-hidden="true"
        className={cn("size-1.5 shrink-0 rounded-full", macStatusDot(mac))}
      />
      <span>{status}</span>
    </span>
  );
}

function MacActions({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  return (
    <>
      <Button
        variant="quiet"
        size="sm"
        className="@max-md/list-group:-ml-3"
        onClick={() => {
          open("logs");
        }}
      >
        <SquareTerminal />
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
      {mac.canCheckForUpdates && (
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
            <DropdownMenuItem
              onClick={() => {
                open("updates");
              }}
            >
              {t(($) => {
                return $.thisMac.updates;
              })}
            </DropdownMenuItem>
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
    <SettingsRow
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
    </SettingsRow>
  );
}

function MacStatus({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  return (
    <div className="flex flex-wrap items-center gap-x-1.5 gap-y-1">
      <MacStatusText mac={mac} />
      <span aria-hidden="true">·</span>
      <span className="tabular-nums">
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
          size="xs"
          className="-my-1 font-normal text-muted-foreground"
          onClick={() => {
            open("permissions");
          }}
        >
          <LockKeyhole />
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
    <SettingsGroup
      label={t(($) => {
        return $.thisMac.title;
      })}
    >
      <SettingsRow
        below
        icon={Laptop}
        title={
          <div className="truncate mac-window:select-text" title={mac.name}>
            {mac.name}
          </div>
        }
        description={<MacStatus mac={mac} />}
      >
        <MacActions mac={mac} />
      </SettingsRow>
      <MacSetupAction mac={mac} action="permissions" />
      {mac.chromeAvailable && <MacSetupAction mac={mac} action="chrome" />}
    </SettingsGroup>
  );
}
