import type { ReactNode, Ref } from "react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  PanelActions,
  PanelBody,
  PanelControls,
  PanelFooter,
  PanelHeader,
  PanelSeparator,
  cn,
  useMediaQuery,
} from "@okouai/ui";
import { isStandalonePwa } from "../../lib/keyboard-dismiss-gesture.ts";
import { macWorkspaceTitlebar$ } from "../../signals/okou-page/nav.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import {
  WorkspacePanelClose,
  WorkspacePanelToggle,
} from "./workspace-panel-toggle.tsx";

/** Shared geometry for discovery pages and conversation panes. */
export function ChatPageLayout({
  header,
  children,
  footer,
  divided = false,
}: {
  readonly header: ReactNode;
  readonly children: ReactNode;
  readonly footer: ReactNode;
  /** Rule off the header from content that scrolls beneath it. */
  readonly divided?: boolean;
}) {
  return (
    <div className="relative flex min-h-0 min-w-0 flex-1 flex-col">
      {header && <ChatPageHeader divided={divided}>{header}</ChatPageHeader>}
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
  divided = false,
}: {
  readonly children: ReactNode;
  readonly divided?: boolean;
}) {
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const panelToggle = useGet(chatPanelToggle$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  if (!desktop) {
    return null;
  }
  return (
    // The Mac header starts after the window controls. Draw the divider on
    // this wrapper so it still spans the whole pane.
    <div
      className={cn(
        "flex h-(--panel-header-height) shrink-0 border-b",
        divided ? "border-border/60" : "border-transparent",
      )}
    >
      <PanelHeader
        className={cn(
          "min-h-0 flex-1 justify-between gap-0 border-b-0 bg-transparent py-0 mac-window:gap-x-10",
          // Match the panel's right inset.
          panelToggle ? "pl-6" : "px-6",
          titlebar
            ? "ml-(--mac-controls-overlap) pl-[max(0.75rem,var(--mac-workspace-start,1rem))]"
            : "mac-window:pl-[max(1.5rem,var(--mac-workspace-start,0px))]",
          panelToggle && "@container/chat-header",
          panelToggle === "show" && "pr-2",
        )}
      >
        {children}
      </PanelHeader>
    </div>
  );
}

export function ChatPageActions({
  children,
  onClose,
}: {
  readonly children: ReactNode;
  readonly onClose?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <PanelActions className="ml-auto gap-0.5 @max-[28rem]/chat-header:max-w-full">
      {children}
      {onClose ? (
        <>
          <PanelSeparator />
          <PanelControls
            close={
              <WorkspacePanelClose
                aria-label={t(($) => {
                  return $.actions.close;
                })}
                onClick={onClose}
              />
            }
          />
        </>
      ) : (
        <WorkspacePanelToggle pressed={false} />
      )}
    </PanelActions>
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
