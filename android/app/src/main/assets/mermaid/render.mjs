import mermaid from "./mermaid.esm.min.mjs";

const supported = new Set(["flowchart", "flowchart-v2", "sequence"]);

function emphasizeDecisions(svg, accent, accentText) {
  for (const diamond of svg.querySelectorAll("g.node > polygon.label-container")) {
    const points = diamond.points;
    if (points.numberOfItems !== 4) continue;
    const [first, second, third, fourth] = [0, 1, 2, 3].map((i) => points.getItem(i));
    if (first.x !== third.x || second.y !== fourth.y) continue;
    diamond.style.setProperty("fill", accent);
    for (const label of diamond.parentElement.querySelectorAll(".label text, .label tspan")) {
      label.style.setProperty("fill", accentText);
    }
  }
}

async function rasterize(markup, accent, accentText) {
  const svg = new DOMParser().parseFromString(markup, "image/svg+xml").documentElement;
  if (svg.localName !== "svg") return null;
  const { width, height } = svg.viewBox.baseVal;
  if (!Number.isFinite(width * height) || width < 1 || height < 1) return null;

  const scale = Math.min(3, 2560 / Math.max(width, height), Math.sqrt(2_000_000 / width / height));
  const canvas = document.createElement("canvas");
  canvas.width = Math.max(1, Math.floor(width * scale));
  canvas.height = Math.max(1, Math.floor(height * scale));
  svg.removeAttribute("style");
  emphasizeDecisions(svg, accent, accentText);
  for (const rect of svg.querySelectorAll("g.node > rect.basic.label-container:not([rx])")) {
    rect.setAttribute("rx", "8");
  }
  svg.setAttribute("width", String(canvas.width));
  svg.setAttribute("height", String(canvas.height));
  const image = new Image();
  image.src = "data:image/svg+xml;charset=utf-8," +
    encodeURIComponent(new XMLSerializer().serializeToString(svg));
  await image.decode();
  canvas.getContext("2d").drawImage(image, 0, 0);
  return canvas.toDataURL("image/png").slice("data:image/png;base64,".length);
}

async function render({ source, surface, card, text, muted, accent, accentText, fontSize }) {
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: "strict",
    suppressErrorRendering: true,
    maxTextSize: 50_000,
    maxEdges: 200,
    theme: "base",
    fontFamily: "sans-serif",
    htmlLabels: false,
    secure: [
      "secure", "startOnLoad", "securityLevel", "suppressErrorRendering",
      "maxTextSize", "maxEdges", "theme", "themeCSS", "themeVariables", "fontFamily",
      "htmlLabels", "flowchart", "sequence", "layout", "look",
    ],
    themeVariables: {
      fontSize: `${fontSize}px`,
      background: card,
      mainBkg: surface,
      primaryColor: surface,
      primaryTextColor: text,
      primaryBorderColor: muted,
      secondaryColor: accent,
      secondaryTextColor: accentText,
      secondaryBorderColor: muted,
      tertiaryColor: surface,
      lineColor: muted,
      arrowheadColor: muted,
      textColor: text,
      edgeLabelBackground: card,
      nodeTextColor: text,
      actorBkg: surface,
      actorBorder: muted,
      actorTextColor: text,
      actorLineColor: muted,
      signalColor: muted,
      signalTextColor: text,
      labelBoxBkgColor: accent,
      labelBoxBorderColor: muted,
      labelTextColor: accentText,
      loopTextColor: text,
      noteBkgColor: accent,
      noteBorderColor: muted,
      noteTextColor: accentText,
      activationBkgColor: surface,
      activationBorderColor: muted,
      sequenceNumberColor: surface,
    },
    flowchart: { nodeSpacing: 24, rankSpacing: 24, padding: 8, wrappingWidth: 180, curve: "stepAfter" },
    sequence: { useMaxWidth: false },
  });
  const { svg, diagramType } = await mermaid.render("diagram", source);
  return supported.has(diagramType) ? rasterize(svg, accent, accentText) : null;
}

async function receiveRenderRequest(event) {
  // Android's WebView.postWebMessage sends from the native embedder without a web origin or window.
  if (event.origin !== "") return;
  const port = event.ports[0];
  if (event.source !== null || !port) return;
  window.removeEventListener("message", receiveRenderRequest);
  try {
    port.postMessage(await render(JSON.parse(event.data)) ?? "");
  } catch {
    port.postMessage("");
  } finally {
    port.close();
  }
}

window.addEventListener("message", receiveRenderRequest);
