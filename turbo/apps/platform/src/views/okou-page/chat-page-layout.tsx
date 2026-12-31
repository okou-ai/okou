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
}: {
  readonly header: ReactNode;
  readonly children: ReactNode;
  readonly footer: ReactNode;
}) {
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const panelToggle = useGet(chatPanelToggle$);
  const titlebar = useGet(macWorkspaceTitlebar$);
  return (
    <div className="relative flex min-h-0 min-w-0 flex-1 flex-col">
      {desktop && (
        <PanelHeader
          className={cn(
            "justify-between gap-0 bg-transparent py-0 mac-window:gap-x-10",
            // Match the panel's right inset and reserve its divider height.
            panelToggle ? "border-transparent pl-6" : "border-b-0 px-6",
            titlebar
              ? "h-12 min-h-12 border-b-0 ml-(--mac-controls-overlap) pl-[max(0.75rem,var(--mac-workspace-start,1rem))]"
              : "h-14 mac-window:pl-[max(1.5rem,var(--mac-workspace-start,0px))]",
            panelToggle === "show" && "@container/chat-header pr-2",
          )}
        >
          {header}
        </PanelHeader>
      )}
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
