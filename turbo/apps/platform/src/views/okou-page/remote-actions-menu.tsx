import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
} from "@okouai/ui";
import { MoreHorizontal, Trash2 } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

export function RemoteActionsMenu({
  name,
  id,
  children,
}: {
  readonly name: string;
  readonly id?: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        id={id}
        render={
          <IconButton
            className="size-8 shrink-0"
            aria-label={t(
              ($) => {
                return $.remoteDevices.moreOptions;
              },
              { name },
            )}
          />
        }
      >
        <MoreHorizontal size={16} aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">{children}</DropdownMenuContent>
    </DropdownMenu>
  );
}

export function RemoteDeleteMenuItem({
  label,
  disabled,
  disabledReason,
  onClick,
}: {
  readonly label: string;
  readonly disabled?: boolean;
  readonly disabledReason?: string;
  readonly onClick: () => void;
}) {
  return (
    <>
      <DropdownMenuItem
        disabled={disabled}
        aria-label={label}
        aria-description={disabled ? disabledReason : undefined}
        className="text-destructive focus:text-destructive"
        onClick={onClick}
      >
        <Trash2 size={14} aria-hidden />
        {label}…
      </DropdownMenuItem>
      {disabled && disabledReason && (
        <p className="max-w-60 px-2 py-1 text-xs text-muted-foreground">
          {disabledReason}
        </p>
      )}
    </>
  );
}
