import type { ReactNode } from "react";
import {
  ArrowLeft,
  ArrowRight,
  ArrowUpRight,
  Check,
  ChevronDown,
  ChevronRight,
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
import { cn } from "@okouai/ui/lib/utils";
import { GEMINI_CALLBACK } from "../../../../lib/gemini-callback.ts";

function Step({
  number,
  current,
  children,
}: {
  readonly number: number;
  readonly current: number;
  readonly children: ReactNode;
}) {
  const done = current === 3 && number < current;
  return (
    <li
      className="flex min-w-0 gap-3"
      aria-current={number === current ? "step" : undefined}
    >
      <div
        className="flex w-6 shrink-0 flex-col items-center"
        aria-hidden="true"
      >
        <span
          className={cn(
            "flex size-6 items-center justify-center rounded-full border text-xs font-semibold",
            current === number
              ? "border-foreground bg-foreground text-background"
              : "border-border text-muted-foreground",
          )}
        >
          {done ? <Check className="size-3.5" /> : number}
        </span>
        {number < 3 && <span className="my-1.5 w-px flex-1 bg-border" />}
      </div>
      <div
        className={cn(
          "min-w-0 flex-1 mac-window:select-text",
          number < 3 && "pb-5",
        )}
      >
        {children}
      </div>
    </li>
  );
}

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
  address,
  onAddressChange,
  message,
  manual,
  busy,
  onPaste,
}: AddressProps) {
  const { t } = useTranslation();
  const filled = Boolean(address.trim());
  const paste = !manual && !filled;
  return (
    <div className="mt-3">
      <Input
        aria-label={t(($) => {
          return $.settings.models.deviceAuth.antigravity.address;
        })}
        aria-describedby="gemini-address-hint"
        value={address}
        placeholder={t(($) => {
          return $.settings.models.deviceAuth.antigravity.addressPlaceholder;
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
    </div>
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
  const current = !started ? 1 : field.address.trim() ? 3 : 2;
  const signIn = (
    <a
      href={browserUrl}
      target="_blank"
      rel="noopener noreferrer"
      onClick={onStart}
      className={
        started
          ? buttonVariants({
              variant: "link",
              size: "xs",
              className: "h-auto gap-1 whitespace-normal p-0 text-xs",
            })
          : buttonVariants({
              className:
                "mt-3 h-auto min-h-9 w-full whitespace-normal py-2 text-center",
            })
      }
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
  );
  return (
    <>
      <ol className="min-w-0 text-sm leading-6">
        <Step number={1} current={current}>
          {started ? (
            <div className="flex flex-wrap items-center justify-between gap-x-2">
              <h3 className="font-semibold">
                {t(($) => {
                  return $.settings.models.deviceAuth.antigravity.approve;
                })}
              </h3>
              {signIn}
            </div>
          ) : (
            <>
              <h3 className="font-semibold">
                {t(($) => {
                  return $.settings.models.deviceAuth.antigravity.signInStep;
                })}
              </h3>
              <p className="mt-1 text-[13px] leading-5 text-muted-foreground">
                {accountHint}
              </p>
              {signIn}
            </>
          )}
        </Step>
        <Step number={2} current={current}>
          <h3 className="font-semibold">
            {t(($) => {
              return $.settings.models.deviceAuth.antigravity.copyStep;
            })}
          </h3>
          <p className="mt-1 whitespace-pre-line text-[13px] leading-5 text-muted-foreground">
            {t(($) => {
              return $.settings.models.deviceAuth.antigravity.copyHint;
            })}
          </p>
          <AddressExample />
          {started && <CopyHelp />}
        </Step>
        <Step number={3} current={current}>
          <h3 className="font-semibold">
            {t(($) => {
              return $.settings.models.deviceAuth.antigravity.pasteStep;
            })}
          </h3>
          {!started ? (
            <Button
              type="button"
              variant="link"
              size="sm"
              className="mt-1 h-auto gap-1 whitespace-normal px-0 py-1 text-left text-[13px]"
              onClick={onStart}
            >
              {t(($) => {
                return $.settings.models.deviceAuth.antigravity.jumpToPaste;
              })}
              <ChevronRight />
            </Button>
          ) : (
            <AddressField {...field} />
          )}
        </Step>
      </ol>
      {!started && (
        <p className="mt-5 flex items-start gap-2 border-t pt-3 text-xs leading-4 text-muted-foreground mac-window:select-text">
          <Info className="mt-0.5 size-3.5 shrink-0" />
          {notice}
        </p>
      )}
    </>
  );
}
