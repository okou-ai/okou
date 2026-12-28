import { command, computed, state, type State } from "ccstate";
import { onDomEventFn, onRef } from "../utils.ts";

export const INLINE_IMAGE_MIN_ZOOM = 1;
export const INLINE_IMAGE_MAX_ZOOM = 4;
export const INLINE_IMAGE_DOUBLE_CLICK_ZOOM = 1.8;
const INLINE_IMAGE_ZOOM_STEP = 0.4;
const INLINE_IMAGE_KEY_PAN_STEP = 48;
// Match ZoomableArtifactImageCanvas continuous pinch/wheel feel.
const INLINE_IMAGE_WHEEL_SENSITIVITY = 0.006 * 1.5;

export interface InlineImageZoom {
  readonly scale: number;
  readonly x: number;
  readonly y: number;
  readonly dragging: boolean;
  readonly smooth: boolean;
}

export type InlineZoomKeyAction =
  "zoomIn" | "zoomOut" | "reset" | "panLeft" | "panRight" | "panUp" | "panDown";

function defaultInlineImageZoom(smooth = false): InlineImageZoom {
  return {
    scale: INLINE_IMAGE_MIN_ZOOM,
    x: 0,
    y: 0,
    dragging: false,
    smooth,
  };
}

interface ZoomTarget {
  readonly scale: number;
  readonly anchorX: number;
  readonly anchorY: number;
  readonly width: number;
  readonly height: number;
  readonly smooth: boolean;
}

interface PanOrigin {
  readonly pointerId: number;
  readonly clientX: number;
  readonly clientY: number;
  readonly x: number;
  readonly y: number;
}

interface ZoomStates {
  readonly zoom$: State<InlineImageZoom>;
  readonly surface$: State<HTMLDivElement | null>;
  readonly panOrigin$: State<PanOrigin | null>;
  readonly zoomedUrls$: State<ReadonlySet<string>>;
}

function clamp(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, value));
}

function clampPan(
  x: number,
  y: number,
  scale: number,
  size: { width: number; height: number },
): { x: number; y: number } {
  const maxX = Math.max(0, ((scale - 1) * size.width) / 2);
  const maxY = Math.max(0, ((scale - 1) * size.height) / 2);
  return {
    x: clamp(x, -maxX, maxX),
    y: clamp(y, -maxY, maxY),
  };
}

function zoomAroundPoint(
  current: InlineImageZoom,
  target: ZoomTarget,
): InlineImageZoom {
  const clamped = clamp(
    target.scale,
    INLINE_IMAGE_MIN_ZOOM,
    INLINE_IMAGE_MAX_ZOOM,
  );
  const scale =
    clamped <= INLINE_IMAGE_MIN_ZOOM + 0.001
      ? INLINE_IMAGE_MIN_ZOOM
      : Math.round(clamped * 1000) / 1000;
  if (scale <= INLINE_IMAGE_MIN_ZOOM) {
    return {
      scale: INLINE_IMAGE_MIN_ZOOM,
      x: 0,
      y: 0,
      dragging: false,
      smooth: target.smooth,
    };
  }
  const cx = target.anchorX - target.width / 2;
  const cy = target.anchorY - target.height / 2;
  const ratio = scale / current.scale;
  const { x, y } = clampPan(
    cx - ratio * (cx - current.x),
    cy - ratio * (cy - current.y),
    scale,
    { width: target.width, height: target.height },
  );
  return {
    scale,
    x: Math.round(x * 100) / 100,
    y: Math.round(y * 100) / 100,
    dragging: false,
    smooth: target.smooth,
  };
}

function normalizeWheelDeltaY(event: WheelEvent, element: HTMLElement): number {
  let delta = event.deltaY;
  if (event.deltaMode === 1) {
    delta *= 16;
  } else if (event.deltaMode === 2) {
    delta *= element.clientHeight;
  }
  return Number.isFinite(delta) ? delta : 0;
}

function surfaceSize(surface: HTMLDivElement | null) {
  return {
    width: surface?.clientWidth ?? 0,
    height: surface?.clientHeight ?? 0,
  };
}

function keyPanOffset(
  action: Extract<
    InlineZoomKeyAction,
    "panLeft" | "panRight" | "panUp" | "panDown"
  >,
): readonly [number, number] {
  switch (action) {
    case "panLeft": {
      return [INLINE_IMAGE_KEY_PAN_STEP, 0];
    }
    case "panRight": {
      return [-INLINE_IMAGE_KEY_PAN_STEP, 0];
    }
    case "panUp": {
      return [0, INLINE_IMAGE_KEY_PAN_STEP];
    }
    case "panDown": {
      return [0, -INLINE_IMAGE_KEY_PAN_STEP];
    }
  }
}

function createZoomActionCommands({
  zoom$,
  surface$,
  panOrigin$,
  zoomedUrls$,
}: ZoomStates) {
  const recordZoomedUrl$ = command(({ get, set }, url: string | undefined) => {
    if (!url) {
      return;
    }
    const current = get(zoomedUrls$);
    if (!current.has(url)) {
      set(zoomedUrls$, new Set(current).add(url));
    }
  });

  const reset$ = command(({ set }, smooth?: boolean) => {
    set(panOrigin$, null);
    set(zoom$, defaultInlineImageZoom(smooth ?? false));
  });

  const zoomByStep$ = command(
    ({ get, set }, direction: 1 | -1, url?: string) => {
      const current = get(zoom$);
      const { width, height } = surfaceSize(get(surface$));
      const next = zoomAroundPoint(current, {
        scale: current.scale + direction * INLINE_IMAGE_ZOOM_STEP,
        anchorX: width / 2,
        anchorY: height / 2,
        width,
        height,
        smooth: true,
      });
      set(panOrigin$, null);
      set(zoom$, next);
      if (next.scale > INLINE_IMAGE_MIN_ZOOM) {
        set(recordZoomedUrl$, url);
      }
    },
  );

  const toggleDoubleClick$ = command(
    ({ get, set }, anchorX: number, anchorY: number, url?: string) => {
      const current = get(zoom$);
      if (current.scale > INLINE_IMAGE_MIN_ZOOM) {
        set(reset$, true);
        return;
      }
      const { width, height } = surfaceSize(get(surface$));
      set(panOrigin$, null);
      set(
        zoom$,
        zoomAroundPoint(current, {
          scale: INLINE_IMAGE_DOUBLE_CLICK_ZOOM,
          anchorX,
          anchorY,
          width,
          height,
          smooth: true,
        }),
      );
      set(recordZoomedUrl$, url);
    },
  );

  const wheelZoom$ = command(
    ({ get, set }, event: WheelEvent, element: HTMLDivElement) => {
      if (!event.ctrlKey && !event.metaKey) {
        return;
      }
      event.preventDefault();
      const delta = normalizeWheelDeltaY(event, element);
      if (delta === 0) {
        return;
      }
      const exponent = clamp(-delta * INLINE_IMAGE_WHEEL_SENSITIVITY, -20, 20);
      const current = get(zoom$);
      const rect = element.getBoundingClientRect();
      const next = zoomAroundPoint(current, {
        scale: current.scale * Math.exp(exponent),
        anchorX: event.clientX - rect.left,
        anchorY: event.clientY - rect.top,
        width: rect.width,
        height: rect.height,
        smooth: false,
      });
      set(panOrigin$, null);
      set(zoom$, next);
      if (next.scale > INLINE_IMAGE_MIN_ZOOM) {
        set(recordZoomedUrl$, element.dataset.mediaUrl);
        if (!element.contains(element.ownerDocument.activeElement)) {
          element
            .querySelector<HTMLElement>("[data-inline-zoom-canvas]")
            ?.focus({ preventScroll: true });
        }
      }
    },
  );

  const surfaceRef$ = onRef(
    command(({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
      set(surface$, element);
      element.addEventListener(
        "wheel",
        onDomEventFn((event) => {
          set(wheelZoom$, event, element);
        }),
        { passive: false, signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          if (get(surface$) === element) {
            set(surface$, null);
            set(panOrigin$, null);
          }
        },
        { once: true },
      );
    }),
  );

  return { reset$, zoomByStep$, toggleDoubleClick$, surfaceRef$ };
}

function createPanCommands({ zoom$, surface$, panOrigin$ }: ZoomStates) {
  const panByOffset$ = command(({ get, set }, dx: number, dy: number) => {
    const current = get(zoom$);
    if (current.scale <= INLINE_IMAGE_MIN_ZOOM) {
      return;
    }
    const { x, y } = clampPan(
      current.x + dx,
      current.y + dy,
      current.scale,
      surfaceSize(get(surface$)),
    );
    set(zoom$, {
      ...current,
      x: Math.round(x * 100) / 100,
      y: Math.round(y * 100) / 100,
      dragging: false,
      smooth: true,
    });
  });

  const startPan$ = command(
    ({ get, set }, pointerId: number, clientX: number, clientY: number) => {
      const current = get(zoom$);
      if (current.scale <= INLINE_IMAGE_MIN_ZOOM) {
        return;
      }
      set(panOrigin$, {
        pointerId,
        clientX,
        clientY,
        x: current.x,
        y: current.y,
      });
      set(zoom$, { ...current, dragging: true, smooth: false });
    },
  );

  const movePan$ = command(
    ({ get, set }, pointerId: number, clientX: number, clientY: number) => {
      const origin = get(panOrigin$);
      const current = get(zoom$);
      if (
        !origin ||
        origin.pointerId !== pointerId ||
        current.scale <= INLINE_IMAGE_MIN_ZOOM
      ) {
        return;
      }
      const { x, y } = clampPan(
        origin.x + (clientX - origin.clientX),
        origin.y + (clientY - origin.clientY),
        current.scale,
        surfaceSize(get(surface$)),
      );
      set(zoom$, {
        ...current,
        x: Math.round(x * 100) / 100,
        y: Math.round(y * 100) / 100,
        dragging: true,
        smooth: false,
      });
    },
  );

  const endPan$ = command(({ get, set }, pointerId?: number) => {
    const origin = get(panOrigin$);
    if (
      !origin ||
      (pointerId !== undefined && origin.pointerId !== pointerId)
    ) {
      return;
    }
    set(panOrigin$, null);
    const current = get(zoom$);
    if (current.dragging) {
      set(zoom$, { ...current, dragging: false });
    }
  });

  return { panByOffset$, startPan$, movePan$, endPan$ };
}

export function createInlineImageZoom() {
  const states: ZoomStates = {
    zoom$: state<InlineImageZoom>(defaultInlineImageZoom()),
    surface$: state<HTMLDivElement | null>(null),
    panOrigin$: state<PanOrigin | null>(null),
    zoomedUrls$: state<ReadonlySet<string>>(new Set()),
  };
  const fullResReadyUrls$ = state<ReadonlySet<string>>(new Set());
  const actions = createZoomActionCommands(states);
  const pan = createPanCommands(states);

  return {
    state$: computed((get) => {
      return get(states.zoom$);
    }),
    zoomedUrls$: computed((get) => {
      return get(states.zoomedUrls$);
    }),
    fullResReadyUrls$: computed((get) => {
      return get(fullResReadyUrls$);
    }),
    markFullResReady$: command(({ get, set }, url: string) => {
      const current = get(fullResReadyUrls$);
      if (!current.has(url)) {
        set(fullResReadyUrls$, new Set(current).add(url));
      }
    }),
    surfaceRef$: actions.surfaceRef$,
    reset$: actions.reset$,
    zoomByStep$: actions.zoomByStep$,
    toggleDoubleClick$: actions.toggleDoubleClick$,
    startPan$: pan.startPan$,
    movePan$: pan.movePan$,
    endPan$: pan.endPan$,
    handleKey$: command(
      ({ set }, action: InlineZoomKeyAction, url?: string) => {
        if (action === "zoomIn") {
          set(actions.zoomByStep$, 1, url);
        } else if (action === "zoomOut") {
          set(actions.zoomByStep$, -1);
        } else if (action === "reset") {
          set(actions.reset$, true);
        } else {
          const [dx, dy] = keyPanOffset(action);
          set(pan.panByOffset$, dx, dy);
        }
      },
    ),
  };
}
