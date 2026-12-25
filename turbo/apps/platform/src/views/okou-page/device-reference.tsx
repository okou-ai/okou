import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { ChromeProfilePicker } from "./chrome-profile-picker.tsx";
import { InlineReferenceContent, inlineReferenceVariants } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { ChevronDown, Laptop, Smartphone } from "lucide-react";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type { DeviceChip } from "../../signals/okou-page/composer-device-mention-node.ts";
import { referenceAccess } from "../../signals/okou-page/device-chat.ts";
import {
  remoteDeviceDirectory$,
  deviceAccessAllowed,
  composerRemoteDeviceClock$,
} from "../../signals/remote-devices.ts";
import { now } from "../../lib/time.ts";
import { FolderDeviceMenu } from "../projects/folder-device-menu.tsx";
import { LocalFolderStatusDot } from "../projects/composer-project.tsx";

export function DeviceReference({
  part,
  threadId,
  onRemove,
  picker,
  access = referenceAccess,
}: {
  readonly part: Pick<
    DeviceChip,
    "deviceId" | "nameSnapshot" | "chromeProfiles"
  >;
  readonly picker?: DeviceChip;
  readonly threadId: string | undefined;
  readonly onRemove?: () => void;
  readonly access?: ComposerSignals["folderAccess"];
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  useGet(composerRemoteDeviceClock$);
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
            deviceAccessAllowed(device, now()) ? "allowed" : "needs-access"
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
      connectionId={connection.id}
      signals={access}
      threadId={threadId}
      chromeProfiles={
        picker && (
          <ChromeProfilePicker chip={picker} connectionId={connection.id} />
        )
      }
      onRemove={onRemove}
    >
      {chip}
    </FolderDeviceMenu>
  );
}

function EditorDeviceChip({
  chip,
  composer,
}: {
  readonly chip: DeviceChip;
  readonly composer: ComposerSignals;
}) {
  const remove = useSet(chip.remove$);
  const enabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.OkouChromeExtension];
  return (
    <InlineReferenceContent host={chip.host}>
      <DeviceReference
        part={chip}
        picker={enabled ? chip : undefined}
        threadId={composer.threadId}
        access={composer.folderAccess}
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
