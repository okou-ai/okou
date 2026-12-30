import {
  Button,
  CopyButton,
  Popover,
  PopoverContent,
  buttonVariants,
} from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { useGet, useSet } from "ccstate-react";
import { ExternalLink } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { TerminalSignals } from "../../signals/remote-terminal.ts";

export function TerminalLink({
  signals,
}: {
  readonly signals: Pick<TerminalSignals, "link$" | "dismissLink$">;
}) {
  const { t } = useTranslation();
  const link = useGet(signals.link$);
  const dismiss = useSet(signals.dismissLink$);
  if (!link) {
    return null;
  }
  const { url, x, y } = link;
  return (
    <Popover
      open
      onOpenChange={(open) => {
        if (!open) {
          dismiss();
        }
      }}
    >
      <PopoverContent
        anchor={{
          getBoundingClientRect() {
            return new DOMRect(x, y, 0, 0);
          },
        }}
        side="top"
        sideOffset={8}
        aria-label={url.host}
        className="ph-no-capture flex w-auto max-w-[var(--available-width)] items-center gap-1 p-1"
      >
        <a
          href={url.href}
          target="_blank"
          rel="noopener noreferrer"
          onClick={dismiss}
          className={buttonVariants({ variant: "quiet", size: "xs" })}
        >
          <span dir="rtl" className="max-w-[min(15rem,45vw)] truncate">
            <bdi dir="ltr">{url.host}</bdi>
          </span>
          <ExternalLink aria-hidden />
        </a>
        <CopyButton
          key={url.href}
          text={url.href}
          onCopyFailed={() => {
            toast.error(
              t(($) => {
                return $.artifacts.toasts.copyLinkFailed;
              }),
            );
          }}
          render={({ ref, onClick }, { copied }) => {
            return (
              <Button
                ref={ref}
                variant="quiet"
                size="xs"
                onClick={onClick}
                aria-live="polite"
              >
                {t(($) => {
                  return copied
                    ? $.artifacts.sharing.copied
                    : $.artifacts.sharing.copyLink;
                })}
              </Button>
            );
          }}
        />
      </PopoverContent>
    </Popover>
  );
}
