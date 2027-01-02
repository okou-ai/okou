import { useTranslation } from "react-i18next";
import { cn } from "@okouai/ui";
import { Button, buttonVariants } from "@okouai/ui/components/ui/button";
import { Input } from "@okouai/ui/components/ui/input";
import { ArrowUpRight, Loader2 } from "lucide-react";

import type { signInCommands } from "../../../../lib/device-auth-terminal.ts";
import { DeviceAuthTerminal } from "./device-auth-dialog-shell.tsx";

/** Open the provider's page, paste what it returns, connect. */
export function DeviceAuthCodeForm({
  cli,
  id,
  browserUrl,
  label,
  openLabel,
  placeholder,
  submitLabel,
  fallback,
  hint,
  error,
  value,
  submitting,
  onChange,
  onSubmit,
}: {
  readonly cli: keyof typeof signInCommands;
  readonly id: string;
  readonly browserUrl: string | undefined;
  readonly label: string;
  readonly openLabel: string;
  readonly placeholder: string;
  readonly submitLabel: string;
  readonly fallback: string;
  readonly hint?: string;
  readonly error: string | null;
  readonly value: string;
  readonly submitting: boolean;
  readonly onChange: (value: string) => void;
  readonly onSubmit: () => void;
}) {
  const { t } = useTranslation();
  const message = error ?? hint;
  return (
    <form
      className="min-w-0"
      onSubmit={(event) => {
        event.preventDefault();
        onSubmit();
      }}
    >
      <DeviceAuthTerminal
        cli={cli}
        loading={!browserUrl}
        fallback={<p>{fallback}</p>}
        input={
          <div className="grid shrink-0 grid-cols-1 gap-2">
            <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1">
              <label htmlFor={`${id}-code`} className="text-sm font-medium">
                {label}
              </label>
              <a
                href={browserUrl}
                target="_blank"
                rel="noopener noreferrer"
                className={cn(
                  buttonVariants({ variant: "link", size: "sm" }),
                  "h-auto min-w-0 whitespace-normal px-0 py-1 text-left has-[>svg]:px-0",
                )}
                data-testid={`${id}-open`}
              >
                {openLabel}
                <ArrowUpRight />
              </a>
            </div>
            {/* The message follows the field it is about, also when stacked. */}
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-[minmax(0,1fr)_auto]">
              <Input
                id={`${id}-code`}
                aria-invalid={Boolean(error)}
                aria-describedby={message ? `${id}-message` : undefined}
                value={value}
                placeholder={placeholder}
                readOnly={submitting}
                autoComplete="off"
                autoCapitalize="none"
                spellCheck={false}
                className={cn(
                  "min-w-0 select-text font-mono",
                  error && "border-destructive",
                )}
                onChange={(event) => {
                  onChange(event.target.value);
                }}
                data-testid={`${id}-code`}
              />
              <Button
                type="submit"
                className="gap-2 max-sm:order-last"
                disabled={submitting}
                data-testid={`${id}-submit`}
              >
                {submitting && <Loader2 size={14} className="animate-spin" />}
                {submitting
                  ? t(($) => {
                      return $.settings.shared.connecting;
                    })
                  : submitLabel}
              </Button>
              {message && (
                <p
                  id={`${id}-message`}
                  className={cn(
                    "text-sm sm:col-span-full mac-window:select-text",
                    error ? "text-destructive" : "text-muted-foreground",
                  )}
                  role={error ? "alert" : undefined}
                >
                  {message}
                </p>
              )}
            </div>
          </div>
        }
      />
    </form>
  );
}
