import { useTranslation } from "react-i18next";
import { ChevronDown } from "lucide-react";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";

export function ShareRoleSelect({
  value,
  label,
  disabled,
  onChange,
  onRemove,
}: {
  readonly value: ArtifactShareRole;
  readonly label: string;
  readonly disabled: boolean;
  readonly onRemove?: () => void;
  readonly onChange: (role: ArtifactShareRole) => void;
}) {
  const { t } = useTranslation();
  return (
    <span className="relative inline-flex shrink-0 items-center">
      <select
        aria-label={label}
        value={value}
        disabled={disabled}
        className="h-8 cursor-pointer appearance-none rounded-md bg-transparent pl-2 pr-6 text-xs text-foreground hover:bg-state-hover focus-visible:outline-ring disabled:opacity-50"
        onChange={(event) => {
          if (event.currentTarget.value === "remove") {
            onRemove?.();
            return;
          }
          onChange(
            event.currentTarget.value === "editor" ? "editor" : "viewer",
          );
        }}
      >
        <option value="viewer">
          {t(($) => {
            return $.artifacts.people.canView;
          })}
        </option>
        <option value="editor">
          {t(($) => {
            return $.artifacts.people.canEdit;
          })}
        </option>
        {onRemove && (
          <option value="remove">
            {t(($) => {
              return $.artifacts.people.removeAccess;
            })}
          </option>
        )}
      </select>
      <ChevronDown
        aria-hidden
        className="pointer-events-none absolute right-1.5 size-3"
      />
    </span>
  );
}
