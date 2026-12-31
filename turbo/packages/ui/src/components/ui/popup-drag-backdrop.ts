// Electron applies drag regions in document order. The portal comes after
// the title bar, so this rectangle lets outside presses reach Base UI.
// Drop it as soon as closing starts, even if the popup stays mounted.
export const popupDragBackdropProps = {
  "data-slot": "popup-drag-backdrop",
  className:
    "pointer-events-none fixed inset-0 hidden mac-window:data-open:block mac-window:[app-region:no-drag]",
};
