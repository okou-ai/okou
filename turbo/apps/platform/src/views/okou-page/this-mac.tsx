import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  Laptop,
  LockKeyhole,
  MoreHorizontal,
  MousePointer2,
  Puzzle,
  Settings,
  SquareTerminal,
} from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { DesktopComputer } from "../../lib/desktop-chat.ts";
import {
  thisMac$,
  openMacPanel$,
  openMacViewer$,
} from "../../signals/desktop-computer.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { now } from "../../lib/time.ts";
import { Link } from "../router/link.tsx";
import { computerSectionClassName } from "./computer-section.tsx";
import { getNodeCapabilities } from "./remote-node-actions.tsx";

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

function dot(mac: DesktopComputer) {
  return !mac.permissionsReady || mac.status === "error"
    ? "bg-amber-500"
    : mac.status === "online"
      ? "bg-emerald-500"
      : "bg-muted-foreground";
}

export function MacRailStatus() {
  const mac = useGet(thisMac$);
  return mac ? <MacLink mac={mac} /> : null;
}

function MacLink({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const status = useMacStatus(mac);
  return (
    <Link
      pathname={ROUTES.computers}
      title={`${mac.name} · ${status}`}
      className="group flex w-full flex-col items-center gap-0.5 rounded-lg text-sidebar-foreground outline-hidden focus-visible:ring-2 focus-visible:ring-ring"
    >
      <span className="relative inline-flex size-9 items-center justify-center rounded-lg group-hover:bg-state-hover">
        <Laptop size={19} className="opacity-70" />
        <span
          className={cn(
            "absolute right-1.5 bottom-2 size-2 rounded-full ring-1 ring-background",
            dot(mac),
          )}
        />
      </span>
      <span className="max-w-full truncate text-[10px] font-medium leading-[14px]">
        {t(($) => {
          return $.thisMac.title;
        })}
      </span>
      <span className="sr-only">{status}</span>
    </Link>
  );
}

export function MacMenuItems({ mac }: { readonly mac: DesktopComputer }) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
  const online = mac.status === "online";
  return (
    <>
      <DropdownMenuItem
        disabled={
          mac.busy ||
          !mac.permissionsReady ||
          ["disabled", "connecting", "stopping"].includes(mac.status)
        }
        onClick={() => {
          open(online ? "offline" : "online");
        }}
      >
        {t(($) => {
          return online ? $.thisMac.goOffline : $.thisMac.goOnline;
        })}
      </DropdownMenuItem>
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
    </>
  );
}

export function MacActions({
  mac,
  children,
}: {
  readonly mac: DesktopComputer;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const open = useSet(openMacPanel$);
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
        <Settings size={16} />
      </Button>
      {children ?? (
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
            <MoreHorizontal size={16} />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <MacMenuItems mac={mac} />
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </>
  );
}

export function MacCard({
  mac,
  name,
  children,
}: {
  readonly mac: DesktopComputer;
  readonly name: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const status = useMacStatus(mac);
  const open = useSet(openMacPanel$);
  const connected = mac.chromeProfiles > 0;
  return (
    <section
      className={computerSectionClassName}
      aria-label={t(($) => {
        return $.thisMac.title;
      })}
    >
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <div className="flex min-w-0 flex-1 basis-64 items-center gap-3">
          <div className="flex size-12 shrink-0 items-center justify-center rounded-xl bg-nested-fill">
            <Laptop size={28} strokeWidth={1.4} />
          </div>
          <div className="grid min-w-0 gap-1">
            <div className="flex min-w-0 items-center gap-2">
              <h2 className="truncate text-base font-semibold" title={name}>
                {name}
              </h2>
              <span className="shrink-0 rounded-md bg-muted px-1.5 text-[11px]/4 text-muted-foreground">
                {t(($) => {
                  return $.thisMac.title;
                })}
              </span>
            </div>
            <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-muted-foreground">
              <span className={cn("size-1.5 rounded-full", dot(mac))} />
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
                <button
                  type="button"
                  className="flex items-center gap-1 hover:text-foreground"
                  onClick={() => {
                    open("permissions");
                  }}
                >
                  <LockKeyhole size={12} />
                  {mac.access}
                </button>
              )}
            </div>
          </div>
        </div>
        <div className="ml-auto flex items-center gap-1">{children}</div>
      </div>
      <div
        className={cn(
          "grid gap-4 border-t border-divider pt-4",
          mac.chromeAvailable && "@2xl:grid-cols-2",
        )}
      >
        <div className="flex min-w-0 items-center gap-3">
          <span className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-nested-fill">
            <MousePointer2 size={20} />
          </span>
          <div className="min-w-0 flex-1">
            <h3 className="text-sm font-medium">
              {t(($) => {
                return $.remoteControlSetup.computerUse;
              })}
            </h3>
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return mac.permissionsReady
                  ? $.thisMac.granted
                  : $.thisMac.permissionHint;
              })}
            </p>
          </div>
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              open("permissions");
            }}
          >
            {t(($) => {
              return mac.permissionsReady ? $.thisMac.manage : $.thisMac.setUp;
            })}
          </Button>
        </div>
        {mac.chromeAvailable && (
          <div className="flex min-w-0 items-center gap-3 @2xl:border-l @2xl:border-divider @2xl:pl-4">
            <span className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-nested-fill">
              <Puzzle size={20} />
            </span>
            <div className="min-w-0 flex-1">
              <h3 className="text-sm font-medium">
                {t(($) => {
                  return $.thisMac.chrome;
                })}
              </h3>
              <p className="text-xs text-muted-foreground">
                {t(($) => {
                  return connected ? $.thisMac.connected : $.thisMac.chromeHint;
                })}
              </p>
            </div>
            <Button
              variant="outline"
              size="sm"
              onClick={() => {
                open("chrome");
              }}
            >
              {t(($) => {
                return connected ? $.thisMac.manage : $.thisMac.install;
              })}
            </Button>
          </div>
        )}
      </div>
    </section>
  );
}

// A URL from another person must not start a shell. Require a user gesture.
export function MacViewerPrompt({
  connectionId,
  action,
  onClose,
}: {
  readonly connectionId: string;
  readonly action: "desktop" | "terminal";
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const open = useSet(openMacViewer$);
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
  const connection = device?.connections.find((c) => {
    return c.id === connectionId;
  });
  const available = getNodeCapabilities(device, connection, now(), mac)[action];
  return (
    <div className="flex min-w-0 flex-1 flex-col items-center justify-center gap-3 p-5">
      <h2 className="max-w-full truncate text-base font-medium">
        {device?.displayName}
      </h2>
      {available ? (
        <Button
          onClick={() => {
            open(action, connectionId);
            onClose();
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
    </div>
  );
}
