import { Button } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import {
  mountTerminal$,
  terminalView$,
  terminalAction$,
  reconnectTerminal$,
  terminalAttempt$,
} from "../../signals/remote-terminal.ts";

export function StandaloneTerminal({
  connectionId,
}: {
  readonly connectionId: string;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountTerminal$);
  const view = useGet(terminalView$);
  const generation = useGet(terminalAttempt$);
  const send = useSet(terminalAction$);
  const reconnect = useSet(reconnectTerminal$);
  const current = view.id;
  const phase = view.phase;
  const online = view.phase === "ready" || view.phase === "unavailable";
  return (
    <section className="flex h-full min-h-0 flex-1 flex-col">
      <TerminalHeader connectionId={connectionId} />
      {online && view.ids.length > 0 && (
        <div className="flex gap-1 overflow-x-auto p-2">
          {view.ids.map((id) => {
            return (
              <Button
                key={id}
                size="sm"
                variant={id === current ? "default" : "ghost"}
                aria-pressed={id === current}
                onClick={() => {
                  return send({ type: "attach", id });
                }}
              >
                {id.slice(0, 8)}
              </Button>
            );
          })}
        </div>
      )}
      {phase !== "ready" && (
        <div role="status" className="flex items-center gap-2 p-3 text-sm">
          {phase === "connecting"
            ? t(($) => {
                return $.webTerminal.connecting;
              })
            : phase === "denied"
              ? t(($) => {
                  return $.webTerminal.denied;
                })
              : phase === "unavailable"
                ? t(($) => {
                    return $.webTerminal.unavailable;
                  })
                : t(($) => {
                    return $.webTerminal.disconnected;
                  })}
          {!online && view.phase !== "connecting" && (
            <Button
              size="sm"
              onClick={() => {
                return reconnect();
              }}
            >
              {t(($) => {
                return $.webTerminal.retry;
              })}
            </Button>
          )}
        </div>
      )}
      {online && !current && (
        <p className="p-3 text-sm text-muted-foreground">
          {t(($) => {
            return $.webTerminal.hint;
          })}
        </p>
      )}
      <div className="min-h-0 flex-1 overflow-auto bg-black p-2">
        <div
          key={generation}
          ref={mount}
          data-connection-id={connectionId}
          data-resume={view.phase === "disconnected" ? view.id : undefined}
          className="h-full w-full"
        />
      </div>
    </section>
  );
}

function TerminalHeader({ connectionId }: { readonly connectionId: string }) {
  const { t } = useTranslation();
  const view = useGet(terminalView$);
  const current = view.id;
  const online = view.phase === "ready" || view.phase === "unavailable";
  const send = useSet(terminalAction$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const name = devices?.find((device) => {
    return device.id === connectionId;
  })?.displayName;
  return (
    <header className="flex flex-wrap items-center gap-2 border-b border-divider p-3">
      <strong className="truncate text-sm">
        {name ??
          t(($) => {
            return $.webTerminal.title;
          })}
      </strong>
      {online && (
        <>
          <Button
            size="sm"
            onClick={() => {
              return send({ type: "create" });
            }}
          >
            {t(($) => {
              return $.webTerminal.create;
            })}
          </Button>
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              return send({ type: "list" });
            }}
          >
            {t(($) => {
              return $.webTerminal.refresh;
            })}
          </Button>
          {current && (
            <>
              <span className="text-xs text-muted-foreground">
                {view.control
                  ? t(($) => {
                      return $.webTerminal.control;
                    })
                  : t(($) => {
                      return $.webTerminal.watching;
                    })}
              </span>
              {!view.control && (
                <Button
                  size="sm"
                  onClick={() => {
                    return send({ type: "take", id: current });
                  }}
                >
                  {t(($) => {
                    return $.webTerminal.take;
                  })}
                </Button>
              )}
              <Button
                size="sm"
                variant="outline"
                onClick={() => {
                  return send({ type: "end", id: current });
                }}
              >
                {t(($) => {
                  return $.webTerminal.end;
                })}
              </Button>
            </>
          )}
        </>
      )}
      <a
        className={buttonVariants({
          variant: "ghost",
          size: "sm",
          className: "ml-auto",
        })}
        href="/connectors?scope=remote-control"
      >
        {t(($) => {
          return $.webTerminal.leave;
        })}
      </a>
    </header>
  );
}
