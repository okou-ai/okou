import type { CSSProperties, ReactNode } from "react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { TransformComponent, TransformWrapper } from "react-zoom-pan-pinch";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import {
  IMAGE_LIGHTBOX_MAX_ZOOM,
  IMAGE_LIGHTBOX_MIN_ZOOM,
  type ZoomableImageCanvasSignals,
} from "../../signals/zoomable-image-canvas.ts";

const IMAGE_ZOOM_STEP = 0.12;
const IMAGE_DOUBLE_CLICK_ZOOM_STEP = 1;
// Match the approved prototype's continuous zoom at 1.50x gesture speed.
const IMAGE_WHEEL_ZOOM_SENSITIVITY = 0.006 * 1.5;

function imageWheelZoomStep(event: WheelEvent, scale: number): number {
  let delta = event.deltaY;
  if (event.deltaMode === 1) {
    delta *= 16;
  } else if (
    event.deltaMode === 2 &&
    event.currentTarget instanceof HTMLElement
  ) {
    delta *= event.currentTarget.clientHeight;
  }
  if (!Number.isFinite(delta)) {
    return 0;
  }

  const exponent = Math.max(
    -20,
    Math.min(20, -delta * IMAGE_WHEEL_ZOOM_SENSITIVITY),
  );
  // The library supplies direction and owns the pointer anchor and bounds.
  return Math.abs(scale * Math.expm1(exponent));
}

/**
 * CSS fits the image to the viewport like `max-*` does, but may also enlarge a
 * smaller image up to `maxUpscale` times its natural width.
 */
const IMAGE_UPSCALE_FIT_WIDTH =
  "w-[min(100cqw,calc(100cqh*var(--zoomable-image-aspect-ratio)),var(--zoomable-image-max-width))]";

function imageUpscaleStyle(
  image: HTMLImageElement | null,
  maxUpscale: number | undefined,
): CSSProperties | undefined {
  if (
    maxUpscale === undefined ||
    !image ||
    image.naturalWidth <= 0 ||
    image.naturalHeight <= 0
  ) {
    // Without both variables the fit width is invalid, so the image keeps its
    // natural size within the viewport bounds.
    return undefined;
  }
  return {
    "--zoomable-image-aspect-ratio": `${String(image.naturalWidth)} / ${String(image.naturalHeight)}`,
    "--zoomable-image-max-width": `${String(image.naturalWidth * maxUpscale)}px`,
  } as CSSProperties;
}

function isImageWheelZoomActivated(keys: string[]): boolean {
  return keys.includes("Control") || keys.includes("Meta");
}

export type ZoomableImageControls = {
  canZoomIn: boolean;
  canZoomOut: boolean;
  resetZoom: () => void;
  zoom: number;
  zoomIn: () => void;
  zoomOut: () => void;
};

type ZoomableArtifactImageCanvasProps = {
  onContextMenu?: React.MouseEventHandler;
  alt: string;
  canvasTestId?: string;
  children?: (controls: ZoomableImageControls) => ReactNode;
  className?: string;
  contentClassName?: string;
  imageClassName?: string;
  imageTestId: string;
  /** Enlarges an image smaller than the viewport, at most by this factor. */
  maxUpscale?: number;
  pendingContent?: ReactNode;
  signals: ZoomableImageCanvasSignals;
  src: string;
};

function ZoomableImageStage({
  alt,
  src,
  ready,
  imageRef,
  imageClassName,
  canvasTestId,
  imageTestId,
  onPointerDown,
}: {
  readonly alt: string;
  readonly src: string;
  readonly ready: boolean;
  readonly imageRef: React.Ref<HTMLImageElement>;
  readonly imageClassName?: string;
  readonly canvasTestId: string;
  readonly imageTestId: string;
  readonly onPointerDown: React.PointerEventHandler<HTMLDivElement>;
}) {
  return (
    <div
      className="min-h-0 min-w-0 flex-1 cursor-grab touch-none overscroll-contain active:cursor-grabbing [container-type:size]"
      data-testid={canvasTestId}
      data-zoomable-image-canvas="true"
      onPointerDown={onPointerDown}
    >
      <TransformComponent
        wrapperStyle={{ height: "100%", width: "100%" }}
        contentStyle={{
          height: "100%",
          width: "100%",
          display: "flex",
          alignItems: "center",
          justifyContent: "center",
        }}
      >
        <img
          key={src}
          ref={imageRef}
          src={src}
          alt={alt}
          hidden={!ready}
          data-testid={imageTestId}
          loading="eager"
          decoding="async"
          fetchPriority="high"
          draggable={false}
          className={cn(
            // Override the library's unlayered image hit-testing rule.
            // Container units refer to the untransformed viewport.
            "pointer-events-auto! block h-auto w-auto max-h-[100cqh] max-w-[100cqw] shrink-0 select-none [-webkit-touch-callout:default]",
            imageClassName,
          )}
        />
      </TransformComponent>
    </div>
  );
}

export function ZoomableArtifactImageCanvas({
  alt,
  onContextMenu,
  canvasTestId = "zoomable-image-canvas",
  children,
  className,
  contentClassName,
  imageClassName,
  imageTestId,
  maxUpscale,
  pendingContent,
  signals,
  src,
}: ZoomableArtifactImageCanvasProps) {
  const { t } = useTranslation();
  const zoom = useGet(signals.zoom$);
  const imageLoadable = useLoadable(signals.decodedImage$);
  const decodedImage =
    imageLoadable.state === "hasData" ? imageLoadable.data : null;
  const imageReady = decodedImage !== null;
  const setDisplayZoom = useSet(signals.setZoom$);
  const imageRef = useSet(signals.imageRef$);
  const initialize = useSet(signals.initialize$);
  const resetZoom = useSet(signals.reset$);
  const focusNavigationOwner = useSet(signals.focusNavigationOwner$);

  return (
    <TransformWrapper
      centerZoomedOut
      disablePadding
      doubleClick={{
        mode: zoom === 1 ? "zoomIn" : "reset",
        step: IMAGE_DOUBLE_CLICK_ZOOM_STEP,
      }}
      initialScale={1}
      maxScale={IMAGE_LIGHTBOX_MAX_ZOOM}
      minScale={IMAGE_LIGHTBOX_MIN_ZOOM}
      autoAlignment={{ disabled: true }}
      onInit={initialize}
      onTransform={(_transform, state) => {
        setDisplayZoom(state.scale);
      }}
      panning={{
        allowMiddleClickPan: false,
        allowRightClickPan: false,
        velocityDisabled: true,
      }}
      pinch={{ allowPanning: false }}
      smooth={false}
      trackPadPanning={{ disabled: false }}
      wheel={{
        activationKeys: isImageWheelZoomActivated,
        step: imageWheelZoomStep,
      }}
    >
      {({ zoomIn, zoomOut }) => {
        const controls: ZoomableImageControls = {
          canZoomIn: zoom < IMAGE_LIGHTBOX_MAX_ZOOM,
          canZoomOut: zoom > IMAGE_LIGHTBOX_MIN_ZOOM,
          resetZoom,
          zoom,
          zoomIn: () => {
            zoomIn(IMAGE_ZOOM_STEP, 0);
          },
          zoomOut: () => {
            zoomOut(IMAGE_ZOOM_STEP, 0);
          },
        };

        return (
          <div
            onContextMenu={onContextMenu}
            className={cn(
              "relative h-full min-h-0 w-full flex-1 overflow-hidden bg-muted/30",
              className,
            )}
          >
            {imageReady ? children?.(controls) : null}
            {!imageReady ? (
              <div className="pointer-events-none absolute inset-0 z-10 flex items-center justify-center text-muted-foreground">
                {imageLoadable.state === "hasError" ? (
                  <span role="alert">
                    {t(($) => {
                      return $.artifacts.preview.genericUnavailable;
                    })}
                  </span>
                ) : (
                  pendingContent
                )}
              </div>
            ) : null}
            <div
              className={cn("absolute inset-0 flex", contentClassName)}
              style={imageUpscaleStyle(decodedImage, maxUpscale)}
            >
              <ZoomableImageStage
                alt={alt}
                src={src}
                ready={imageReady}
                imageRef={imageRef}
                imageClassName={cn(
                  maxUpscale !== undefined && IMAGE_UPSCALE_FIT_WIDTH,
                  imageClassName,
                )}
                canvasTestId={canvasTestId}
                imageTestId={imageTestId}
                onPointerDown={(event) => {
                  // Panning cancels native mousedown focus. Toolbar buttons
                  // remain siblings and retain their own focus behavior.
                  if (event.button === 0) {
                    focusNavigationOwner();
                  }
                }}
              />
            </div>
          </div>
        );
      }}
    </TransformWrapper>
  );
}
