import type { ComponentPropsWithoutRef, ReactEventHandler } from "react";
import {
  bindArtifactCheckboxContext,
  type ArtifactCheckboxSelection,
} from "../../lib/artifact-checkbox-context.ts";

type AutoFocusedArtifactIframeProps = Omit<
  ComponentPropsWithoutRef<"iframe">,
  "ref"
> & {
  focusKey: string;
  focusOnMount: boolean;
  onCheckboxSelection?: (selection: ArtifactCheckboxSelection) => void;
};

export function AutoFocusedArtifactIframe({
  focusKey,
  focusOnMount,
  onCheckboxSelection,
  onLoad,
  tabIndex,
  ...props
}: AutoFocusedArtifactIframeProps) {
  const handleLoad: ReactEventHandler<HTMLIFrameElement> = (event) => {
    onLoad?.(event);
    deferIframeFocus(event.currentTarget, focusKey, focusOnMount, "load");
  };

  return (
    <iframe
      {...props}
      ref={(element) => {
        deferIframeFocus(element, focusKey, focusOnMount, "mount");
        if (element && onCheckboxSelection) {
          return bindArtifactCheckboxContext(element, onCheckboxSelection);
        }
        return undefined;
      }}
      onLoad={handleLoad}
      tabIndex={focusOnMount && tabIndex === undefined ? -1 : tabIndex}
    />
  );
}

function deferIframeFocus(
  element: HTMLIFrameElement | null,
  focusKey: string,
  focusOnMount: boolean,
  phase: "load" | "mount",
) {
  if (!element || !focusOnMount) {
    return;
  }
  const datasetKey =
    phase === "load"
      ? "artifactIframeLoadFocusKey"
      : "artifactIframeMountFocusKey";
  if (element.dataset[datasetKey] === focusKey) {
    return;
  }

  element.dataset[datasetKey] = focusKey;
  window.requestAnimationFrame(() => {
    if (element.isConnected && element.dataset[datasetKey] === focusKey) {
      element.focus({ preventScroll: true });
    }
  });
}
