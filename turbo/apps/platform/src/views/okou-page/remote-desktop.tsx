import { ClipboardSizeError } from "../../lib/desktop/clipboard.ts";
import { captureHeights } from "../../signals/remote-desktop-client.ts";
import { Collapsible } from "@base-ui/react/collapsible";
import {
  Button,
  Card,
  ToggleButton,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuCheckboxItem,
  DropdownMenuCheckboxItemIndicator,
  DropdownMenuItem,
  DropdownMenuSeparator,
  TooltipHint,
  cn,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import {
  Activity,
  ChevronDown,
  ChevronRight,
  CircleAlert,
  ExternalLink,
  LogOut,
  Maximize,
  Monitor,
  MousePointer2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  closeRemotePanel$,
  desktopHref,
  standaloneDesktop,
  type DesktopSignals,
} from "../../signals/remote-desktop.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  DesktopStatistics,
  DesktopMenuStats,
} from "./remote-desktop-statistics.tsx";
import { PrivacyChoices } from "./remote-desktop-privacy.tsx";
import { RemoteSessionBar } from "./remote-session-bar.tsx";

function DesktopPrompt({
  signals,
  connectionId,
  name,
  onClose,
}: Pick<DesktopProps, "signals" | "connectionId" | "name" | "onClose">) {
  const { t } = useTranslation();
  const phase = useGet(signals.phase$);
  const retry = useSet(signals.retry$);
  const answer = useSet(signals.answerHandoff$);
  const retry1080p = useSet(signals.retry1080p$);
  const higherResolution = useGet(signals.higherResolution$) === connectionId;
  const offer1080p =
    higherResolution &&
    (phase === "nativeUnavailable" ||
      phase === "disconnected" ||
      phase === "connectionFailed");
  if (phase === "watching" || phase === "controlling") {
    return null;
  }
  const peer = typeof phase === "object" ? phase.device : undefined;
  const device =
    peer === "browser" || peer === "other"
      ? t(($) => {
          return $.remoteDesktop[peer];
        })
      : peer;
  if (typeof phase === "object" && phase.kind === "confirm") {
    return (
      <div
        role="alertdialog"
        aria-label={name}
        className="grid max-w-xs justify-items-center gap-4 text-center"
      >
        <p className="text-sm">
          {t(
            ($) => {
              return $.remoteDesktop.confirmHandoff;
            },
            { device, name },
          )}
        </p>
        <div className="flex flex-wrap justify-center gap-2">
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              onClose();
            }}
          >
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </Button>
          <Button
            size="sm"
            onClick={() => {
              answer(true);
            }}
          >
            {t(($) => {
              return $.remoteDesktop.takeOver;
            })}
          </Button>
        </div>
      </div>
    );
  }
  return (
    <div className="grid w-full max-w-xs justify-items-center gap-4 text-center">
      <Monitor className="text-muted-foreground" size={26} aria-hidden />
      <p role="status" className="text-sm text-muted-foreground">
        {typeof phase === "object"
          ? t(
              ($) => {
                return $.remoteDesktop.replaced;
              },
              { device },
            )
          : t(($) => {
              return higherResolution && phase === "nativeUnavailable"
                ? $.remoteDesktop.resolutionFailed
                : $.remoteDesktop[phase];
            })}
      </p>
      {offer1080p && (
        <Button
          size="sm"
          className="h-auto min-h-8 whitespace-normal"
          onClick={retry1080p}
        >
          {t(($) => {
            return $.remoteDesktop.retry1080p;
          })}
        </Button>
      )}
      {phase !== "connecting" && (
        <Button variant="outline" size="sm" onClick={retry}>
          {t(($) => {
            return $.remoteDesktop.retry;
          })}
        </Button>
      )}
    </div>
  );
}

function DesktopControl({
  signals,
  active,
}: {
  readonly signals: DesktopSignals;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const toggle = useSet(signals.toggle$);
  return (
    <ToggleButton
      aria-label={t(($) => {
        return $.remoteDesktop.input;
      })}
      title={
        active
          ? t(($) => {
              return $.remoteDesktop.release;
            })
          : t(($) => {
              return $.remoteDesktop.control;
            })
      }
      selected={active}
      onClick={toggle}
      className={cn(
        "size-8 shrink-0 justify-center p-0",
        !active ? "border-transparent bg-transparent" : "hover:bg-primary/20",
      )}
    >
      <MousePointer2
        size={16}
        aria-hidden
        className={cn(active && "fill-current")}
      />
    </ToggleButton>
  );
}

function DisplayChoices({
  signals,
  compact,
}: Pick<DesktopProps, "signals"> & { readonly compact?: boolean }) {
  const { t } = useTranslation();
  const catalog = useGet(signals.displays$);
  const select = useSet(signals.selectDisplay$);
  if (!catalog || catalog.displays.length < (catalog.selected ? 2 : 1)) {
    return null;
  }
  const label = t(($) => {
    return $.remoteDesktop.displays;
  });
  const choices = (
    <DropdownMenuRadioGroup
      value={String(catalog.selected)}
      onValueChange={(id: string) => {
        select(Number(id));
      }}
    >
      {catalog.displays.map((display) => {
        return (
          <DropdownMenuRadioItem
            key={display.id}
            value={String(display.id)}
            disabled={Boolean(catalog.privacy?.pending)}
            closeOnClick
          >
            <span>
              {t(
                ($) => {
                  return $.remoteDesktop.displayNumber;
                },
                { number: display.id },
              )}
              {display.primary && (
                <span className="ms-1 text-xs text-muted-foreground">
                  {t(($) => {
                    return $.remoteDesktop.primaryDisplay;
                  })}
                </span>
              )}
            </span>
            <span className="ms-auto text-xs tabular-nums text-muted-foreground">
              {display.width} × {display.height}
            </span>
            <DropdownMenuRadioItemIndicator />
          </DropdownMenuRadioItem>
        );
      })}
    </DropdownMenuRadioGroup>
  );
  if (compact) {
    return (
      <DropdownMenuSub>
        <DropdownMenuSubTrigger>
          <Monitor />
          {label}
        </DropdownMenuSubTrigger>
        <DropdownMenuSubContent>{choices}</DropdownMenuSubContent>
      </DropdownMenuSub>
    );
  }
  return (
    <>
      <div className="px-2 py-1.5 text-xs text-muted-foreground">{label}</div>
      {choices}
      <DropdownMenuSeparator />
      <div className="px-2 pt-1.5 text-xs font-medium">
        {t(($) => {
          return $.remoteDesktop.resolution;
        })}
      </div>
    </>
  );
}

function CaptureResolution({
  signals,
  connectionId,
  compact,
}: Pick<DesktopProps, "signals" | "connectionId"> & {
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const current = useGet(signals.resolution$);
  const catalog = useGet(signals.displays$);
  const select = useSet(signals.selectResolution$);
  if (current === undefined) {
    return null;
  }
  const label = t(($) => {
    return $.remoteDesktop.resolution;
  });
  function format(height: number) {
    return height === 2160 ? "4K" : `${height}p`;
  }
  const choices = (
    <>
      <div className="max-w-56 px-2 py-1.5 text-xs text-muted-foreground">
        {catalog?.privacy
          ? t(($) => {
              return $.remoteDesktop.resolutionLive;
            })
          : t(($) => {
              return $.remoteDesktop.resolutionHint;
            })}
      </div>
      <DropdownMenuRadioGroup
        value={String(current)}
        onValueChange={(next: string) => {
          const height = captureHeights.find((value) => {
            return String(value) === next;
          });
          if (height !== undefined) {
            select(connectionId, height);
          }
        }}
      >
        {captureHeights.map((height) => {
          return (
            <DropdownMenuRadioItem
              key={height}
              value={String(height)}
              disabled={Boolean(
                catalog?.privacy && (!catalog.ready || catalog.privacy.pending),
              )}
              closeOnClick
            >
              {format(height)}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          );
        })}
      </DropdownMenuRadioGroup>
    </>
  );
  if (compact) {
    return (
      <DropdownMenuSub>
        <DropdownMenuSubTrigger>
          <Monitor />
          {label}
        </DropdownMenuSubTrigger>
        <DropdownMenuSubContent>{choices}</DropdownMenuSubContent>
      </DropdownMenuSub>
    );
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        aria-label={label}
        title={label}
        className={buttonVariants({ variant: "outline", size: "sm" })}
      >
        <Monitor size={16} aria-hidden />
        {format(current)}
        <ChevronDown aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" localPortal>
        <DisplayChoices signals={signals} />
        {choices}
        <PrivacyChoices signals={signals} />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function DesktopMenu({
  signals,
  connectionId,
  active,
  onClose,
}: Pick<DesktopProps, "signals" | "onClose" | "connectionId"> & {
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const toggle = useSet(signals.toggle$);
  return (
    <>
      <DropdownMenuCheckboxItem
        checked={active}
        onCheckedChange={toggle}
        closeOnClick
      >
        <MousePointer2 />
        {t(($) => {
          return $.remoteDesktop.input;
        })}
        <DropdownMenuCheckboxItemIndicator className="text-primary" />
      </DropdownMenuCheckboxItem>
      <DisplayChoices signals={signals} compact />
      <CaptureResolution
        signals={signals}
        connectionId={connectionId}
        compact
      />
      <PrivacyChoices signals={signals} compact />
      <Collapsible.Root>
        <DropdownMenuItem
          closeOnClick={false}
          nativeButton
          render={<Collapsible.Trigger />}
          className="group w-full"
        >
          <Activity />
          {t(($) => {
            return $.remoteDesktop.stats;
          })}
          <ChevronRight className="ml-auto text-muted-foreground group-aria-expanded:rotate-90" />
        </DropdownMenuItem>
        <Collapsible.Panel className="px-2 py-1.5">
          <DesktopMenuStats signals={signals} />
        </Collapsible.Panel>
      </Collapsible.Root>
      <DropdownMenuSeparator />
      <DropdownMenuItem onClick={onClose}>
        <LogOut />
        {t(($) => {
          return $.remoteDesktop.disconnect;
        })}
      </DropdownMenuItem>
    </>
  );
}

interface DesktopProps {
  readonly connectionId: string;
  readonly name: string;
  readonly signals: DesktopSignals;
  readonly popout?: boolean;
  readonly embedded?: boolean;
  readonly onClose: () => void;
}

function ClipboardBar({ signals }: { readonly signals: DesktopSignals }) {
  const { t } = useTranslation();
  const operation = useLoadable(signals.clipboardOperation$);
  const percent = useGet(signals.clipboardProgress$);
  const confirm = useSet(signals.confirmClipboard$);
  const restart = useSet(signals.restartClipboard$);
  const connected = useGet(signals.clipboardConnected$);
  const dismiss = useSet(signals.dismissNotice$);
  const notice = operation.state === "hasData" ? operation.data : null;
  if (operation.state === "hasData" && !notice) {
    return null;
  }
  return (
    <div className="absolute inset-x-2 bottom-2 flex justify-center pointer-events-none">
      <Card
        role={operation.state === "hasError" ? "alert" : "status"}
        className="pointer-events-auto flex min-w-0 max-w-md items-center gap-2 p-3 text-sm"
      >
        {operation.state === "loading" && (
          <>
            <span>
              {t(($) => {
                return $.remoteDesktop.clipTransfer;
              })}{" "}
              {percent}%
            </span>
            <Button
              size="sm"
              variant="outline"
              onClick={() => {
                restart();
              }}
            >
              {t(($) => {
                return $.chat.actions.cancel;
              })}
            </Button>
          </>
        )}
        {operation.state === "hasError" && (
          <>
            <CircleAlert
              size={16}
              aria-hidden
              className="shrink-0 text-destructive"
            />
            <div className="min-w-0">
              <p className="font-medium">
                {t(($) => {
                  return !connected
                    ? $.remoteDesktop.clipDisconnected
                    : operation.error instanceof ClipboardSizeError
                      ? $.remoteDesktop.clipTooLarge
                      : $.remoteDesktop.clipFailed;
                })}
              </p>
              {connected && (
                <p className="text-xs text-muted-foreground">
                  {t(($) => {
                    return operation.error instanceof ClipboardSizeError
                      ? $.remoteDesktop.clipLimits
                      : $.remoteDesktop.clipTryAgain;
                  })}
                </p>
              )}
            </div>
            {!connected && (
              <Button size="sm" variant="outline" onClick={restart}>
                {t(($) => {
                  return $.remoteDesktop.retry;
                })}
              </Button>
            )}
          </>
        )}
        {notice?.kind === "download" && (
          <bdi className="truncate">{notice.name}</bdi>
        )}
        {notice && (
          <Button
            size="sm"
            variant="outline"
            onClick={() => {
              detach(confirm(notice), Reason.DomCallback);
            }}
          >
            {notice.kind === "download"
              ? t(($) => {
                  return $.artifacts.actions.download;
                })
              : notice.kind === "paste"
                ? t(($) => {
                    return $.remoteDesktop.clipPaste;
                  })
                : t(($) => {
                    return $.remoteDesktop.clipCopy;
                  })}
          </Button>
        )}
        {operation.state !== "loading" && (
          <Button
            aria-label={t(($) => {
              return $.actions.close;
            })}
            size="icon-sm"
            variant="quiet"
            onClick={() => {
              dismiss();
            }}
          >
            <X size={14} />
          </Button>
        )}
      </Card>
    </div>
  );
}

export function RemoteDesktop({
  connectionId,
  name,
  signals,
  popout,
  embedded,
  onClose,
}: DesktopProps) {
  const { t } = useTranslation();
  const mount = useSet(signals.mount$);
  const phase = useGet(signals.phase$);
  const generation = useGet(signals.generation$);
  const catalog = useGet(signals.displays$);
  const connected = phase === "watching" || phase === "controlling";
  return (
    <section
      aria-label={t(($) => {
        return $.remoteDesktop.title;
      })}
      className="@container flex h-full min-h-0 w-full min-w-0 flex-1 flex-col bg-background"
    >
      {!embedded && (
        <header className="flex min-h-14 shrink-0 items-center gap-1 border-b border-border/60 px-3">
          <Monitor
            aria-hidden
            size={16}
            className="shrink-0 text-muted-foreground"
          />
          <span
            className="min-w-0 flex-1 truncate px-1 text-sm font-medium tabular-nums"
            title={name}
          >
            {name}
          </span>
          <RemotePanelActions
            popout={popout ? desktopHref(connectionId) : undefined}
            onClose={onClose}
          />
        </header>
      )}
      {connected && (
        <RemoteSessionBar
          covered={catalog?.privacy && catalog.privacy.current !== "off"}
          controlling={phase === "controlling"}
          statistics={<DesktopStatistics signals={signals} />}
          menu={
            <DesktopMenu
              connectionId={connectionId}
              signals={signals}
              active={phase === "controlling"}
              onClose={onClose}
            />
          }
        >
          <div className="flex items-center gap-2">
            <CaptureResolution signals={signals} connectionId={connectionId} />
            <DesktopControl
              signals={signals}
              active={phase === "controlling"}
            />
            {embedded && (
              <Button size="sm" variant="outline" onClick={onClose}>
                {t(($) => {
                  return $.remoteDesktop.disconnect;
                })}
              </Button>
            )}
          </div>
        </RemoteSessionBar>
      )}
      <div className="ph-no-capture relative min-h-0 flex-1 overflow-hidden">
        <div
          key={generation}
          data-connection-id={connectionId}
          ref={mount}
          className={cn(
            "absolute inset-0 flex items-center justify-center bg-[#000000] [container-type:size]",
            !connected && "invisible",
          )}
        />
        {connected && catalog && !catalog.ready && (
          <div
            role="status"
            className="absolute inset-0 grid place-items-center p-6 text-center text-sm text-on-filled"
          >
            {t(($) => {
              if (catalog.selected) {
                return $.remoteDesktop.connecting;
              }
              return catalog.displays.length
                ? $.remoteDesktop.displayRemoved
                : $.remoteDesktop.waitingForDisplay;
            })}
          </div>
        )}
        {phase === "controlling" && <ClipboardBar signals={signals} />}
        {!connected && (
          <div className="absolute inset-0 grid place-items-center overflow-auto p-6">
            <DesktopPrompt
              signals={signals}
              connectionId={connectionId}
              name={name}
              onClose={onClose}
            />
          </div>
        )}
      </div>
    </section>
  );
}

export function StandaloneDesktop({
  connectionId,
  popout,
}: {
  readonly connectionId: string;
  readonly popout?: boolean;
}) {
  const { t } = useTranslation();
  const close = useSet(closeRemotePanel$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
  return (
    <RemoteDesktop
      connectionId={connectionId}
      name={
        device?.displayName ??
        t(($) => {
          return $.remoteDesktop.title;
        })
      }
      signals={standaloneDesktop}
      popout={popout}
      onClose={close}
    />
  );
}

export function RemotePanelActions({
  popout,
  onClose,
}: {
  readonly popout?: string | (() => void);
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const popoutLabel = t(($) => {
    return $.remoteDesktop.popout;
  });
  return (
    <>
      {typeof popout === "function" && (
        <Button
          showTooltip
          variant="quiet"
          size="icon-sm"
          aria-label={t(($) => {
            return $.remoteDesktop.popoutWindow;
          })}
          onClick={() => {
            popout();
            onClose();
          }}
        >
          <ExternalLink size={16} />
        </Button>
      )}
      {typeof popout === "string" && (
        <TooltipHint
          render={
            <a
              className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
              href={popout}
              target="_blank"
              rel="noopener noreferrer"
              aria-label={popoutLabel}
              onClick={onClose}
            >
              <ExternalLink size={16} />
            </a>
          }
        >
          {popoutLabel}
        </TooltipHint>
      )}
      <Button
        showTooltip
        variant="quiet"
        size="icon-sm"
        aria-label={t(($) => {
          return $.remoteDesktop.fullscreen;
        })}
        onClick={(event) => {
          const panel = event.currentTarget.closest("section");
          if (panel) {
            detach(
              document.fullscreenElement
                ? document.exitFullscreen()
                : panel.requestFullscreen(),
              Reason.DomCallback,
              "Toggle desktop fullscreen",
            );
          }
        }}
      >
        <Maximize size={16} />
      </Button>
      <Button
        showTooltip
        variant="quiet"
        size="icon-sm"
        aria-label={t(($) => {
          return $.remoteDesktop.disconnect;
        })}
        onClick={onClose}
      >
        <X size={16} />
      </Button>
    </>
  );
}
