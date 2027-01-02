import { now } from "../../lib/time.ts";
import { NodeActions } from "../okou-page/remote-node-actions.tsx";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Bot, X, ChevronRight } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { AgentSessionSignals } from "../../signals/agent-device.ts";
import { openThreadRemote$ } from "../../signals/chat-page/panel-coordinator.ts";
import { canOpenBrowserPanel } from "../../signals/remote-device-directory.ts";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";
import { AgentStatus } from "../okou-page/agent-status.tsx";
import { AgentIcon } from "../okou-page/remote-agent.tsx";
import { ServiceChoices } from "../okou-page/remote-service-permissions.tsx";
import {
  useDeviceOnline,
  OfflineNode,
} from "../okou-page/remote-device-directory.tsx";
import { ComputerIdentity } from "../okou-page/computer-identity.tsx";
import { computers$ } from "../../signals/computer-signals.ts";

interface Props {
  readonly device: RemoteDirectoryDevice;
  readonly threadId: string | undefined;
  readonly deviceId: string;
  readonly path?: string;
  readonly projectId?: string;
  readonly inline?: boolean;
  readonly onRemove?: () => void;
  readonly chromeProfiles?: ReactNode;
  readonly agentSession?: {
    readonly session?: AgentSessionSignals;
  };
  readonly accessOnly?: boolean;
}

export function FolderDeviceMenu({
  children,
  ...props
}: Props & { readonly children: ReactNode }) {
  return (
    <Popover>
      {props.inline ? (
        <PopoverTrigger className="group inline-flex max-w-full rounded-md align-top">
          {children}
        </PopoverTrigger>
      ) : props.accessOnly ? (
        <PopoverTrigger className="group inline-flex max-w-full rounded-md align-middle">
          {children}
        </PopoverTrigger>
      ) : props.path ? (
        <PopoverTrigger className="flex min-w-0 items-center gap-1 rounded-lg p-1 hover:bg-state-hover data-[popup-open]:bg-state-hover">
          {children}
        </PopoverTrigger>
      ) : (
        <TooltipTrigger
          render={<PopoverTrigger className="group rounded-lg" />}
        >
          {children}
        </TooltipTrigger>
      )}
      <PopoverContent
        side={props.accessOnly ? "bottom" : "top"}
        align="start"
        sideOffset={5}
        className="w-64 max-w-[calc(100vw-1rem)] overflow-y-auto p-1"
      >
        <DeviceMenuContent {...props} />
      </PopoverContent>
    </Popover>
  );
}

function LiveAgentSessionMenuItem({
  session,
  deviceId,
  projectId,
  threadId,
}: {
  readonly session: AgentSessionSignals;
  readonly deviceId: string;
  readonly projectId?: string;
  readonly threadId: string | undefined;
}) {
  const { t } = useTranslation();
  const open = useSet(openThreadRemote$);
  const row = useGet(session.row$);
  return (
    <PopoverClose
      render={<PopoverItem />}
      onClick={() => {
        open(threadId, {
          deviceId,
          projectId,
          type: "agent",
          agentSession: session.name,
        });
      }}
    >
      <AgentIcon agent={row.agent} />
      <span className="min-w-0 flex-1 truncate">
        {t(($) => {
          return $.localAgent.openSession;
        })}
      </span>
      <AgentStatus session={row} />
    </PopoverClose>
  );
}

function AgentSessionMenuItem({
  agentSession,
  device,
  paired,
  projectId,
  threadId,
}: {
  readonly agentSession?: Props["agentSession"];
  readonly device: RemoteDirectoryDevice;
  readonly paired: RemoteDirectoryDevice["connections"][number];
  readonly projectId?: string;
  readonly threadId: string | undefined;
}) {
  const { t } = useTranslation();
  const open = useSet(openThreadRemote$);
  if (
    !agentSession ||
    device.sharedWithMe ||
    !paired.supportsAgent ||
    !paired.supportsTerminal
  ) {
    return null;
  }
  if (agentSession.session) {
    return (
      <LiveAgentSessionMenuItem
        session={agentSession.session}
        deviceId={paired.id}
        projectId={projectId}
        threadId={threadId}
      />
    );
  }
  return (
    <PopoverClose
      render={<PopoverItem />}
      onClick={() => {
        open(threadId, {
          deviceId: paired.id,
          projectId,
          type: "agent",
        });
      }}
    >
      <Bot />
      <span className="min-w-0 flex-1 truncate">
        {t(($) => {
          return $.remoteDevices.localAgents;
        })}
      </span>
    </PopoverClose>
  );
}

function DeviceMenuContent({
  device,
  threadId,
  deviceId,
  path,
  projectId,
  onRemove,
  chromeProfiles,
  agentSession,
  accessOnly,
}: Props) {
  const { t } = useTranslation();
  const open = useSet(openThreadRemote$);
  const target = { deviceId, projectId };
  const time = now();

  const paired = device.connections.find((c) => {
    return c.id === deviceId;
  });
  const online = useDeviceOnline(paired);
  const offline = online === false;
  const computer = useLastResolved(computers$)?.get(deviceId);
  const identity = computer && (
    <ComputerIdentity
      computer={computer}
      path={path}
      className="min-w-0 flex-1"
    />
  );
  return (
    <>
      <div className="mb-1 border-b border-divider pb-1">
        {offline ? (
          <div className="flex p-2">
            <OfflineNode
              name={device.displayName}
              lastSeen={paired?.lastSeenAt ?? undefined}
            >
              {identity}
            </OfflineNode>
          </div>
        ) : canOpenBrowserPanel(device, paired) ? (
          <PopoverClose
            className="flex w-full items-center gap-2 rounded-md p-2 text-left hover:bg-state-hover"
            onClick={() => {
              open(threadId, { ...target, type: "dashboard" });
            }}
          >
            {identity}
            <span className="flex shrink-0 items-center gap-1 text-xs text-muted-foreground">
              <ChevronRight size={14} aria-hidden />
            </span>
          </PopoverClose>
        ) : (
          <div className="p-2">{identity}</div>
        )}
      </div>
      {accessOnly ? (
        <ServiceChoices device={device} inline />
      ) : (
        <>
          {!offline && paired && (
            <div className="mb-1 border-b border-divider pb-1 empty:hidden">
              <AgentSessionMenuItem
                agentSession={agentSession}
                device={device}
                paired={paired}
                projectId={projectId}
                threadId={threadId}
              />
              <NodeActions device={device} connection={paired} time={time}>
                {(tab, Icon, label) => {
                  return (
                    <PopoverClose
                      render={<PopoverItem />}
                      onClick={() => {
                        open(threadId, { ...target, type: tab });
                      }}
                    >
                      <Icon />
                      {label}
                    </PopoverClose>
                  );
                }}
              </NodeActions>
            </div>
          )}
          {Boolean(device.services?.length) && (
            <>
              <div className="px-2 py-1 text-xs text-muted-foreground">
                {t(($) => {
                  return $.remoteDevices.quickAccess;
                })}
              </div>
              <ServiceChoices device={device} inline />
            </>
          )}
          {!offline &&
            device.software?.product === "desktop" &&
            deviceAccessAllowed(device, time) &&
            chromeProfiles}
          {onRemove && (
            <div className="mt-1 border-t border-divider pt-1">
              <PopoverClose render={<PopoverItem />} onClick={onRemove}>
                <X />
                {t(($) => {
                  return $.remoteDevices.removeReference;
                })}
              </PopoverClose>
            </div>
          )}
        </>
      )}
    </>
  );
}
