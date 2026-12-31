import {
  Component,
  useCallback,
  useState,
  type ComponentPropsWithoutRef,
} from "react";
import { createPortal } from "react-dom";
import { cn } from "../../lib/utils";
import {
  captureScrollAnchor,
  restoreScrollAnchor,
  type ScrollAnchorSnapshot,
} from "../../lib/scroll-anchor";
import { Panel } from "./panel";

type FullscreenPanelProps = ComponentPropsWithoutRef<"div"> & {
  readonly as?: "div" | "aside";
  readonly fullscreen: boolean;
  readonly onExitFullscreen?: () => void;
  /** Opt in a reflowing document to reading-position preservation. */
  readonly scrollAnchor?: {
    readonly viewportSelector: string;
    readonly anchorSelector: string;
  };
};

type FullscreenPanelMount = {
  readonly portal: HTMLDivElement;
};

type FullscreenPanelPortalProps = FullscreenPanelProps & {
  readonly mount: FullscreenPanelMount;
};

// getSnapshotBeforeUpdate is the React boundary that can read the old layout
// before any DOM mutations. A layout effect would see the new fullscreen width.
class FullscreenPanelPortal extends Component<
  FullscreenPanelPortalProps,
  Record<string, never>,
  ScrollAnchorSnapshot | null
> {
  private readonly handleEscape = (event: KeyboardEvent) => {
    const { fullscreen, onExitFullscreen, mount } = this.props;
    const target = event.target;
    if (
      !fullscreen ||
      !onExitFullscreen ||
      event.key !== "Escape" ||
      event.defaultPrevented ||
      event.isComposing ||
      event.keyCode === 229 ||
      mount.portal.ownerDocument.fullscreenElement ||
      (target instanceof Element &&
        target.closest(
          '[role="dialog"], [role="menu"], [role="listbox"], [role="alertdialog"]',
        ))
    ) {
      return;
    }
    event.preventDefault();
    onExitFullscreen();
  };

  public componentDidMount() {
    this.props.mount.portal.ownerDocument.addEventListener(
      "keydown",
      this.handleEscape,
    );
  }

  public componentWillUnmount() {
    this.props.mount.portal.ownerDocument.removeEventListener(
      "keydown",
      this.handleEscape,
    );
  }

  public getSnapshotBeforeUpdate(previous: FullscreenPanelPortalProps) {
    const { fullscreen, mount, scrollAnchor } = this.props;
    if (previous.fullscreen === fullscreen || !scrollAnchor) {
      return null;
    }
    return captureScrollAnchor(mount.portal, scrollAnchor);
  }

  public componentDidUpdate(
    _previous: FullscreenPanelPortalProps,
    _state: Record<string, never>,
    snapshot: ScrollAnchorSnapshot | null,
  ) {
    try {
      if (snapshot) {
        restoreScrollAnchor(snapshot);
      }
    } finally {
      if (snapshot && !snapshot.anchoringAlreadyDisabled) {
        snapshot.viewport.classList.remove("[overflow-anchor:none]");
      }
    }
  }

  public render() {
    const {
      as: Surface = "div",
      children,
      className,
      fullscreen,
      mount,
      scrollAnchor: _scrollAnchor,
      onExitFullscreen: _onExitFullscreen,
      ...props
    } = this.props;
    return createPortal(
      <Panel
        render={<Surface />}
        {...props}
        data-panel-fullscreen={fullscreen ? "" : undefined}
        className={cn(
          fullscreen &&
            "fixed inset-0 z-40 h-viewport max-h-viewport min-h-viewport p-safe mac-window:pt-0 mac-window:[app-region:no-drag] mac-window:[&_[data-slot=panel-header]]:pl-[max(1rem,env(titlebar-area-x,0px))]",
          className,
        )}
      >
        {children}
      </Panel>,
      mount.portal,
    );
  }
}

export function FullscreenPanel(props: FullscreenPanelProps) {
  const [mount, setMount] = useState<FullscreenPanelMount | null>(null);
  const inlineRef = useCallback((inline: HTMLDivElement | null) => {
    if (!inline) {
      return;
    }
    const portal = inline.ownerDocument.createElement("div");
    portal.className = "contents";
    inline.appendChild(portal);
    setMount({ portal });
    return () => {
      portal.remove();
    };
  }, []);

  return (
    <div ref={inlineRef} className="contents">
      {mount && <FullscreenPanelPortal {...props} mount={mount} />}
    </div>
  );
}
