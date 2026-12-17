// Measure both ends on each dismissal. The launcher lives in the desktop
// rail or the mobile tab bar, and its position can change while the guide is open.
export function collapseGuide(
  panel: HTMLElement,
  trophy: HTMLElement,
  finish: () => void,
) {
  if (
    typeof panel.animate !== "function" ||
    window.matchMedia("(prefers-reduced-motion: reduce)").matches
  ) {
    return null;
  }
  const start = panel.getBoundingClientRect();
  const end = trophy.getBoundingClientRect();
  if (!start.width || !start.height || !end.width || !end.height) {
    return null;
  }
  const x = end.left + end.width / 2 - start.left - start.width / 2;
  const y = end.top + end.height / 2 - start.top - start.height / 2;
  const scale = Math.min(end.width / start.width, end.height / start.height);
  const flight = panel.animate(
    [
      { transform: "translate(0,0) scale(1)", opacity: 1 },
      {
        transform: `translate(${x * 0.3}px,${y * 0.18}px) scale(.63)`,
        opacity: 1,
        offset: 0.38,
        borderRadius: "36px",
      },
      {
        transform: `translate(${x * 0.92}px,${y * 0.9}px) scale(.13)`,
        opacity: 0.84,
        offset: 0.84,
        borderRadius: "100px",
      },
      {
        transform: `translate(${x}px,${y}px) scale(${scale})`,
        opacity: 0,
        borderRadius: "50%",
      },
    ],
    { duration: 420, easing: "cubic-bezier(.45,0,.23,1)", fill: "forwards" },
  );
  const overlay = panel
    .closest('[data-slot="dialog-portal"]')
    ?.querySelector('[data-slot="dialog-overlay"]');
  const fade = overlay?.animate([{ opacity: 1 }, { opacity: 0 }], {
    duration: 360,
    fill: "forwards",
  });
  let bounce: Animation | undefined;
  flight.onfinish = () => {
    bounce = trophy.animate(
      [
        { transform: "scale(1)" },
        { transform: "scale(1.36) rotate(-9deg)", offset: 0.32 },
        { transform: "scale(.95) rotate(5deg)", offset: 0.68 },
        { transform: "scale(1)" },
      ],
      { duration: 360, easing: "ease-out" },
    );
    finish();
  };
  // Keep the last frame through the dialog's own exit transition. Reset it
  // before reopening, or immediately when the active workspace unmounts.
  return {
    cancel() {
      flight.onfinish = null;
      flight.cancel();
      fade?.cancel();
      bounce?.cancel();
    },
  };
}
