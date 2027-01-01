import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { ChromeProfilePicker } from "./chrome-profile-picker.tsx";
import { InlineReferenceContent, inlineReferenceVariants } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Bot, ChevronDown, Laptop, Smartphone } from "lucide-react";
import { liveAgentSessions$ } from "../../signals/agent-catalog.ts";
import {
  agentSessionKey,
  type AgentSessionSignals,
} from "../../signals/agent-device.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type { LocalAgentChip } from "../../signals/okou-page/composer-local-agent-mention-node.ts";
import type { DeviceChip } from "../../signals/okou-page/composer-device-mention-node.ts";
import {
  remoteDeviceDirectory$,
  deviceAccessAllowed,
} from "../../signals/remote-devices.ts";
import { useDeviceAccessTime } from "./device-access-expiry.tsx";
import { AgentIcon } from "./remote-agent.tsx";
import { FolderDeviceMenu } from "../projects/folder-device-menu.tsx";
import { LocalFolderStatusDot } from "../projects/composer-project.tsx";

function LiveAgentSessionIcon({
  session,
  size,
}: {
  readonly session: AgentSessionSignals;
  readonly size: number;
}) {
  const agent = useGet(session.agent$);
  return <AgentIcon agent={agent} size={size} />;
}

function AgentSessionReference({
  part,
  threadId,
  onRemove,
}: {
  readonly part: Pick<LocalAgentChip, "deviceId" | "name">;
  readonly threadId: string | undefined;
  readonly onRemove?: () => void;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const time = useDeviceAccessTime();
  const session = useGet(liveAgentSessions$).get(
    agentSessionKey(part.deviceId, part.name),
  );
  const device = devices?.find((item) => {
    return item.id === part.deviceId;
  });
  const connection =
    device?.connections.find((c) => {
      return c.id === part.deviceId;
    }) ?? device?.connections[0];
  const chip = (
    <span
      className={inlineReferenceVariants({
        interactive: Boolean(connection),
        className: "ph-no-capture max-w-full select-none",
      })}
    >
      {session ? (
        <LiveAgentSessionIcon session={session} size={14} />
      ) : (
        <Bot size={14} aria-hidden />
      )}
      {device && connection && (
        <LocalFolderStatusDot
          status={
            deviceAccessAllowed(device, time) ? "allowed" : "needs-access"
          }
        />
      )}
      <span className="max-w-40 truncate">@{part.name}</span>
      {device && (
        <span className="max-w-28 truncate text-muted-foreground">
          {device.displayName}
        </span>
      )}
      {connection && (
        <ChevronDown
          size={13}
          className="group-data-[popup-open]:rotate-180"
          aria-hidden
        />
      )}
    </span>
  );
  if (!device || !connection) {
    return chip;
  }
  return (
    <FolderDeviceMenu
      inline
      device={device}
      deviceId={connection.id}
      threadId={threadId}
      agentSession={{ session }}
      onRemove={onRemove}
    >
      {chip}
    </FolderDeviceMenu>
  );
}

function ComputerDeviceReference({
  part,
  threadId,
  onRemove,
  picker,
}: {
  readonly part: Pick<
    DeviceChip,
    "deviceId" | "nameSnapshot" | "chromeProfiles"
  >;
  readonly picker?: DeviceChip;
  readonly threadId: string | undefined;
  readonly onRemove?: () => void;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const time = useDeviceAccessTime();
  const device = devices?.find((item) => {
    return item.id === part.deviceId;
  });
  const connection = device?.connections[0];
  const chip = (
    <span
      className={inlineReferenceVariants({
        interactive: Boolean(connection),
        className: "max-w-full select-none",
      })}
    >
      {connection?.kind === "android" ? (
        <Smartphone size={14} aria-hidden />
      ) : (
        <Laptop size={14} aria-hidden />
      )}
      {device && connection && (
        <LocalFolderStatusDot
          status={
            deviceAccessAllowed(device, time) ? "allowed" : "needs-access"
          }
        />
      )}
      <span className="max-w-40 truncate">{part.nameSnapshot}</span>
      {part.chromeProfiles?.map((profile) => {
        return (
          <span
            key={profile.profileId}
            className="max-w-28 truncate text-muted-foreground"
          >
            {profile.name} · {profile.profileId.slice(0, 6)}
          </span>
        );
      })}
      {connection && (
        <ChevronDown
          size={13}
          className="group-data-[popup-open]:rotate-180"
          aria-hidden
        />
      )}
    </span>
  );
  if (!device || !connection) {
    return chip;
  }
  return (
    <FolderDeviceMenu
      inline
      device={device}
      deviceId={connection.id}
      threadId={threadId}
      chromeProfiles={
        picker && <ChromeProfilePicker chip={picker} deviceId={connection.id} />
      }
      onRemove={onRemove}
    >
      {chip}
    </FolderDeviceMenu>
  );
}

export function DeviceReference({
  part,
  threadId,
  onRemove,
  picker,
}: {
  readonly part:
    | Pick<DeviceChip, "deviceId" | "nameSnapshot" | "chromeProfiles">
    | Pick<LocalAgentChip, "deviceId" | "name">;
  readonly picker?: DeviceChip;
  readonly threadId: string | undefined;
  readonly onRemove?: () => void;
}) {
  if ("name" in part) {
    return (
      <AgentSessionReference
        part={part}
        threadId={threadId}
        onRemove={onRemove}
      />
    );
  }
  return (
    <ComputerDeviceReference
      part={part}
      threadId={threadId}
      onRemove={onRemove}
      picker={picker}
    />
  );
}

export function EditorDeviceChip({
  chip,
  composer,
}: {
  readonly chip: DeviceChip | LocalAgentChip;
  readonly composer: ComposerSignals;
}) {
  const remove = useSet(chip.remove$);
  const enabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.OkouChromeExtension];
  return (
    <InlineReferenceContent host={chip.host}>
      <DeviceReference
        part={chip}
        picker={enabled && "selectProfiles$" in chip ? chip : undefined}
        threadId={composer.threadId}
        onRemove={remove}
      />
    </InlineReferenceContent>
  );
}

export function EditorDeviceReferences({
  composer,
}: {
  readonly composer: ComposerSignals;
}) {
  const chips = useGet(composer.editor.deviceChips$);
  return chips.map((chip) => {
    return <EditorDeviceChip key={chip.key} chip={chip} composer={composer} />;
  });
}
