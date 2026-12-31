import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Bot, PanelRightOpen, RotateCw } from "lucide-react";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
} from "@okouai/ui";
import { AgentIcon, Status } from "./remote-agent.tsx";
import { openThreadRemote$ } from "../../signals/chat-page/panel-coordinator.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  catalogRows,
  catalogHosts,
  catalogComputers$,
  openCatalogSession$,
  retryCatalog$,
} from "../../signals/agent-catalog.ts";

export function AgentSessionMenu({
  device,
  offline,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const hosts = catalogHosts(device);
  if (!hosts.length) {
    return null;
  }
  const title = t(($) => {
    return $.localAgent.home.title;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            className="@xl:col-start-2"
            aria-label={`${title} · ${device.displayName}`}
            showTooltip
            highlightWhenOpen
          />
        }
      >
        <Bot aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="end"
        className="ph-no-capture w-72 max-w-[var(--available-width)]"
      >
        {hosts.map((host) => {
          return (
            <AgentSessionGroup
              key={host.id}
              id={host.id}
              label={hosts.length > 1 ? host.name : title}
              offline={offline}
            />
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function useComputerSessions(id: string) {
  const computer = useGet(catalogComputers$)?.find((host) => {
    return host.id === id;
  });
  const reading = computer?.reading;
  const sessions = computer ? catalogRows(computer) : [];
  return { reading, sessions };
}

function AgentSessionGroup({
  id,
  label,
  offline,
}: {
  readonly id: string;
  readonly label: string;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const [, retry] = useLoadableSet(retryCatalog$);
  const open = useSet(openCatalogSession$);
  const panel = useSet(openThreadRemote$);
  const { reading, sessions } = useComputerSessions(id);
  const unavailable = offline || reading === "offline";
  return (
    <DropdownMenuGroup>
      <DropdownMenuLabel className="truncate">{label}</DropdownMenuLabel>
      {sessions.map((session) => {
        return (
          <DropdownMenuItem
            key={session.instanceId}
            onClick={() => {
              open(session);
            }}
          >
            <AgentIcon agent={session.agent} />
            <span className="flex-1 truncate">{session.name}</span>
            <Status session={session} />
          </DropdownMenuItem>
        );
      })}
      {!sessions.length && !unavailable && (
        <DropdownMenuItem
          onClick={() => {
            panel(undefined, { type: "agent", connectionId: id });
          }}
        >
          <PanelRightOpen />
          {t(($) => {
            return $.chat.sidebar.openInSidePanel;
          })}
        </DropdownMenuItem>
      )}
      {reading === "subscribing" && (
        <DropdownMenuItem disabled>
          {t(($) => {
            return $.localAgent.home.syncing;
          })}
        </DropdownMenuItem>
      )}
      {(reading === "disconnected" || reading === "verify") && (
        <DropdownMenuItem
          onClick={() => {
            detach(retry(id, reading === "verify", signal), Reason.DomCallback);
          }}
        >
          <RotateCw />
          {t(($) => {
            return reading === "verify"
              ? $.localAgent.home.verify
              : $.localAgent.home.retry;
          })}
        </DropdownMenuItem>
      )}
      {unavailable && !sessions.length && (
        <DropdownMenuItem disabled>
          {t(($) => {
            return $.localAgent.home.offline;
          })}
        </DropdownMenuItem>
      )}
    </DropdownMenuGroup>
  );
}
