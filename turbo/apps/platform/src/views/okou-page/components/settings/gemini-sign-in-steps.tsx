import {
  ArrowLeft,
  ArrowRight,
  ArrowUpRight,
  ChevronDown,
  CircleHelp,
  ClipboardPaste,
  FileX2,
  Info,
  LockKeyhole,
  MousePointer2,
  RotateCw,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, buttonVariants } from "@okouai/ui/components/ui/button";
import { Input } from "@okouai/ui/components/ui/input";
import { DeviceAuthTerminal } from "./device-auth-dialog-shell.tsx";
import { GEMINI_CALLBACK } from "../../../../lib/gemini-callback.ts";

function AddressExample() {
  const { t } = useTranslation();
  const query = "?…";
  return (
    <div
      aria-hidden="true"
      className="mt-3 select-none overflow-hidden rounded-xl border border-border text-xs text-muted-foreground"
    >
      <div className="flex items-center gap-2 border-b bg-muted/40 p-2">
        <div className="hidden items-center gap-1.5 sm:flex">
          <ArrowLeft className="size-3" />
          <ArrowRight className="size-3" />
          <RotateCw className="size-3" />
        </div>
        <div
          className="relative flex h-7 min-w-0 flex-1 items-center gap-1.5 rounded-lg border bg-background px-1.5"
          dir="ltr"
        >
          <Info className="size-3 shrink-0" />
          <code className="flex min-w-0 rounded-sm bg-primary/30 px-0.5 font-mono text-[10px] text-foreground">
            <span className="truncate">{GEMINI_CALLBACK}</span>
            <span className="shrink-0">{query}</span>
          </code>
          <MousePointer2 className="absolute -bottom-1.5 right-7 size-4 fill-foreground text-background drop-shadow-sm" />
        </div>
      </div>
      <div className="flex items-center gap-2 px-3.5 py-3">
        <FileX2 className="size-5 shrink-0" strokeWidth={1.5} />
        <span className="text-foreground">
          {t(($) => {
            return $.settings.models.deviceAuth.antigravity.unreachable;
          })}
        </span>
        <span className="ml-auto text-right">
          {t(($) => {
            return $.settings.models.deviceAuth.antigravity.example;
          })}
        </span>
      </div>
    </div>
  );
}

function CopyHelp() {
  const { t } = useTranslation();
  return (
    <details className="group mt-1.5 text-xs leading-5 text-muted-foreground">
      <summary className="flex w-fit list-none items-center gap-1 rounded py-0.5 hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring [&::-webkit-details-marker]:hidden mac-window:select-none">
        <CircleHelp className="size-3.5" />
        {t(($) => {
          return $.settings.models.deviceAuth.antigravity.howToCopy;
        })}
        <ChevronDown className="size-3.5 group-open:rotate-180" />
      </summary>
      <div className="mt-1 rounded-lg bg-muted/40 px-3 py-2">
        <AddressExample />
        <p>
          {t(($) => {
            return $.settings.models.deviceAuth.antigravity.macShortcut;
          })}
        </p>
        <p>
          {t(($) => {
            return $.settings.models.deviceAuth.antigravity.windowsShortcut;
          })}
        </p>
        <p>
          {t(($) => {
            return $.settings.models.deviceAuth.antigravity.phoneShortcut;
          })}
        </p>
      </div>
    </details>
  );
}

interface AddressProps {
  readonly address: string;
  readonly onAddressChange: (value: string) => void;
  readonly message: string | null;
  readonly manual: boolean;
  readonly busy: boolean;
  readonly onPaste: () => void;
}
function AddressField({
  started,
  address,
  onAddressChange,
  message,
  manual,
  busy,
  onPaste,
}: AddressProps & { readonly started: boolean }) {
  const { t } = useTranslation();
  const filled = Boolean(address.trim());
  const paste = !manual && !filled;
  return (
    <>
      <DeviceAuthTerminal cli="agy">
        {started && (
          <Input
            aria-label={t(($) => {
              return $.settings.models.deviceAuth.antigravity.address;
            })}
            aria-describedby="gemini-address-hint"
            value={address}
            placeholder={t(($) => {
              return $.settings.models.deviceAuth.antigravity
                .addressPlaceholder;
            })}
            readOnly={busy}
            autoComplete="off"
            autoCapitalize="none"
            spellCheck={false}
            className="min-w-0 select-text hover:border-ring"
            onChange={(event) => {
              onAddressChange(event.target.value);
            }}
          />
        )}
      </DeviceAuthTerminal>
      {started && (
        <>
          {message ? (
            <p
              id="gemini-address-hint"
              className="mt-1.5 text-xs leading-4 text-destructive"
              role="alert"
            >
              {message}
            </p>
          ) : (
            <p
              id="gemini-address-hint"
              className="mt-1.5 flex items-start gap-1.5 text-xs leading-4 text-muted-foreground"
            >
              <LockKeyhole className="mt-0.5 size-3 shrink-0" />
              {t(($) => {
                return $.settings.models.deviceAuth.antigravity.privacy;
              })}
            </p>
          )}
          <Button
            type={paste ? "button" : "submit"}
            className="mt-3 h-auto min-h-9 w-full whitespace-normal py-2"
            disabled={busy || (!paste && !filled)}
            pending={busy}
            onClick={paste ? onPaste : undefined}
          >
            {paste ? (
              <>
                <ClipboardPaste />
                {t(($) => {
                  return $.settings.models.deviceAuth.antigravity.pasteSubmit;
                })}
              </>
            ) : (
              t(($) => {
                return $.settings.models.deviceAuth.antigravity.submit;
              })
            )}
          </Button>
        </>
      )}
    </>
  );
}

export function GeminiSignInSteps({
  browserUrl,
  accountHint,
  notice,
  started,
  onStart,
  ...field
}: AddressProps & {
  readonly browserUrl: string;
  readonly accountHint: string;
  readonly notice: string;
  readonly started: boolean;
  readonly onStart: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="min-w-0 space-y-3 text-xs leading-5 text-muted-foreground mac-window:select-text">
      <AddressField {...field} started={started} />
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p>{accountHint}</p>
        <a
          href={browserUrl}
          target="_blank"
          rel="noopener noreferrer"
          onClick={onStart}
          className={buttonVariants({
            variant: started ? "outline" : "default",
          })}
        >
          {started
            ? t(($) => {
                return $.settings.models.deviceAuth.antigravity.reopen;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.antigravity.openApproval;
              })}
          <ArrowUpRight />
        </a>
      </div>
      <p>
        {t(($) => {
          return $.settings.models.deviceAuth.antigravity.copyHint;
        })}
      </p>
      <div className="flex flex-wrap items-start justify-between gap-2">
        <CopyHelp />
        {!started && (
          <Button
            type="button"
            variant="link"
            size="sm"
            className="h-auto whitespace-normal px-0 py-1"
            onClick={onStart}
          >
            {t(($) => {
              return $.settings.models.deviceAuth.antigravity.jumpToPaste;
            })}
          </Button>
        )}
      </div>
      <p className="flex items-start gap-2 border-t pt-3 leading-4">
        <Info className="mt-0.5 size-3.5 shrink-0" />
        {notice}
      </p>
    </div>
  );
}
