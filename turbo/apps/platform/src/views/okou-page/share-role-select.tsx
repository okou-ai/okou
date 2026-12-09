import { useTranslation } from "react-i18next";
import { ChevronDown } from "lucide-react";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  cn,
} from "@okouai/ui";

export function ShareRoleSelect({
  value,
  label,
  disabled,
  triggerVariant = "quiet",
  className,
  onChange,
  onRemove,
}: {
  readonly value: ArtifactShareRole;
  readonly label: string;
  readonly disabled: boolean;
  readonly triggerVariant?: "quiet" | "field";
  readonly className?: string;
  readonly onRemove?: () => void;
  readonly onChange: (role: ArtifactShareRole) => void;
}) {
  const { t } = useTranslation();
  const roleLabels = {
    viewer: t(($) => {
      return $.artifacts.people.canView;
    }),
    editor: t(($) => {
      return $.artifacts.people.canEdit;
    }),
  };
  const isField = triggerVariant === "field";
  return (
    <DropdownMenu disabled={disabled}>
      <DropdownMenuTrigger
        aria-label={label}
        aria-description={roleLabels[value]}
        render={
          <Button
            type="button"
            variant="quiet"
            size={isField ? "default" : "xs"}
            highlightWhenOpen
            className={cn(
              isField
                ? "h-9 shrink-0 gap-2 rounded-lg border border-[hsl(var(--gray-400))] bg-input px-3 text-sm font-normal text-foreground hover:bg-state-hover"
                : "shrink-0 gap-1 px-1.5 text-xs",
              className,
            )}
          />
        }
      >
        {roleLabels[value]}
        <ChevronDown
          aria-hidden
          className={isField ? "size-4 shrink-0 opacity-50" : undefined}
        />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" aria-label={label}>
        <DropdownMenuRadioGroup
          value={value}
          onValueChange={(next: ArtifactShareRole) => {
            if (next !== value) {
              onChange(next);
            }
          }}
        >
          {(["viewer", "editor"] as const).map((role) => {
            return (
              <DropdownMenuRadioItem key={role} value={role} closeOnClick>
                {roleLabels[role]}
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
        {onRemove && (
          <>
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={onRemove} className="text-destructive">
              {t(($) => {
                return $.artifacts.people.removeAccess;
              })}
            </DropdownMenuItem>
          </>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
