import { command, computed, state, type Command, type Computed } from "ccstate";
import type { ReactZoomPanPinchRef } from "react-zoom-pan-pinch";
import { onRef } from "./utils.ts";

export const IMAGE_LIGHTBOX_MIN_ZOOM = 0.1;
export const IMAGE_LIGHTBOX_MAX_ZOOM = 3;

type CanvasRef<T> = Command<(() => void) | undefined, [T | null]>;

export interface ZoomableImageCanvasSignals {
  readonly decodedImage$: Computed<Promise<HTMLImageElement | null>>;
  readonly zoom$: Computed<number>;
  readonly imageRef$: CanvasRef<HTMLImageElement>;
  readonly initialize$: Command<void, [ReactZoomPanPinchRef]>;
  readonly navigationOwnerRef$: CanvasRef<HTMLDivElement>;
  readonly focusNavigationOwner$: Command<void, []>;
  readonly reset$: Command<void, []>;
  readonly setZoom$: Command<void, [number]>;
}

/** CSS owns image sizing and resting centering; the zoom library owns its transform. */
export function createZoomableImageCanvasSignals(): ZoomableImageCanvasSignals {
  const image$ = state<HTMLImageElement | null>(null);
  const transform$ = state<ReactZoomPanPinchRef | null>(null);
  const navigationOwner$ = state<HTMLDivElement | null>(null);
  const internalZoom$ = state(1);
  const setZoom$ = command(({ set }, zoom: number) => {
    // This is a one-way display projection of the library's actual scale.
    set(internalZoom$, Math.round(zoom * 10_000) / 10_000);
  });

  const decodedImage$ = computed(async (get) => {
    const image = get(image$);
    if (!image) {
      return null;
    }
    await image.decode();
    return image;
  });

  return {
    decodedImage$,
    initialize$: command(({ set }, transform: ReactZoomPanPinchRef) => {
      set(transform$, transform);
      set(setZoom$, transform.state.scale);
    }),
    navigationOwnerRef$: onRef(
      command(({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
        set(navigationOwner$, element);
        // Only take focus from a loading popup, never from a user-selected control.
        if (element.closest("[data-image-preview-dialog]:focus")) {
          element.focus({ preventScroll: true });
        }
        signal.addEventListener(
          "abort",
          () => {
            if (get(navigationOwner$) === element) {
              set(navigationOwner$, null);
            }
          },
          { once: true },
        );
      }),
    ),
    focusNavigationOwner$: command(({ get }) => {
      get(navigationOwner$)?.focus({ preventScroll: true });
    }),
    imageRef$: onRef(
      command(
        ({ get, set }, element: HTMLImageElement, signal: AbortSignal) => {
          set(image$, element);
          signal.addEventListener(
            "abort",
            () => {
              if (get(image$) === element) {
                set(image$, null);
              }
            },
            { once: true },
          );
        },
      ),
    ),
    zoom$: computed((get) => {
      return get(internalZoom$);
    }),
    reset$: command(({ get }) => {
      get(transform$)?.resetTransform(0);
    }),
    setZoom$,
  };
}
