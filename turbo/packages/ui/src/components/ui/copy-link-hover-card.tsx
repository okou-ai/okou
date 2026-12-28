"use client";

import * as React from "react";
import { Check, Globe, Link2 } from "lucide-react";
import { Button } from "./button";
import { CopyButton } from "./copy-button";
import { HoverCard, HoverCardContent, HoverCardTrigger } from "./hover-card";
import { Input } from "./input";

interface CopyLinkHoverCardProps {
  trigger: React.ReactElement;
  href: string;
  copyLabel: string;
  copiedLabel: string;
  manualLabel: string;
}

function LinkAction({
  href,
  copyLabel,
  copiedLabel,
  manual,
  manualLabel,
  onCopyFailed,
}: Omit<CopyLinkHoverCardProps, "trigger"> & {
  manual: boolean;
  onCopyFailed: () => void;
}) {
  if (manual) {
    return (
      <label className="flex w-80 max-w-full flex-col gap-2 p-2 text-xs">
        {manualLabel}
        <Input
          readOnly
          autoFocus
          dir="ltr"
          value={href}
          onFocus={(event) => {
            event.currentTarget.select();
          }}
          onClick={(event) => {
            event.currentTarget.select();
          }}
        />
      </label>
    );
  }
  return (
    <div className="flex items-center gap-1.5">
      <span
        aria-hidden
        className="flex size-7 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
      >
        <Globe size={16} />
      </span>
      <span
        dir="ltr"
        className="min-w-0 select-all truncate px-1 text-xs text-muted-foreground"
      >
        {href}
      </span>
      <CopyButton
        text={href}
        onCopyFailed={onCopyFailed}
        render={({ ref, onClick }, { copied }) => {
          return (
            <Button
              ref={ref}
              onClick={onClick}
              variant="quiet"
              size="xs"
              className="shrink-0"
              aria-live="polite"
            >
              {copied ? <Check aria-hidden /> : <Link2 aria-hidden />}
              {copied ? copiedLabel : copyLabel}
            </Button>
          );
        }}
      />
    </div>
  );
}

export function CopyLinkHoverCard({
  trigger,
  ...action
}: CopyLinkHoverCardProps) {
  const link = React.useRef<HTMLAnchorElement>(null);
  const popup = React.useRef<HTMLDivElement>(null);
  const keyboardFocused = React.useRef(false);
  const [manual, setManual] = React.useState(false);

  return (
    <HoverCard
      onOpenChange={(open, details) => {
        if (open) {
          return;
        }
        const activeInPopup =
          popup.current?.contains(document.activeElement) ?? false;
        if (
          details.reason === "trigger-hover" &&
          (manual || (activeInPopup && keyboardFocused.current))
        ) {
          details.cancel();
          return;
        }
        if (details.reason === "escape-key" && activeInPopup) {
          link.current?.focus();
        }
        keyboardFocused.current = false;
        setManual(false);
      }}
    >
      <HoverCardTrigger
        ref={link}
        render={trigger}
        onKeyDown={(event) => {
          // The portaled action is outside the link's native tab order.
          if (event.key !== "Tab" || event.shiftKey) {
            return;
          }
          const target =
            popup.current?.querySelector<HTMLElement>("button, input");
          if (target) {
            event.preventDefault();
            keyboardFocused.current = true;
            target.focus();
          }
        }}
      />
      <HoverCardContent
        ref={popup}
        className="w-max max-w-[min(28rem,var(--available-width))] p-1"
        onPointerDown={() => {
          keyboardFocused.current = false;
        }}
        onKeyDown={(event) => {
          if (event.key !== "Tab") {
            return;
          }
          // Shift+Tab returns to the link. Forward Tab continues from it.
          if (event.shiftKey) {
            event.preventDefault();
          }
          keyboardFocused.current = false;
          link.current?.focus();
        }}
      >
        <LinkAction
          {...action}
          manual={manual}
          onCopyFailed={() => {
            setManual(true);
          }}
        />
      </HoverCardContent>
    </HoverCard>
  );
}
