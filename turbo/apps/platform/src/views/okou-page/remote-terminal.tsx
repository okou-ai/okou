import { RemoteViewport } from "./remote-viewport.tsx";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  Button,
  DropdownMenuItem,
  DropdownMenuSeparator,
  cn,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { Plus, SquareTerminal, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { closeRemotePanel$ } from "../../signals/remote-desktop.ts";
import {
  standaloneTerminal,
  type TerminalSignals,
} from "../../signals/remote-terminal.ts";
import { StandaloneSessionHeader } from "./standalone-session-header.tsx";
import { TerminalLink } from "./terminal-link.tsx";

interface TerminalProps {
  readonly connectionId: string;
  readonly signals: TerminalSignals;
  readonly onClose: () => void;
  readonly embedded?: boolean;
  readonly preview?: boolean;
}

export function StandaloneTerminal({
  connectionId,
}: Pick<TerminalProps, "connectionId">) {
  const close = useSet(closeRemotePanel$);
  return (
    <RemoteTerminal
      connectionId={connectionId}
      signals={standaloneTerminal}
      onClose={close}
    />
  );
}

function TerminalHeader({ connectionId, signals, onClose }: TerminalProps) {
  const { t } = useTranslation();
  const {
    id: current,
    ids,
    titles,
    phase,
    latency,
  } = useGet(signals.terminalView$);
  const send = useSet(signals.terminalAction$);
  const createLabel = t(($) => {
    return $.webTerminal.create;
  });
  const create = () => {
    send({ type: "create" });
  };
  const tabs = ids.map((id, index) => {
    return {
      id,
      title:
        titles?.[id]?.trim() ||
        t(
          ($) => {
            return $.webTerminal.numbered;
          },
          { number: index + 1 },
        ),
      icon: <Terminal size={14} aria-hidden />,
      detail: (
        <span className="font-mono text-xs text-muted-foreground">
          {id.slice(0, 8)}
        </span>
      ),
      select: () => {
        send({ type: "attach", id });
      },
    };
  });
  return (
    <StandaloneSessionHeader
      connectionId={connectionId}
      icon={
        <SquareTerminal
          size={16}
          aria-hidden
          className="shrink-0 text-muted-foreground"
        />
      }
      label={t(($) => {
        return $.webTerminal.title;
      })}
      online={phase === "ready" || phase === "unavailable"}
      latency={latency}
      tabs={tabs}
      current={current}
      createLabel={createLabel}
      create={create}
      chooseLabel={t(($) => {
        return $.webTerminal.choose;
      })}
      optionsLabel={t(($) => {
        return $.webTerminal.options;
      })}
      options={
        current && (
          <>
            <DropdownMenuItem onClick={create}>
              <Plus />
              {createLabel}
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            <DropdownMenuItem
              className="text-destructive"
              onClick={() => {
                send({ type: "end", id: current });
              }}
            >
              {t(($) => {
                return $.webTerminal.end;
              })}
            </DropdownMenuItem>
          </>
        )
      }
      onClose={onClose}
    />
  );
}
export function RemoteTerminal(props: TerminalProps) {
  const { connectionId, signals } = props;
  const { t } = useTranslation();
  const mount = useSet(signals.mount$);
  const view = useGet(signals.terminalView$);
  const signal = useViewSignal();

  const reconnect = useSet(signals.open$);
  const { phase, id } = view;
  const online = phase === "ready" || phase === "unavailable";
  return (
    <RemoteViewport
      embedded={props.embedded}
      label={t(($) => {
        return $.webTerminal.title;
      })}
    >
      {!props.embedded && <TerminalHeader {...props} />}
      {id && <TerminalLink signals={signals} />}
      {phase !== "ready" && (
        <div role="status" className="flex items-center gap-2 p-3 text-sm">
          {phase === "connecting" &&
            t(($) => {
              return $.webTerminal.connecting;
            })}
          {phase === "disconnected" &&
            t(($) => {
              return $.webTerminal.disconnected;
            })}
          {phase === "denied" &&
            t(($) => {
              return $.webTerminal.denied;
            })}
          {phase === "unavailable" &&
            t(($) => {
              return $.webTerminal.unavailable;
            })}
          {!online && phase !== "connecting" && (
            <Button
              size="sm"
              onClick={() => {
                reconnect(connectionId, signal);
              }}
            >
              {t(($) => {
                return $.webTerminal.retry;
              })}
            </Button>
          )}
        </div>
      )}
      <div
        className={cn(
          "min-h-0 flex-1",
          props.preview
            ? "overflow-clip [container-type:size] [&_canvas]:m-0! [&_canvas]:[translate:var(--terminal-crop)]"
            : "overflow-auto",
          // The old grid can overflow while the controller measures the new
          // one. A temporary scrollbar would cost a row or column until the
          // next input. Viewers still need scrollbars for the host's grid.
          view.control && "[scrollbar-width:none]",
        )}
      >
        <div
          ref={mount}
          data-embedded={props.embedded || undefined}
          className={cn(
            "relative h-full w-full caret-transparent outline-none mac-window:select-text",
            props.preview && "[&>div]:py-0",
            !id && "invisible",
          )}
        />
      </div>
    </RemoteViewport>
  );
}
