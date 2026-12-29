import selectionStyles from "./mac-selection-fixture.css?inline";

export function mountMacSelectionStyles(signal: AbortSignal) {
  const sheet = document.createElement("style");
  sheet.textContent = selectionStyles;
  document.head.append(sheet);
  document.documentElement.dataset.macTitlebar = "";
  signal.addEventListener(
    "abort",
    () => {
      delete document.documentElement.dataset.macTitlebar;
      sheet.remove();
    },
    { once: true },
  );
}
