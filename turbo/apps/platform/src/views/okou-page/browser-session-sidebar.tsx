import {
  WorkspacePanelClose,
  WorkspacePanelFullscreen,
} from "./workspace-panel-toggle.tsx";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { pageSignal$ } from "../../signals/page-signal.ts";
import type { Command } from "ccstate";

import type { ReactNode } from "react";
import {
  FullscreenPanel,
  PanelOpenWindow,
  PanelControls,
  PanelBody,
} from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import {
  endSidebarSession$,
  type BrowserSessionSignals,
} from "../../signals/chat-page/browser-session-block.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { inPanelControls } from "../../signals/chat-page/panel-controls.ts";
import { chatPanelToggle$ } from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { BrowserSessionPanel } from "./browser-session-panel.tsx";

interface BrowserSessionSidebarProps {
  readonly signals: BrowserSessionSignals;
  readonly fullscreen: boolean;
  readonly onToggleFullscreen: () => void;
  readonly closeSidebar$: Command<void, [AbortSignal]>;
  /** Control-handoff action shown in the panel header. */
  readonly overlay?: ReactNode;
}

function BrowserSessionActions({
  signals,
  fullscreen,
  onToggleFullscreen,
  onStop,
}: Pick<
  BrowserSessionSidebarProps,
  "signals" | "fullscreen" | "onToggleFullscreen"
> & {
  readonly onStop: () => void;
}) {
  const { t } = useTranslation();
  return (
    <PanelControls
      fullscreen={
        <WorkspacePanelFullscreen
          fullscreen={fullscreen}
          onToggleFullscreen={onToggleFullscreen}
        />
      }
      openWindow={
        <PanelOpenWindow
          href={signals.href}
          aria-label={t(($) => {
            return $.artifacts.actions.openNewWindow;
          })}
        />
      }
      close={
        <WorkspacePanelClose
          onClick={onStop}
          aria-label={t(($) => {
            return $.browserSession.close;
          })}
        />
      }
    />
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
  const closeBrowser = useSet(endSidebarSession$);
  const viewSignal = useViewSignal();
  const pageSignal = useGet(pageSignal$);
  // The explicit Close/Stop action releases the server session after unmount.
  const rootSignal = useGet(rootSignal$);
  const hasPanelToggle = Boolean(useGet(chatPanelToggle$));
  const stopBrowser = () => {
    if (viewSignal.aborted) {
      return;
    }
    detach(
      closeBrowser(closeSidebar$, signals, pageSignal, rootSignal),
      Reason.DomCallback,
      "close thread browser sidebar",
    );
  };
  const actions = (
    <BrowserSessionActions
      signals={signals}
      fullscreen={fullscreen}
      onToggleFullscreen={onToggleFullscreen}
      onStop={stopBrowser}
    />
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
          !(event.currentTarget.contains(target) || inPanelControls(target)) ||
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
    >
      <PanelBody scrollable={false} className="flex flex-col">
        <BrowserSessionPanel
          embedded
          signals={signals}
          actions={actions}
          onStop={hasPanelToggle ? stopBrowser : undefined}
          overlay={refined ? overlay : undefined}
        />
      </PanelBody>
    </FullscreenPanel>
  );
}
