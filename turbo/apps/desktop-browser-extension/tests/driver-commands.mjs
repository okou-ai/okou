// Abbreviated agent-browser requests for the worker and focus fixtures.
// The real binary supplies the full declarations in agent-browser.mjs.
export const clearField = `function() {
  const isTextControl = (n) => n.localName === 'input' || n.localName === 'textarea';
  this.select && this.select();
  this.value = '';
}`;

export async function clickNode(cdp, objectId, point) {
  const { result } = await cdp("Runtime.callFunctionOn", {
    objectId,
    functionDeclaration: `async function() {
      const domToString = Object.prototype.toString;
      return { connected: true, x: point.x, y: point.y, reason: notActionable(this, point.inView) };
    }`,
  });
  const { visualViewport, cssVisualViewport } = await cdp(
    "Page.getLayoutMetrics",
  );
  const { pageX, pageY } = visualViewport ?? cssVisualViewport;
  const x = Math.round((point ?? result.value).x);
  const y = Math.round((point ?? result.value).y);
  await cdp("DOM.getNodeForLocation", {
    x: x + Math.round(pageX),
    y: y + Math.round(pageY),
  });
  for (const type of ["mousePressed", "mouseReleased"])
    await cdp("Input.dispatchMouseEvent", {
      type,
      x,
      y,
      button: "left",
      clickCount: 1,
    });
}
