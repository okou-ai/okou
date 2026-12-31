export function hasOpenDialog(doc: Document, except?: string): boolean {
  // A retained dialog stays mounted. Keep blocking input through its exit
  // animation until the popup or its viewport is hidden.
  const visible = '[role="dialog"]:not([hidden], [hidden] *)';
  return (
    doc.querySelector(except ? `${visible}:not(${except})` : visible) !== null
  );
}
