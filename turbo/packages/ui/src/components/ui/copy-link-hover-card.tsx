"use client";

import * as React from "react";
import { Check, Copy } from "lucide-react";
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
  const { host, pathname } = new URL(href);
  const segments = pathname.split("/").filter(Boolean);
  const path =
    segments.length > 2 ? `/…/${segments.slice(-2).join("/")}` : pathname;
  return (
    <>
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
              className="shrink-0 bg-nested-fill text-foreground hover:bg-state-selected"
              aria-label={copied ? copiedLabel : copyLabel}
              aria-live="polite"
            >
              {copied ? <Check aria-hidden /> : <Copy aria-hidden />}
              <span className="grid">
                <span
                  aria-hidden={copied}
                  className="col-start-1 row-start-1 aria-hidden:invisible"
                >
                  {copyLabel}
                </span>
                <span
                  aria-hidden={!copied}
                  className="col-start-1 row-start-1 aria-hidden:invisible"
                >
                  {copiedLabel}
                </span>
              </span>
            </Button>
          );
        }}
      />
      <span
        dir="ltr"
        title={href}
        className="flex min-w-0 max-w-[calc(var(--available-width)/2-1.5rem)] select-all px-1 text-xs text-muted-foreground"
        onCopy={(event) => {
          // Selecting the preview must never put a shortened URL on the clipboard.
          event.preventDefault();
          event.clipboardData.setData("text/plain", href);
        }}
      >
        <span dir="rtl" className="max-w-[min(8rem,25vw)] shrink-0 truncate">
          <bdi dir="ltr">{host}</bdi>
        </span>
        <span dir="rtl" className="max-w-32 truncate">
          <bdi dir="ltr">{path}</bdi>
        </span>
      </span>
    </>
  );
}

export function CopyLinkHoverCard({
  trigger,
  ...action
}: CopyLinkHoverCardProps) {
  const link = React.useRef<HTMLAnchorElement>(null);
  const popup = React.useRef<HTMLDivElement>(null);
  const pointer = React.useRef<{ x: number; y: number } | null>(null);
  const keyboardFocused = React.useRef(false);
  const [manual, setManual] = React.useState(false);

  function trackPointer(event: React.MouseEvent) {
    pointer.current = { x: event.clientX, y: event.clientY };
  }

  // Anchor to a button-sized strip on the hovered line. The positioner
  // can then flip between its two edges without moving the copy action.
  function getAnchor() {
    const trigger = link.current;
    const point = pointer.current;
    if (!trigger || !point) {
      return trigger;
    }
    const lines = Array.from(trigger.getClientRects());
    const index = lines.findIndex((rect) => {
      return (
        point.y >= rect.top &&
        point.y <= rect.bottom &&
        point.x >= rect.left &&
        point.x <= rect.right
      );
    });
    const line = lines[index];
    if (!line) {
      return trigger;
    }
    const offset = point.x - line.left;
    return {
      contextElement: trigger,
      getBoundingClientRect() {
        // Keep the contact point fixed within the line as the transcript scrolls.
        const rect =
          trigger.getClientRects()[index] ?? trigger.getBoundingClientRect();
        const width = popup.current?.querySelector("button")?.offsetWidth ?? 0;
        const x = rect.left + Math.min(offset, rect.width);
        return new DOMRect(x - width / 2, rect.top, width, rect.height);
      },
    };
  }

  return (
    <HoverCard
      onOpenChange={(open, details) => {
        if (open) {
          if (details.reason !== "trigger-hover") {
            pointer.current = null;
          }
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
        onMouseEnter={trackPointer}
        onMouseMove={trackPointer}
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
        anchor={getAnchor}
        className="flex w-max max-w-[min(20rem,var(--available-width))] items-center gap-1.5 p-1 data-[align=end]:flex-row-reverse"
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
