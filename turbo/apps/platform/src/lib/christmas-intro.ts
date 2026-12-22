// The real link lives in the header. Briefly place the same hit target above
// the empty composer, then crossfade in place without traversing the page.
export function playTreeIntro(
  link: HTMLElement,
  lifetime: AbortSignal,
  onEnd: () => void,
) {
  const doc = link.ownerDocument;
  const win = doc.defaultView;
  const card = doc.querySelector('[data-slot="chat-composer-card"]');
  const glow = link.querySelector("svg");
  const img = link.querySelector("img");
  if (
    !win ||
    !card ||
    !glow ||
    !img ||
    !link.animate ||
    lifetime.aborted ||
    doc.hidden ||
    win.matchMedia("(prefers-reduced-motion: reduce)").matches
  ) {
    return;
  }
  const start = () => {
    const home = link.getBoundingClientRect();
    const box = card.getBoundingClientRect();
    if (
      !home.width ||
      box.top < home.bottom + 90 ||
      card.querySelector("[contenteditable=true]")?.textContent?.trim() ||
      card.querySelector("textarea")?.value
    ) {
      return;
    }
    const size = win.innerWidth < 768 ? 48 : 64;
    const x = box.right - 12 - size / 2;
    const y = box.top - 8 - size / 2;
    if (
      doc
        .elementFromPoint(x, y)
        ?.closest(
          "a,button,[role=button],input,textarea,[contenteditable=true]",
        )
    ) {
      return;
    }
    const pos =
      "translate(" +
      (x - home.left - home.width / 2) +
      "px," +
      (y - home.top - home.height / 2) +
      "px)";
    const rest = pos + " scale(" + size / home.width + ")";
    const move = link.animate(
      [
        {
          opacity: 0,
          transform: rest + " translateY(5px) scale(.82)",
          offset: 0,
          easing: "ease-out",
        },
        { opacity: 1, transform: rest, offset: 0.1 },
        { opacity: 1, transform: rest, offset: 0.78, easing: "ease-in" },
        {
          opacity: 0,
          transform: rest + " translateY(3px) scale(.76)",
          offset: 0.87,
        },
        {
          opacity: 0,
          transform: "scale(.76)",
          offset: 0.88,
          easing: "ease-out",
        },
        { opacity: 1, transform: "scale(1)", offset: 1 },
      ],
      3400,
    );
    const flash = sparkle(glow);
    const options = { signal: lifetime };
    const stop = onEnd;
    move.addEventListener("finish", stop, options);
    lifetime.addEventListener(
      "abort",
      () => {
        move.cancel();
        flash.cancel();
      },
      { once: true },
    );
    win.addEventListener("resize", stop, options);
    doc.addEventListener("visibilitychange", stop, options);
    doc.addEventListener("input", stop, options);
    doc.addEventListener("compositionstart", stop, options);
    card.addEventListener("pointerdown", stop, options);
    link.addEventListener(
      "focus",
      () => {
        if (link.matches(":focus-visible")) {
          stop();
        }
      },
      options,
    );
    link.addEventListener(
      "pointerenter",
      () => {
        move.pause();
      },
      options,
    );
    link.addEventListener(
      "pointerleave",
      () => {
        move.play();
      },
      options,
    );
  };
  if (img.complete && img.naturalWidth) {
    start();
  } else {
    img.addEventListener("load", start, { signal: lifetime, once: true });
  }
}

function sparkle(glow: SVGSVGElement) {
  return glow.animate(
    [
      { opacity: 0, transform: "scale(.2) rotate(-22deg)" },
      { opacity: 1, transform: "scale(1) rotate(0deg)", offset: 0.4 },
      { opacity: 0, transform: "scale(.42) rotate(18deg)" },
    ],
    { duration: 850, delay: 370 },
  );
}
