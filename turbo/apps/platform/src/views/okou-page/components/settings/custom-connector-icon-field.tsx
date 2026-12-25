import type { ReactNode } from "react";
import { Button } from "@okouai/ui";
import { useGet } from "ccstate-react";
import { ImagePlus, Loader2, Pencil, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ConnectorIconError } from "../../../../lib/normalize-connector-icon.ts";
import { customConnectorCreateForm$ } from "../../../../signals/okou-page/settings/custom-connectors.ts";

export function CustomConnectorIconField({
  disabled,
  pending,
  error,
  onSelect,
  children,
}: {
  readonly disabled: boolean;
  readonly pending: boolean;
  readonly error: ConnectorIconError | null;
  readonly onSelect: (file: File | null) => void;
  readonly children: ReactNode;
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
      <div className="flex items-center gap-3.5">
        <div className="group/icon-field relative shrink-0">
          <label
            htmlFor="cc-icon"
            className="group/icon relative inline-flex h-14 w-14 cursor-default items-center justify-center overflow-hidden rounded-xl border border-border bg-gray-50 has-[:disabled]:pointer-events-none has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-2"
          >
            <input
              id="cc-icon"
              type="file"
              accept="image/png,image/jpeg,image/webp"
              aria-label={labels.upload}
              aria-invalid={error ? true : undefined}
              aria-describedby={error ? "cc-icon-error" : undefined}
              className="sr-only"
              disabled={disabled || pending}
              onChange={(event) => {
                const file = event.currentTarget.files?.[0];
                event.currentTarget.value = "";
                if (file) {
                  onSelect(file);
                }
              }}
            />
            {form.iconDataUrl ? (
              <img
                src={form.iconDataUrl}
                alt={form.displayName}
                width={40}
                height={40}
                className="h-10 w-10 object-contain"
              />
            ) : (
              <ImagePlus
                size={22}
                className="text-muted-foreground"
                aria-hidden="true"
              />
            )}
            {pending ? (
              <span
                className="absolute inset-0 flex items-center justify-center bg-card/80"
                aria-hidden="true"
              >
                <Loader2
                  size={18}
                  className="animate-spin text-muted-foreground"
                />
              </span>
            ) : (
              <span
                className="absolute inset-0 flex items-center justify-center bg-overlay/40 text-on-filled opacity-0 group-hover/icon:opacity-100 group-has-[:focus-visible]/icon:opacity-100"
                aria-hidden="true"
              >
                <Pencil size={16} />
              </span>
            )}
          </label>
          {form.iconDataUrl ? (
            <Button
              type="button"
              variant="quiet"
              size="icon-2xs"
              showTooltip
              aria-label={labels.remove}
              disabled={disabled || pending}
              className="pointer-events-none absolute -right-2 -top-2 rounded-full border border-border bg-card opacity-0 group-hover/icon-field:pointer-events-auto group-hover/icon-field:opacity-100 focus-visible:pointer-events-auto focus-visible:opacity-100 [@media(hover:none)]:pointer-events-auto [@media(hover:none)]:opacity-100"
              onClick={() => {
                onSelect(null);
              }}
            >
              <X size={12} />
            </Button>
          ) : null}
        </div>
        <div className="min-w-0 flex-1">{children}</div>
      </div>
      {error ? (
        <p id="cc-icon-error" role="alert" className="text-xs text-destructive">
          {labels.errors[error]}
        </p>
      ) : null}
    </div>
  );
}
