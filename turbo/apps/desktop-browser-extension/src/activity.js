// Runs in Chrome's isolated world in the top document of a bound tab. Keep
// labels local: the overlay never needs selectors, page text or field values.
export function installActivity(key) {
  if (globalThis.okouActivity?.key === key) return;
  globalThis.okouActivity?.stop();
  const channel = chrome.runtime.connect({ name: key });
  const events = new AbortController();
  const { signal } = events;
  const motion = matchMedia("(prefers-reduced-motion: reduce)");
  const host = document.createElement("div");
  host.setAttribute("aria-hidden", "true");
  host.inert = true;
  const root = host.attachShadow({ mode: "closed" });
  const sheet = new CSSStyleSheet();
  sheet.replaceSync(`
    :host {
      all: initial !important;
      position: fixed !important; inset: 0 !important; z-index: 2147483647 !important;
      overflow: hidden !important; pointer-events: none !important;
      user-select: none !important; contain: strict !important;
      direction: ltr !important; color-scheme: normal !important;
      font: 500 13px/1 system-ui, sans-serif !important;
    }
    :host::before, :host::after { content: none !important }
    * { position: absolute; box-sizing: border-box; pointer-events: none }
    .layer, canvas { inset: 0; width: 100%; height: 100% }
    .cursor, .target, .pulse { top: 0; left: 0; opacity: 0 }
    .cursor { transition: transform .26s cubic-bezier(.22,.7,.28,1), opacity .18s }
    .cursor svg { left: -1px; top: -2px; width: 24px; height: 27px;
      transform: rotate(4deg); filter: drop-shadow(0 1px 1px #37319850) }
    .name { left: 17px; top: 19px; color: white; font: 600 12px/1 system-ui,sans-serif;
      padding: 6px 11px; border: 1px solid #ffffff9c; border-radius: 3px 12px 12px;
      background: linear-gradient(122deg,#5142dc,#6950e7); box-shadow: 0 1px 2px #30308722 }
    .left .name { left: auto; right: 3px; border-radius: 12px 4px 12px 12px }
    .above .name { top: -29px }
    .target { border: 1.5px solid #7761ff90; background: #6c64ff08;
      border-radius: 7px; box-shadow: 0 0 0 3px #8071fb14; transition: opacity .22s }
    .pulse { width: 24px; height: 24px; margin: -12px; border-radius: 50%;
      border: 1.5px solid #745cfc; background: #7a71fc29 }
    .status { left: 50%; bottom: 25px; transform: translateX(-50%); display: flex;
      align-items: center; gap: 9px; width: max-content; max-width: calc(100% - 44px);
      height: 44px; padding: 0 17px; border-radius: 24px; color: white;
      background: #24242bf5; border: 1px solid #ffffff19; box-shadow: 0 3px 12px #13123114 }
    .status * { position: static }
    .status span { white-space: nowrap; overflow: hidden; text-overflow: ellipsis }
    .status svg { width: 19px; height: 19px }
    @media (prefers-reduced-motion: reduce) { * { transition: none !important; animation: none !important } }
    @media print { :host { display: none !important } }
  `);
  root.adoptedStyleSheets = [sheet];
  function add(parent, tag, name) {
    const node = document.createElement(tag);
    if (name) node.className = name;
    parent.append(node);
    return node;
  }
  function icon(parent, box, path, color, outline = false) {
    const ns = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(ns, "svg");
    svg.setAttribute("viewBox", box);
    const shape = document.createElementNS(ns, "path");
    shape.setAttribute("d", path);
    shape.setAttribute("fill", color);
    shape.setAttribute("fill-rule", "evenodd");
    if (outline) {
      shape.setAttribute("stroke", "white");
      shape.setAttribute("stroke-width", "1.9");
      shape.setAttribute("stroke-linejoin", "round");
    }
    svg.append(shape);
    parent.append(svg);
  }
  const layer = add(root, "div", "layer");
  const canvas = add(layer, "canvas");
  const target = add(layer, "div", "target");
  const pulses = [add(layer, "i", "pulse"), add(layer, "i", "pulse")];
  const cursor = add(layer, "div", "cursor");
  icon(
    cursor,
    "0 0 28 30",
    "M3 2.5Q1 1.5 1.7 4l4.2 21.5c.4 2.2 1.7 2.4 2.8.7l5.1-8a3 3 0 0 1 1.7-1.2l9-2.2c2-.5 2-1.8.5-2.6Z",
    "#5742e3",
    true,
  );
  add(cursor, "span", "name").textContent = "Okou";
  const status = add(layer, "div", "status");
  icon(
    status,
    "0 0 800 803",
    "M603.905 167.457C589.107 72.5824 507.091 0 408.052 0H391.948C292.909 0 210.893 72.5824 196.095 167.457C84.6763 187.186 0 284.43 0 401.5C0 518.57 84.6763 615.814 196.095 635.543C210.893 730.418 292.909 803 391.948 803H408.052C507.091 803 589.107 730.418 603.905 635.543C715.324 615.814 800 518.57 800 401.5C800 284.43 715.324 187.186 603.905 167.457ZM533.446 462.622C489.972 557.593 394.947 607.255 321.248 573.551C247.549 539.798 223.031 435.446 266.554 340.475C310.028 245.504 405.054 195.842 478.752 229.546C552.451 263.299 576.969 367.651 533.446 462.622Z",
    "#ffa000",
  );
  const message = add(status, "span");
  document.documentElement.append(host);

  const labels = chrome.i18n.getUILanguage().startsWith("zh")
    ? {
        active: "Okou 正在使用此页面",
        read: "Okou 正在阅读",
        move: "Okou 正在移动指针",
        click: "Okou 正在点击",
        type: "Okou 正在填写",
        scroll: "Okou 正在滚动页面",
        skip: "Okou 已保留你的修改",
      }
    : {
        active: "Okou is using this page",
        read: "Okou is reading",
        move: "Okou is pointing",
        click: "Okou is clicking",
        type: "Okou is typing",
        scroll: "Okou is scrolling",
        skip: "Okou left your edit unchanged",
      };
  let idle;
  let lastClick = -Infinity;
  function reset() {
    clearTimeout(idle);
    cursor.style.opacity = target.style.opacity = "0";
    message.textContent = labels.active;
    status.style.visibility = "";
  }
  function show({ kind, x, y, rect }) {
    // A follow-up snapshot should not erase a click before it is visible.
    if (kind === "read" && cursor.style.opacity === "1") return;
    reset();
    message.textContent = labels[kind];
    idle = setTimeout(reset, 2200);
    if (!(x >= 0 && y >= 0 && x < innerWidth && y < innerHeight)) return;
    if (y > innerHeight - 110 && Math.abs(x - innerWidth / 2) < 180)
      status.style.visibility = "hidden";
    cursor.classList.toggle("left", x > innerWidth - 85);
    cursor.classList.toggle("above", y > innerHeight - 55);
    cursor.style.transform = `translate(${x}px,${y}px)`;
    cursor.style.opacity = "1";
    if (kind === "type" && rect) {
      Object.assign(target.style, {
        left: rect.x - 2 + "px",
        top: rect.y - 2 + "px",
        width: rect.width + 4 + "px",
        height: rect.height + 4 + "px",
        opacity: "1",
      });
    }
    if (kind !== "click" || motion.matches) return;
    lastClick = performance.now();
    pulses.forEach((ring, i) => {
      ring.style.left = x + "px";
      ring.style.top = y + "px";
      for (const effect of ring.getAnimations()) effect.cancel();
      ring.animate(
        [
          { opacity: 1, transform: "scale(.15)" },
          { opacity: 0, transform: "scale(2.6)" },
        ],
        {
          delay: 150 + i * 160,
          duration: 1150,
          easing: "cubic-bezier(.19,.66,.3,1)",
        },
      );
    });
  }

  // Keep the animated texture small. Let Canvas filter the straight edges at
  // display resolution and only sample the curved corners pixel by pixel.
  const ink = canvas.getContext("2d");
  const steps = 640;
  const depth = 64;
  const strip = new OffscreenCanvas(depth, steps + 1);
  const brush = strip.getContext("2d");
  const image = new ImageData(depth, steps + 1);
  const texture = new Uint32Array(image.data.buffer);
  const falloff = Float32Array.from({ length: 401 }, (_, i) =>
    Math.exp(-i / 40),
  );
  const colors = [
    [60, 187],
    [57, 131],
    [78, 82],
    [132, 77],
    [181, 100],
    [113, 81],
    [54, 112],
    [66, 203],
    [55, 162],
    [72, 91],
    [137, 78],
    [170, 97],
    [94, 92],
    [54, 140],
    [67, 206],
  ];
  const sides = [];
  const corners = [];
  function fit() {
    sides.length = corners.length = 0;
    const w = innerWidth,
      h = innerHeight;
    if (!ink || !brush || !w || !h || document.hidden) return;
    // Support Retina through 5K, bounding canvas memory and per-corner work
    // even under extreme page zoom.
    const scale = Math.min(devicePixelRatio, 2, 5120 / Math.max(w, h));
    const width = (canvas.width = Math.round(w * scale));
    const height = (canvas.height = Math.round(h * scale));
    const size = Math.min(Math.round(depth * scale), width >> 1, height >> 1);
    if (!size) return;
    const extent = Math.min(depth, size / scale);
    const radius = Math.min(w < 600 ? 16 : 20, extent);
    const density = steps / (2 * (width + height));

    // Each transform turns the same strip clockwise, with depth facing in.
    function side(start, length, transform) {
      const span = length - 2 * size;
      if (span <= 0) return;
      sides.push({
        transform,
        start: (start + size) * density + 0.5,
        samples: span * density,
        span,
        size,
        extent,
      });
    }
    side(0, width, [0, 1, 1, 0, 0, 0]);
    side(width, height, [-1, 0, 0, 1, width, 0]);
    side(width + height, width, [0, -1, -1, 0, width, height]);
    side(2 * width + height, height, [1, 0, 0, -1, 0, height]);

    function corner(left, top, position, direction) {
      const img = ink.createImageData(size, size);
      // Cache the top-left texel and both bilinear weights across frames.
      const map = new Float32Array(size * size * 3);
      for (let i = 0; i < size * size; i++) {
        const x = (i % size) + 0.5;
        const y = Math.floor(i / size) + 0.5;
        const u = left ? size - x : x;
        const v = top ? size - y : y;
        const d = Math.min(u, v);
        const inset =
          u < radius * scale && v < radius * scale
            ? radius - Math.hypot(radius - u / scale, radius - v / scale)
            : d / scale;
        // Map the diagonal to the corner's color and meet both sides at
        // exactly the same position along the perimeter.
        const along = ((u - v) * size) / (size - d);
        const row = ((position + direction * along) * density + steps) % steps;
        const col = Math.min(depth - 1, Math.max(0, inset - 0.5));
        const a = Math.floor(row);
        const b = Math.min(depth - 2, Math.floor(col));
        map[3 * i] = (a * depth + b) * 4;
        map[3 * i + 1] = row - a;
        map[3 * i + 2] = col - b;
      }
      corners.push({ left, top, img, map });
    }
    corner(0, 0, 0, 1);
    corner(width - size, 0, width, -1);
    corner(width - size, height - size, width + height, 1);
    corner(0, height - size, 2 * width + height, -1);
  }

  function paintCorner({ left, top, img, map }) {
    const data = image.data;
    const pixels = img.data;
    for (let i = 0, out = 0; i < map.length; i += 3) {
      const row = map[i + 1];
      const col = map[i + 2];
      for (let c = 0; c < 4; c++) {
        const p = map[i] + c;
        const q = p + depth * 4;
        const from = data[p] + (data[q] - data[p]) * row;
        const to = data[p + 4] + (data[q + 4] - data[p + 4]) * row;
        pixels[out++] = from + (to - from) * col;
      }
    }
    ink.putImageData(img, left, top);
  }

  function paint(now) {
    const t = now / 1000;
    const pulse = motion.matches
      ? 0
      : Math.max(0, 1 - (now - lastClick) / 1080);
    const compact = innerWidth < 600;
    for (let i = 0; i < steps; i++) {
      const a = (i / steps) * Math.PI * 2;
      const phase =
        i / steps -
        t * 0.016 +
        0.019 * Math.sin(a * 3 + t * 0.63) +
        0.011 * Math.cos(a * 4 - t * 0.64);
      const p = (phase - Math.floor(phase)) * colors.length;
      const from = colors[Math.floor(p)],
        to = colors[(Math.floor(p) + 1) % colors.length];
      const r = from[0] + (to[0] - from[0]) * (p % 1);
      const g = from[1] + (to[1] - from[1]) * (p % 1);
      const spin = Math.cos(a * 3 - t * 0.71);
      const breath =
        0.54 +
        0.19 * Math.sin(a * 7 - t * 0.84) +
        0.2 * Math.sin(a * 4 + t * 0.59) +
        0.09 * Math.sin(a * 12 - t * 1.05) +
        0.08 * Math.sin(t * 1.9) +
        0.18 * pulse;
      const flare = (0.5 + 0.5 * Math.cos(a * 7 - t * 0.88 + 1.25 * spin)) ** 5;
      const crest = (0.5 + 0.5 * Math.sin(a * 10 + t * 0.72)) ** 3;
      const width =
        (compact ? 2.9 : 4.4) *
        (0.62 + 0.36 * breath + 0.28 * flare + 0.11 * spin + 0.12 * pulse);
      const softness =
        (compact ? 58 : 40) / (6.5 + 10.8 * breath + 2 * spin + 2 * crest);
      const glow = (0.52 + 0.22 * breath + 0.09 * flare) * 1.13;
      const rim = 0.92 + 0.068 * flare;
      const white = 0.09 + 0.58 * flare + 0.23 * crest;
      for (let j = 0; j < depth; j++) {
        const d = j + 0.5 - width;
        const light = Math.max(0, 1 - Math.abs(d + 0.35) / 1.68) * white;
        const fade =
          glow *
          falloff[Math.max(0, Math.min(400, Math.round(d * softness)))] *
          Math.min(1, (depth - 1 - j) / 18);
        const alpha =
          d < -1 ? rim : d > 1 ? fade : rim + (fade - rim) * (0.5 + d * 0.5);
        texture[i * depth + j] =
          (r + (255 - r) * light) |
          ((g + (255 - g) * light) << 8) |
          (255 << 16) |
          (Math.min(255, Math.round(alpha * 255)) << 24);
      }
    }
    // Duplicate the first sample so filtering wraps across the top left.
    texture.copyWithin(steps * depth, 0, depth);
    // Finish pixel writes before drawImage to avoid flushing the side draws.
    for (const corner of corners) paintCorner(corner);
    brush.putImageData(image, 0, 0);
    for (const { transform, start, span, samples, size, extent } of sides) {
      ink.setTransform(...transform);
      ink.clearRect(0, size, size, span);
      ink.drawImage(strip, 0, start, extent, samples, 0, size, size, span);
    }
  }

  let frame;
  let last = 0;
  function draw(now) {
    if (document.hidden || signal.aborted || !host.isConnected) return;
    if (now - last >= 33) {
      paint(now);
      last = now;
    }
    if (!motion.matches) frame = requestAnimationFrame(draw);
  }
  function restart() {
    cancelAnimationFrame(frame);
    fit();
    if (!corners.length) return;
    last = -Infinity;
    draw(motion.matches ? 0 : performance.now());
  }
  function stop() {
    if (signal.aborted) return;
    events.abort();
    clearTimeout(idle);
    cancelAnimationFrame(frame);
    delete globalThis.okouActivity;
    channel.disconnect();
    if (motion.matches || document.hidden) host.remove();
    else {
      layer.animate([{ opacity: 1 }, { opacity: 0 }], {
        duration: 450,
        fill: "forwards",
      });
      setTimeout(() => host.remove(), 460);
    }
  }
  const edited = new WeakSet();
  const written = new WeakSet();
  const clicks = new WeakMap();
  // Only this isolated world sees the expected values. A snapshot can expire
  // between two edits, but it must not reset the document's draft protection.
  const edits = new WeakMap();
  const pendingFields = new Set();
  let focused;
  let clickFocus;
  let pendingClick;
  let inserting;
  let committing;
  function sensitive(field) {
    return (
      field.matches("input[type=password],input[type=file],:autofill") ||
      /(?:^|\s)(?:one-time-code|current-password|new-password|username|cc-\S+|webauthn)(?:$|\s)/i.test(
        field.getAttribute("autocomplete") ?? "",
      ) ||
      getComputedStyle(field).webkitTextSecurity !== "none"
    );
  }
  function unchanged(field, edit) {
    return (
      field.isConnected &&
      field.getRootNode() === document &&
      field.type === edit.type &&
      field.form === edit.form &&
      !field.matches(":disabled,[readonly],[aria-disabled=true]") &&
      !edited.has(field) &&
      !sensitive(field) &&
      field.value === edit.value
    );
  }
  function intact() {
    for (const field of pendingFields)
      if (!unchanged(field, edits.get(field))) return false;
    return true;
  }
  function editing(field, allowWritten) {
    if (edited.has(field)) return true;
    const edit = edits.get(field);
    if (edit && !unchanged(field, edit)) return true;
    const ownFocus =
      allowWritten &&
      (focused?.field === field ||
        (document.hidden && activity.enterFocus === field));
    if (!ownFocus && field.matches(":focus")) return true;
    // Submitting a form sets :user-valid / :user-invalid even for untouched
    // fields. Keep that pre-bind signal unless we wrote this exact control.
    if (allowWritten && written.has(field)) return false;
    return field.matches(":user-valid,:user-invalid");
  }
  function isToggle(field) {
    return field.matches("input[type=checkbox],input[type=radio]");
  }
  function textField(field) {
    return (
      field.matches("input,textarea") &&
      ["text", "search", "textarea"].includes(field.type)
    );
  }
  function snapshot(field) {
    return { field, type: field.type, form: field.form, value: field.value };
  }
  // A native button can focus a different control. Match the actual node
  // after dispatch to its untouched default before the click. Never mark
  // that default as written or allow the click to authorize typing.
  function trackClick(id, control) {
    pendingClick = undefined;
    if (!document.hidden) return false;
    const active = document.activeElement;
    // Do not transfer an existing click's permission to a different field.
    const target = control ?? clickFocus?.field;
    const fields = target
      ? [target]
      : document.querySelectorAll('input[value]:not([value=""]),textarea');
    let defaults;
    for (const field of fields) {
      if (field === active) {
        if (clickFocus) defaults = new WeakMap([[field, clickFocus]]);
        continue;
      }
      if (
        !textField(field) ||
        written.has(field) ||
        editing(field) ||
        sensitive(field) ||
        !field.value ||
        field.value !== field.defaultValue
      )
        continue;
      defaults ??= new WeakMap();
      defaults.set(field, snapshot(field));
    }
    if (!defaults) return false;
    pendingClick = { id, defaults };
    return true;
  }
  function finishClick(id) {
    if (pendingClick?.id !== id) return;
    clickFocus = pendingClick.defaults.get(document.activeElement);
    pendingClick = undefined;
  }
  function canLeave(next, backgroundOnly, click = false) {
    if (!intact()) return false;
    const active = document.activeElement;
    if (clickFocus?.field !== active) clickFocus = undefined;
    if (click && clickFocus)
      return (
        backgroundOnly &&
        document.hidden &&
        unchanged(active, clickFocus) &&
        active.defaultValue === clickFocus.value &&
        !active.matches(":user-valid,:user-invalid")
      );
    if (!active || active === next) return true;
    if (
      active.matches("input,textarea,select,iframe") ||
      active.isContentEditable ||
      active.shadowRoot?.activeElement
    ) {
      if (edits.has(active)) return unchanged(active, edits.get(active));
      // A completed choice can retain focus. Protect the control itself
      // without treating that focus as an unfinished text edit.
      if (isToggle(active)) return !sensitive(active);
      return (
        backgroundOnly &&
        document.hidden &&
        textField(active) &&
        active.value === "" &&
        active.defaultValue === "" &&
        !sensitive(active) &&
        !editing(active) &&
        !written.has(active)
      );
    }
    return true;
  }
  function prepare(field, backgroundOnly, focus) {
    if (
      !canLeave(field, backgroundOnly) ||
      sensitive(field) ||
      edited.has(field)
    )
      return false;
    const prior = edits.get(field);
    if (prior && !unchanged(field, prior)) return false;
    const active = document.activeElement === field;
    if (
      !prior &&
      (field.matches(":user-valid,:user-invalid") ||
        field.value !== field.defaultValue ||
        (active && field.value !== ""))
    )
      return false;
    if (!focus) return true;
    const edit = snapshot(field);
    field.focus({ preventScroll: true });
    if (
      document.activeElement !== field ||
      !unchanged(field, edit) ||
      !intact()
    )
      return false;
    // Match type on an untouched default. Subsequent input uses Chrome's
    // actual selection, including a caret retained between snapshots.
    if (!active)
      field.setSelectionRange(field.value.length, field.value.length);
    focused = edit;
    return true;
  }
  function commit(field) {
    if (
      !focused ||
      focused.field !== field ||
      document.activeElement !== field ||
      !unchanged(field, focused)
    )
      return false;
    committing = field;
    try {
      field.blur();
    } finally {
      committing = undefined;
      focused = undefined;
    }
    return document.activeElement === document.body && intact();
  }
  function insert(field, text, replace, value) {
    const edit = focused;
    const ready = () =>
      edit &&
      edit === focused &&
      edit.field === field &&
      document.activeElement === field &&
      field.matches(":focus") &&
      unchanged(field, edit) &&
      intact();
    if (!ready()) return false;
    if (replace) field.select();
    // Chrome's editing command dispatches native input and change, but skips
    // beforeinput. Allow cancellation, then recheck both the node and caret.
    const start = field.selectionStart,
      end = field.selectionEnd;
    if (
      !field.dispatchEvent(
        new InputEvent("beforeinput", {
          bubbles: true,
          composed: true,
          cancelable: true,
          inputType: "insertText",
          data: text,
        }),
      ) ||
      !ready() ||
      field.selectionStart !== start ||
      field.selectionEnd !== end
    )
      return false;
    inserting = field;
    try {
      // A separate debugger insertText command could hit another frame or a
      // redirected caret. Check focus and edit in the same renderer turn.
      if (!document.execCommand("insertText", false, text)) return false;
    } finally {
      inserting = undefined;
    }
    edit.value = value;
    edits.set(field, edit);
    pendingFields.add(field);
    if (!ready()) return false;
    written.add(field);
    // Blurring an editable combobox dismisses the results of this search.
    return !replace || field.role === "combobox" || commit(field);
  }
  // Direct element actions and foreground edits must not move the real caret.
  let pendingEdit;
  function recordEdit(field, needsChange, value) {
    if (edits.has(field)) {
      edits.get(field).value = value;
      pendingFields.add(field);
    }
    pendingEdit = {
      ref: new WeakRef(field),
      type: field.type,
      needsChange,
      value,
      form: field.form,
    };
  }

  // A searchable list can live in a portal. Tie it to the exact edit that
  // opened it, even when a new accessibility snapshot replaced the handles.
  const choices = new WeakMap();
  const owner = () => focused?.field ?? pendingEdit?.ref.deref();
  function popup(field) {
    if (
      field !== owner() ||
      !written.has(field) ||
      !field.matches('input[role="combobox"][aria-expanded="true"]') ||
      !unchanged(field, focused ?? pendingEdit) ||
      !intact()
    )
      return;
    const id =
      field.getAttribute("aria-controls") || field.getAttribute("aria-owns");
    const list = id && document.getElementById(id);
    if (list?.role === "listbox") return list;
  }
  const label = (option) =>
    (option.getAttribute("aria-label") || option.textContent).trim();
  const enabled = (list, option) =>
    list.contains(option) &&
    option.role === "option" &&
    !option.closest('[aria-disabled="true"],[inert]');
  const visible = (el) =>
    el.checkVisibility({ visibilityProperty: true, opacityProperty: true });
  function row(list, option, name) {
    if (!name || !enabled(list, option) || label(option) !== name) return;
    if (list.offsetWidth || list.offsetHeight) return option;

    // Virtual lists expose a zero-size accessibility mirror beside the
    // rendered rows. Match just one visible label inside this popup.
    const root = list.nextElementSibling;
    if (
      !root ||
      list.parentElement.matches("body,html,form") ||
      list.parentElement.contains(owner())
    )
      return;
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    let match;
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const el = node.parentElement;
      if (
        node.data.trim() !== name ||
        !el.checkVisibility({ visibilityProperty: true }) ||
        !el.offsetWidth ||
        !el.offsetHeight
      )
        continue;
      if (
        match ||
        el.innerText.trim() !== name ||
        el.closest(
          'a,button,label,input,textarea,select,[inert],[aria-disabled="true"],[aria-hidden="true"],[role="button"],[role="link"],[role="listbox"]',
        )
      )
        return;
      match = el;
    }
    return match;
  }
  function rememberChoice(target, field, list, option, name) {
    choices.set(target, {
      field,
      list,
      option,
      name,
      query: field.value,
      priorLabel: field.parentElement?.innerText.trim(),
      priorText: field.ariaValueText,
      selected: option.ariaSelected === "true",
    });
  }
  function resolveOption(option, name) {
    const field = owner();
    if (field?.role !== "combobox" || field.ariaExpanded !== "true")
      return null;
    const list = popup(field);
    if (!list) return;
    const target = row(list, option, name);
    if (!target) return;
    if (!visible(target)) return "animating";
    rememberChoice(target, field, list, option, name);
    return target;
  }
  function canChoose(target) {
    const choice = choices.get(target);
    return (
      !!choice &&
      visible(target) &&
      popup(choice.field) === choice.list &&
      row(choice.list, choice.option, choice.name) === target
    );
  }
  // A foreground fill is virtual. Only focus it for an explicit key when
  // the document has no user caret, and recheck after any focus handlers.
  function prepareChoiceKey(field, key) {
    const list = popup(field);
    if (!list || field.form || !textField(field) || !visible(field))
      return false;
    const active = () => {
      const id = field.getAttribute("aria-activedescendant");
      return id && document.getElementById(id);
    };
    const option = active();
    const name = option && label(option);
    if (key === "Enter" && (!name || !enabled(list, option))) return false;
    if (!focused) {
      if (
        document.activeElement !== document.body ||
        !document.getSelection()?.isCollapsed
      )
        return false;
      field.focus({ preventScroll: true });
      if (
        document.activeElement !== field ||
        popup(field) !== list ||
        active() !== option ||
        (option && (!enabled(list, option) || label(option) !== name))
      )
        return false;
      focused = snapshot(field);
      edits.set(field, focused);
      pendingFields.add(field);
      pendingEdit = undefined;
    }
    if (document.activeElement !== field || !field.matches(":focus"))
      return false;
    if (key === "Enter") rememberChoice(field, field, list, option, name);
    return true;
  }
  function confirmChoice(target) {
    const choice = choices.get(target);
    choices.delete(target);
    if (!choice) return false;
    const { field, option, name, list } = choice;
    if (
      owner() !== field ||
      !field.isConnected ||
      edited.has(field) ||
      sensitive(field)
    )
      return false;
    const selected =
      !choice.selected &&
      list.isConnected &&
      list.contains(option) &&
      option.ariaSelected === "true" &&
      label(option) === name;
    // Closing a popup with the full search string still in the input is
    // not evidence of a selection. Look for a change caused by this action.
    const committed =
      field.ariaExpanded === "false" &&
      ((choice.query !== name && field.value === name) ||
        (choice.priorText !== name && field.ariaValueText === name) ||
        (choice.priorLabel !== name &&
          field.parentElement?.innerText.trim() === name));
    if (!selected && !committed) return false;
    // The selection can replace or clear the query. Only accept that change
    // after verifying the chosen label, never on a click receipt alone.
    if (focused?.field === field) focused.value = field.value;
    if (pendingEdit?.ref.deref() === field) pendingEdit = undefined;
    return true;
  }
  function finishEdit(next) {
    if (
      focused &&
      focused.field !== next &&
      next?.closest("label")?.control !== focused.field
    ) {
      if (!commit(focused.field))
        throw new Error("Field changed before leaving");
      return true;
    }
    if (!pendingEdit) return;
    const { ref, type, needsChange } = pendingEdit;
    const field = ref.deref();
    if (field && (field === next || next?.closest("label")?.control === field))
      return;
    pendingEdit = undefined;
    const value = field?.value;
    function checkField() {
      if (
        !field?.isConnected ||
        field.ownerDocument !== document ||
        field.type !== type ||
        field.value !== value ||
        field.matches(":disabled,[readonly]") ||
        editing(field, true)
      )
        throw new Error("Field changed before leaving");
    }
    checkField();
    if (needsChange) {
      field.dispatchEvent(new Event("change", { bubbles: true }));
      checkField();
    }
    for (const name of ["blur", "focusout"]) {
      field.dispatchEvent(
        new FocusEvent(name, {
          bubbles: name === "focusout",
          composed: true,
          relatedTarget: next,
        }),
      );
      checkField();
    }
    return true;
  }
  function remember(event) {
    const { isTrusted, target, type } = event;
    if (!isTrusted || !(target instanceof Element)) return;
    // isTrusted alone cannot identify user input. Exempt only the synchronous
    // events emitted by the exact native edit or commit in progress.
    if (
      (type === "input" &&
        target === inserting &&
        event.inputType === "insertText") ||
      (type === "change" && target === committing)
    )
      return;
    // A native Enter on a single-line input generates a trusted beforeinput
    // without editing the value. All actual edits still belong to the user.
    if (
      type === "beforeinput" &&
      event.inputType === "insertLineBreak" &&
      document.hidden &&
      target === activity.enterFocus
    )
      return;
    if (type === "click" && event.button === 0) {
      for (const el of event.composedPath()) {
        const click = clicks.get(el);
        if (
          !click ||
          event.clientX !== Math.floor(click.x) ||
          event.clientY !== Math.floor(click.y)
        )
          continue;
        clicks.delete(el);
        channel.postMessage({ click: click.id });
        break;
      }
    }
    // A scripted checkbox click also generates trusted input/change events.
    // Only the originating click distinguishes a person's toggle from ours.
    if (isToggle(target) ? type === "click" : type !== "click")
      edited.add(target);
  }
  let captures = 0;
  function capture(hide) {
    captures = Math.max(0, captures + (hide ? 1 : -1));
    layer.hidden = captures > 0;
  }
  const activity = {
    enterFocus: undefined,
    key,
    stop,
    show,
    sensitive,
    editing,
    prepare,
    insert,
    canLeave,
    trackClick,
    finishClick,
    recordEdit,
    finishEdit,
    resolveOption,
    canChoose,
    prepareChoiceKey,
    confirmChoice,
    written,
    clicks,
    capture,
    host,
  };
  globalThis.okouActivity = activity;
  document.addEventListener(
    "visibilitychange",
    () => {
      activity.enterFocus = undefined;
      clickFocus = pendingClick = undefined;
    },
    { signal },
  );
  window.addEventListener(
    "blur",
    (event) => {
      if (event.target === focused?.field && event.target !== committing) {
        if (edits.get(event.target) === focused) edited.add(event.target);
        focused = undefined;
      }
      if (event.target === activity.enterFocus) activity.enterFocus = undefined;
      if (event.target === clickFocus?.field) clickFocus = undefined;
    },
    { capture: true, signal },
  );
  // A submitted form can be replaced in-place. Keep the weak ownership
  // proof for repeated edits without pinning the old controls indefinitely.
  window.addEventListener(
    "submit",
    (event) => {
      if (!event.isTrusted) return;
      for (const field of pendingFields)
        if (field.form === event.target) pendingFields.delete(field);
    },
    { capture: true, signal },
  );
  channel.onMessage.addListener(show);
  channel.onDisconnect.addListener(stop);
  for (const type of [
    "beforeinput",
    "input",
    "change",
    "compositionstart",
    "click",
  ])
    window.addEventListener(type, remember, { capture: true, signal });
  window.addEventListener("pagehide", stop, { signal });
  window.addEventListener("resize", restart, { signal });
  document.addEventListener("visibilitychange", restart, { signal });
  window.addEventListener(
    "scroll",
    () => {
      if (cursor.style.opacity === "1") reset();
    },
    { signal, capture: true, passive: true },
  );
  // Moving a window across displays can change the pixel ratio without a resize.
  function watchResolution() {
    matchMedia(`(resolution: ${devicePixelRatio}dppx)`).addEventListener(
      "change",
      () => {
        watchResolution();
        restart();
      },
      { once: true, signal },
    );
  }
  watchResolution();
  motion.addEventListener("change", restart, { signal });
  reset();
  if (!motion.matches) layer.animate([{ opacity: 0 }, { opacity: 1 }], 360);
  restart();
}
