import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import { Button } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet } from "ccstate-react";
import { Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ConnectorIconError } from "../../../../lib/normalize-connector-icon.ts";
import { customConnectorCreateForm$ } from "../../../../signals/okou-page/settings/custom-connectors.ts";
import { CustomConnectorIcon } from "./custom-connector-icon.tsx";

export function CustomConnectorIconField({
  connector,
  disabled,
  pending,
  error,
  onSelect,
}: {
  readonly connector?: CustomConnectorResponse;
  readonly disabled: boolean;
  readonly pending: boolean;
  readonly error: ConnectorIconError | null;
  readonly onSelect: (file: File | null) => void;
}) {
  const { t } = useTranslation();
  const form = useGet(customConnectorCreateForm$);
  const labels = t(
    ($) => {
      return $.connectors.custom.icon;
    },
    { returnObjects: true },
  );
  return (
    <div className="flex flex-col gap-2">
      <span className="text-sm font-medium text-foreground">
        {labels.label}
      </span>
      <div className="flex items-center gap-3">
        <CustomConnectorIcon
          id={connector?.id ?? "draft"}
          displayName={form.displayName || labels.label}
          iconDataUrl={form.iconDataUrl}
          size={48}
        />
        <div className="flex items-center gap-2">
          <input
            id="cc-icon"
            type="file"
            accept="image/png,image/jpeg,image/webp"
            aria-label={labels.upload}
            aria-describedby="cc-icon-hint"
            className="peer sr-only"
            disabled={disabled || pending}
            onChange={(event) => {
              const file = event.currentTarget.files?.[0];
              event.currentTarget.value = "";
              if (file) {
                onSelect(file);
              }
            }}
          />
          <label
            htmlFor="cc-icon"
            aria-disabled={disabled || pending}
            className={buttonVariants({
              variant: "outline",
              className:
                "cursor-default peer-focus-visible:ring-2 peer-focus-visible:ring-ring peer-disabled:pointer-events-none peer-disabled:opacity-50",
            })}
          >
            {pending ? (
              <Loader2 size={14} className="animate-spin" aria-hidden="true" />
            ) : null}
            {labels.upload}
          </label>
          {form.iconDataUrl ? (
            <Button
              type="button"
              variant="ghost"
              disabled={disabled || pending}
              onClick={() => {
                onSelect(null);
              }}
            >
              {labels.remove}
            </Button>
          ) : null}
        </div>
      </div>
      <p id="cc-icon-hint" className="text-xs text-muted-foreground">
        {labels.hint}
      </p>
      {error ? (
        <p role="alert" className="text-xs text-destructive">
          {labels.errors[error]}
        </p>
      ) : null}
    </div>
  );
}
