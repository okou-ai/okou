import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { cn } from "@okouai/ui";

type LocalFolderAccessStatus = "allowed" | "needs-access" | "unavailable";

export function folderBasename(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1]! : trimmed;
}

export function projectDevice(
  devices: readonly RemoteDeviceDirectoryItem[] | undefined,
  connectionId: string | null | undefined,
) {
  return devices?.find((device) => {
    return device.connections.some((connection) => {
      return connection.kind === "desktop" && connection.id === connectionId;
    });
  });
}

export function LocalFolderStatusDot({
  status,
}: {
  readonly status: LocalFolderAccessStatus;
}) {
  return (
    <span
      className={cn(
        "inline-block size-1.5 shrink-0 rounded-full",
        status === "allowed"
          ? "bg-emerald-600"
          : status === "needs-access"
            ? "bg-amber-500"
            : "bg-muted-foreground/50",
      )}
      aria-hidden="true"
    />
  );
}
