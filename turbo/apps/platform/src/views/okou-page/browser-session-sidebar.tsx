import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { pageSignal$ } from "../../signals/page-signal.ts";
import type { Command } from "ccstate";
import { ExternalLink, X } from "lucide-react";
import type { ReactNode } from "react";
import { Button, FullscreenPanel, buttonVariants } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import {
  endSidebarSession$,
  type BrowserSessionSignals,
} from "../../signals/chat-page/browser-session-block.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { BrowserSessionPanel } from "./browser-session-panel.tsx";
import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";
import { IconTooltip } from "../components/icon-tooltip.tsx";

interface BrowserSessionSidebarProps {
  readonly signals: BrowserSessionSignals;
  readonly fullscreen: boolean;
  readonly onToggleFullscreen: () => void;
  readonly closeSidebar$: Command<void, [AbortSignal]>;
  /** Status layered over the live viewer, such as who is in control. */
  readonly overlay?: ReactNode;
}

function BrowserSessionActions({
  signals,
  closeSidebar$,
}: Pick<BrowserSessionSidebarProps, "signals" | "closeSidebar$">) {
  const { t } = useTranslation();
  const closeBrowser = useSet(endSidebarSession$);
  const viewSignal = useViewSignal();
  const pageSignal = useGet(pageSignal$);
  // The explicit Close action releases the server session after unmount.
  const rootSignal = useGet(rootSignal$);
  return (
    <>
      <IconTooltip>
        <a
          href={signals.href}
          target="_blank"
          rel="noreferrer"
          aria-label={t(($) => {
            return $.browserSession.openNewPage;
          })}
          className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
        >
          <ExternalLink size={16} />
        </a>
      </IconTooltip>
      <Button
        showTooltip
        type="button"
        onClick={() => {
          if (viewSignal.aborted) {
            return;
          }
          detach(
            closeBrowser(closeSidebar$, signals, pageSignal, rootSignal),
            Reason.DomCallback,
            "close thread browser sidebar",
          );
        }}
        aria-label={t(($) => {
          return $.browserSession.close;
        })}
        variant="quiet"
        size="icon-sm"
      >
        <X size={16} />
      </Button>
    </>
  );
}

export function BrowserSessionSidebar({
  signals,
  closeSidebar$,
  fullscreen,
  onToggleFullscreen,
  overlay,
}: BrowserSessionSidebarProps) {
  const { t } = useTranslation();
  const refined =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.CloudBrowserPanel] ===
    true;
  const actions = (
    <>
      {refined || fullscreen ? (
        <SidebarFullscreenAction
          fullscreen={fullscreen}
          onToggleFullscreen={onToggleFullscreen}
        />
      ) : null}
      <BrowserSessionActions signals={signals} closeSidebar$={closeSidebar$} />
    </>
  );
  return (
    <FullscreenPanel
      as="aside"
      fullscreen={fullscreen}
      onKeyDownCapture={(event) => {
        if (
          !fullscreen ||
          event.key !== "Escape" ||
          event.nativeEvent.isComposing ||
          event.keyCode === 229
        ) {
          return;
        }
        // Local editors and portaled menus own their own Escape handling.
        const target = event.target;
        if (
          !(target instanceof Element) ||
          !event.currentTarget.contains(target) ||
          target.matches(
            "input:not([data-browser-input]), textarea, [contenteditable=true]",
          )
        ) {
          return;
        }
        // Consume Escape before the live viewer forwards it to the remote page.
        event.preventDefault();
        event.stopPropagation();
        onToggleFullscreen();
      }}
      aria-label={t(($) => {
        return $.browserSession.title;
      })}
      data-browser-session-sidebar
      className={
        fullscreen ? "h-viewport max-h-viewport min-h-viewport" : undefined
      }
    >
      <div className="flex min-h-0 flex-1 flex-col">
        <BrowserSessionPanel
          signals={signals}
          actions={actions}
          overlay={refined ? overlay : undefined}
        />
      </div>
    </FullscreenPanel>
  );
}
