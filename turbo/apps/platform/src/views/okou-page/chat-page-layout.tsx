import type { ReactNode, Ref } from "react";
import { PanelBody, PanelHeader, PanelFooter, cn } from "@okouai/ui";
import { isStandalonePwa } from "../../lib/keyboard-dismiss-gesture.ts";

/** Shared geometry for discovery pages and conversation panes. */
export function ChatPageLayout({
  header,
  children,
  footer,
}: {
  readonly header: ReactNode;
  readonly children: ReactNode;
  readonly footer: ReactNode;
}) {
  return (
    <div className="relative flex min-h-0 flex-1 flex-col">
      {header}
      <PanelBody
        scrollable={false}
        className="isolate relative flex flex-col overflow-visible"
      >
        {children}
        {footer}
      </PanelBody>
    </div>
  );
}

export function ChatPageHeader({
  children,
  className,
}: {
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <PanelHeader
      className={cn(
        "h-14 justify-between gap-0 border-b-0 bg-transparent px-6 py-0",
        className,
      )}
    >
      {children}
    </PanelHeader>
  );
}

export function ChatComposerFooter({
  children,
  ref,
}: {
  readonly children: ReactNode;
  readonly ref?: Ref<HTMLElement>;
}) {
  return (
    <PanelFooter data-chat-composer ref={ref} className="relative">
      <div
        className={cn(
          "overflow-y-auto [scrollbar-gutter:stable] px-4 pb-safe-or-4 pt-3 sm:px-6",
          isStandalonePwa() && "overscroll-contain",
        )}
      >
        <div className="mx-auto max-w-[900px]">{children}</div>
      </div>
    </PanelFooter>
  );
}
