import { Button } from "@okouai/ui";
import { Plus } from "lucide-react";
import { SearchField } from "./search-field.tsx";

export function ConnectorDirectorySearch({
  label,
  value,
  onChange,
}: {
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
}) {
  return (
    <SearchField
      id="connector-directory-search"
      label={label}
      value={value}
      onChange={onChange}
      className="flex-1"
    />
  );
}

export function DirectoryAddButton({
  label,
  onClick,
}: {
  readonly label: string;
  readonly onClick: () => void;
}) {
  return (
    <Button
      type="button"
      variant="outline"
      size="sm"
      className="shrink-0 gap-2"
      onClick={onClick}
    >
      <Plus size={14} aria-hidden />
      <span className="min-w-0 truncate">{label}</span>
    </Button>
  );
}
