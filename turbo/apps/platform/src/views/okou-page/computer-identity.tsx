import { cn } from "@okouai/ui";
import { useLastResolved } from "ccstate-react";
import { Laptop, Smartphone, UsersRound } from "lucide-react";
import { useTranslation } from "react-i18next";
import type {
  ComputerSharing,
  ComputerSignals,
} from "../../signals/computer-signals.ts";

function usePresenceLabel(online: boolean) {
  const { t } = useTranslation();
  return t(($) => {
    return online ? $.remoteDevices.online : $.remoteDevices.offline;
  });
}

/** The computer's name followed by its presence, for tooltips. */
export function useComputerTitle(name: string, online: boolean | null) {
  const status = usePresenceLabel(online ?? false);
  if (online === null) {
    return name;
  }
  return `${name} · ${status}`;
}

/** Overlays the bottom-right of the computer icon in the same grid cell. */
export function ComputerPresenceBadge({
  online,
}: {
  readonly online: boolean;
}) {
  const status = usePresenceLabel(online);
  return (
    <span
      className={cn(
        "col-start-1 row-start-1 inline-flex place-self-end rounded-sm ring-1 ring-background",
        "size-1.5 rounded-full",
        online ? "bg-emerald-500" : "bg-muted-foreground",
      )}
    >
      <span className="sr-only">{status}</span>
    </span>
  );
}

/** A computer's presence in words, for the line under its name. */
export function DevicePresence({
  online,
  sharedWithMe,
}: {
  readonly online: boolean | null;
  readonly sharedWithMe: boolean;
}) {
  const { t } = useTranslation();
  if (online === null) {
    return sharedWithMe ? (
      <span className="inline-flex items-center gap-1">
        <UsersRound size={13} aria-hidden />
        {t(($) => {
          return $.remoteDevices.sharedWithMe;
        })}
      </span>
    ) : null;
  }
  return (
    <span
      key={online ? "online" : "offline"}
      className="inline-flex items-center gap-1.5 motion-safe:animate-thinking-in"
    >
      <span
        aria-hidden
        className={cn(
          "size-1.5 rounded-full",
          online ? "bg-emerald-500" : "bg-muted-foreground/60",
        )}
      />
      {t(($) => {
        return online ? $.remoteDevices.online : $.remoteDevices.offline;
      })}
    </span>
  );
}

function ComputerSharingLabel({
  sharing,
}: {
  readonly sharing: ComputerSharing | null | undefined;
}) {
  const { t } = useTranslation();
  if (!sharing) {
    return null;
  }
  return (
    <span className="max-w-full shrink-0 truncate rounded-md bg-muted px-1.5 text-[11px]/4 font-medium text-muted-foreground">
      {t(($) => {
        return sharing === "sharedWithMe"
          ? $.remoteDevices.sharedWithMe
          : $.remoteDevices.shared;
      })}
    </span>
  );
}

/**
 * One computer as a list row: its icon with live presence, name, an optional
 * folder path and whether it is shared.
 */
export function ComputerIdentity({
  computer,
  path,
  className,
}: {
  readonly computer: ComputerSignals;
  readonly path?: string;
  readonly className?: string;
}) {
  const kind = useLastResolved(computer.kind$);
  const name = useLastResolved(computer.name$) ?? "";
  const sharing = useLastResolved(computer.sharing$);
  const online = useLastResolved(computer.online$) ?? null;
  const title = useComputerTitle(name, online);
  return (
    <div
      title={title}
      className={cn(
        "grid grid-cols-[auto_minmax(0,1fr)] content-center items-center gap-x-2 gap-y-1.5 @container",
        className,
      )}
    >
      <span className="col-start-1 row-start-1 flex size-8 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground">
        {kind === "android" ? (
          <Smartphone size={16} aria-hidden />
        ) : (
          <Laptop size={16} aria-hidden />
        )}
      </span>
      <div className="flex min-w-0 flex-col items-start gap-0.5 @xs:flex-row @xs:items-center @xs:gap-2">
        <span
          className="min-w-0 max-w-full truncate text-sm font-medium"
          title={title}
        >
          {name}
        </span>
        {path && (
          <span
            title={path}
            className="max-w-full truncate text-xs text-muted-foreground mac-window:select-text"
          >
            {path}
          </span>
        )}
        <ComputerSharingLabel sharing={sharing} />
      </div>
      {online !== null && (
        <span className="col-start-1 row-start-1 grid size-8">
          <ComputerPresenceBadge online={online} />
        </span>
      )}
    </div>
  );
}
