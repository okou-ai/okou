export function hasOpenDialog(doc: Document): boolean {
  // A retained dialog stays mounted. Keep blocking input through its exit
  // animation until the popup or its viewport is hidden.
  return (
    doc.querySelector('[role="dialog"]:not([hidden], [hidden] *)') !== null
  );
}
