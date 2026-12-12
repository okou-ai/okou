import { Button, Input, cn } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  ExternalLink,
  Maximize,
  Monitor,
  MousePointer2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  closeStandaloneDesktop$,
  desktopHref,
  standaloneDesktop,
  type DesktopSignals,
} from "../../signals/remote-desktop.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

function DesktopPrompt({
  signals,
  name,
}: {
  readonly signals: DesktopSignals;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const phase = useGet(signals.phase$);
  const login = useSet(signals.login$);
  const retry = useSet(signals.retry$);
  if (phase === "watching" || phase === "controlling") {
    return null;
  }
  if (phase === "login" || phase === "password") {
    return (
      <form
        className="ph-no-capture grid w-full max-w-xs gap-4"
        autoComplete="off"
        onSubmit={(event) => {
          event.preventDefault();
          login(event.currentTarget);
        }}
      >
        <div className="grid gap-1">
          <h2 className="break-words text-base font-medium">
            {t(
              ($) => {
                return $.remoteDesktop.signInTo;
              },
              { name },
            )}
          </h2>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.remoteDesktop.privacy;
            })}
          </p>
        </div>
        {phase === "login" && (
          <label className="grid gap-1.5 text-sm font-medium">
            {t(($) => {
              return $.remoteDesktop.username;
            })}
            <Input
              name="username"
              autoCapitalize="none"
              spellCheck={false}
              autoComplete="off"
              required
            />
          </label>
        )}
        <label className="grid gap-1.5 text-sm font-medium">
          {t(($) => {
            return $.remoteDesktop.password;
          })}
          <Input type="password" name="password" autoComplete="off" required />
        </label>
        <Button type="submit">
          {t(($) => {
            return $.remoteDesktop.connect;
          })}
        </Button>
      </form>
    );
  }
  return (
    <div className="grid max-w-xs justify-items-center gap-4 text-center">
      <Monitor className="text-muted-foreground" size={26} aria-hidden />
      <p role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.remoteDesktop[phase];
        })}
      </p>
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

interface DesktopProps {
  readonly connectionId: string;
  readonly name: string;
  readonly signals: DesktopSignals;
  readonly popout?: boolean;
  readonly onClose: () => void;
}

export function RemoteDesktop({
  connectionId,
  name,
  signals,
  popout,
  onClose,
}: DesktopProps) {
  const { t } = useTranslation();
  const mount = useSet(signals.mount$);
  const phase = useGet(signals.phase$);
  const generation = useGet(signals.generation$);
  const toggle = useSet(signals.toggle$);
  const connected = phase === "watching" || phase === "controlling";
  const popoutLabel = t(($) => {
    return $.remoteDesktop.popout;
  });
  return (
    <section
      aria-label={t(($) => {
        return $.remoteDesktop.title;
      })}
      className="@container flex h-full min-h-0 w-full min-w-0 flex-1 flex-col bg-background"
    >
      <header className="flex min-h-14 shrink-0 items-center gap-1 border-b border-border/60 px-3">
        <Monitor
          aria-hidden
          size={16}
          className="shrink-0 text-muted-foreground"
        />
        <span
          className="min-w-0 flex-1 truncate px-1 text-sm font-medium"
          title={name}
        >
          {name}
        </span>
        {connected && (
          <>
            <span
              role="status"
              className="sr-only items-center gap-1.5 text-xs text-muted-foreground @[30rem]:not-sr-only @[30rem]:flex"
            >
              <span className="size-1.5 rounded-full bg-emerald-500" />
              {t(($) => {
                return $.remoteDesktop[phase];
              })}
            </span>
            <Button size="sm" variant="quiet" onClick={toggle}>
              <MousePointer2 size={14} aria-hidden />
              {phase === "controlling"
                ? t(($) => {
                    return $.remoteDesktop.release;
                  })
                : t(($) => {
                    return $.remoteDesktop.control;
                  })}
            </Button>
          </>
        )}
        {popout && (
          <a
            className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
            href={desktopHref(connectionId)}
            target="_blank"
            rel="noopener noreferrer"
            aria-label={popoutLabel}
            title={popoutLabel}
            onClick={onClose}
          >
            <ExternalLink size={16} />
          </a>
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
      </header>
      <div className="relative min-h-0 flex-1 overflow-hidden">
        <div
          key={generation}
          data-connection-id={connectionId}
          ref={mount}
          className={cn(
            "ph-no-capture absolute inset-0 bg-black",
            !connected && "invisible",
          )}
        />
        {!connected && (
          <div className="absolute inset-0 grid place-items-center overflow-auto p-6">
            <DesktopPrompt signals={signals} name={name} />
          </div>
        )}
      </div>
    </section>
  );
}

export function StandaloneDesktop({
  connectionId,
}: {
  readonly connectionId: string;
}) {
  const { t } = useTranslation();
  const close = useSet(closeStandaloneDesktop$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId && c.kind === "desktop";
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
      onClose={close}
    />
  );
}
