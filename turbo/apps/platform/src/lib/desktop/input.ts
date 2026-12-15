// Both native input helpers use X11 keysyms and display pixels.
function keyboardInput(
  canvas: HTMLCanvasElement,
  send: (data: Uint8Array<ArrayBuffer>) => void,
  enabled: () => boolean,
  signal: AbortSignal,
) {
  const keys = new Map<string, number>([
    ["Backspace", 0xff_08],
    ["Tab", 0xff_09],
    ["Enter", 0xff_0d],
    ["Escape", 0xff_1b],
    ["Delete", 0xff_ff],
    ["Home", 0xff_50],
    ["ArrowLeft", 0xff_51],
    ["ArrowUp", 0xff_52],
    ["ArrowRight", 0xff_53],
    ["ArrowDown", 0xff_54],
    ["PageUp", 0xff_55],
    ["PageDown", 0xff_56],
    ["End", 0xff_57],
    ["Insert", 0xff_63],
    ["Shift", 0xff_e1],
    ["Control", 0xff_e3],
    ["CapsLock", 0xff_e5],
    ["Meta", 0xff_eb],
    ["Alt", 0xff_e9],
    ["AltGraph", 0xfe_03],
  ]);
  for (let n = 1; n <= 12; n++) {
    keys.set(`F${n}`, 0xff_bd + n);
  }

  function keysym(event: KeyboardEvent) {
    const key = event.key;
    if (event.code === "NumpadEnter") {
      return 0xff_8d;
    }
    const special = keys.get(key);
    if (special) {
      return event.location === KeyboardEvent.DOM_KEY_LOCATION_RIGHT
        ? special + 1
        : special;
    }
    const point = key.codePointAt(0);
    if (point && String.fromCodePoint(point) === key) {
      return point <= 255 ? point : point + 0x01_00_00_00;
    }
    return undefined;
  }

  const held = new Map<string, number>();
  function key(down: boolean, symbol: number) {
    const bytes = new Uint8Array(6);
    bytes.set([2, Number(down)]);
    new DataView(bytes.buffer).setUint32(2, symbol);
    send(bytes);
  }
  function keyboard(event: KeyboardEvent) {
    if (!enabled()) {
      return;
    }
    event.preventDefault();
    event.stopPropagation();
    const id = event.code || event.key;
    const down = event.type === "keydown";
    const symbol = held.get(id) ?? (down ? keysym(event) : undefined);
    if (symbol) {
      if (down) {
        held.set(id, symbol);
      } else {
        held.delete(id);
      }
      key(down, symbol);
    }
  }
  canvas.addEventListener("keydown", keyboard, { signal });
  canvas.addEventListener("keyup", keyboard, { signal });
  return () => {
    for (const symbol of held.values()) {
      key(false, symbol);
    }
    held.clear();
  };
}

type Send = (
  data: Uint8Array<ArrayBuffer>,
  merge?: "motion" | "scroll",
) => void;

// Only adjacent, unsent motion can be replaced. Button and key transitions
// are barriers. Keep the newest target and the full signed scroll distance.
export function mergeInput(
  pending: Uint8Array<ArrayBuffer>,
  next: Uint8Array<ArrayBuffer>,
) {
  if (pending[0] === 5) {
    const previous = new DataView(pending.buffer);
    const current = new DataView(next.buffer);
    const dx = previous.getInt16(5) + current.getInt16(5);
    const dy = previous.getInt16(7) + current.getInt16(7);
    if (Math.abs(dx) > 32_767 || Math.abs(dy) > 32_767) {
      return false;
    }
    current.setInt16(5, dx);
    current.setInt16(7, dy);
  }
  pending.set(next);
  return true;
}

function pixelWheel(send: Send, canvas: HTMLCanvasElement) {
  let remainderX = 0;
  let remainderY = 0;
  return {
    reset() {
      remainderX = 0;
      remainderY = 0;
    },
    scroll(event: WheelEvent, x: number, y: number) {
      const scale =
        event.deltaMode === 1
          ? 16
          : event.deltaMode === 2
            ? Math.max(1, canvas.clientHeight)
            : 1;
      const rawX = remainderX + event.deltaX * scale;
      const rawY = remainderY + event.deltaY * scale;
      const dx = Math.trunc(rawX);
      const dy = Math.trunc(rawY);
      remainderX = rawX - dx;
      remainderY = rawY - dy;
      if (!dx && !dy) {
        return;
      }
      const data = new Uint8Array(9);
      data[0] = 5;
      const view = new DataView(data.buffer);
      view.setUint16(1, x);
      view.setUint16(3, y);
      view.setInt16(5, Math.min(32_767, Math.max(-32_767, dx)));
      view.setInt16(7, Math.min(32_767, Math.max(-32_767, dy)));
      send(data, "scroll");
    },
  };
}

function pixel(at: number, size: number, pixels: number) {
  return Math.min(pixels - 1, Math.max(0, Math.floor((at * pixels) / size)));
}

export function desktopInput(
  canvas: HTMLCanvasElement,
  localCursor: boolean,
  send: Send,
  signal: AbortSignal,
  pixelScroll: boolean,
) {
  const wheel = pixelScroll ? pixelWheel(send, canvas) : undefined;
  let active = false;
  let buttons = 0;
  let x = 0;
  let y = 0;
  let cursor: string | undefined;

  const releaseKeys = keyboardInput(
    canvas,
    send,
    () => {
      return active;
    },
    signal,
  );
  function pointer(mask: number, motion = false) {
    send(
      Uint8Array.of(3, mask, x >> 8, x, y >> 8, y),
      motion ? "motion" : undefined,
    );
  }
  function release() {
    wheel?.reset();
    releaseKeys();
    if (buttons) {
      buttons = 0;
      pointer(0);
    }
  }
  function position(event: MouseEvent) {
    const rect = canvas.getBoundingClientRect();
    x = pixel(event.clientX - rect.left, rect.width, canvas.width);
    y = pixel(event.clientY - rect.top, rect.height, canvas.height);
  }
  function move(event: PointerEvent) {
    if (!active || !event.isPrimary) {
      return;
    }
    event.preventDefault();
    if (event.type === "pointerdown") {
      canvas.focus({ preventScroll: true });
      canvas.setPointerCapture(event.pointerId);
    }
    position(event);
    const previous = buttons;
    const mask = event.buttons;
    buttons = (mask & 1) | ((mask & 2) << 1) | ((mask & 4) >> 1);
    pointer(buttons, event.type === "pointermove" && buttons === previous);
  }
  for (const name of ["pointermove", "pointerdown", "pointerup"] as const) {
    canvas.addEventListener(name, move, { signal });
  }
  canvas.addEventListener("pointercancel", release, { signal });
  canvas.addEventListener(
    "contextmenu",
    (event) => {
      if (active) {
        event.preventDefault();
      }
    },
    { signal },
  );
  canvas.addEventListener(
    "wheel",
    (event) => {
      if (!active) {
        return;
      }
      event.preventDefault();
      position(event);
      if (wheel) {
        wheel.scroll(event, x, y);
        return;
      }
      const vertical = event.deltaY < 0 ? 8 : event.deltaY > 0 ? 16 : 0;
      const horizontal = event.deltaX < 0 ? 32 : event.deltaX > 0 ? 64 : 0;
      pointer(buttons | vertical | horizontal);
      pointer(buttons);
    },
    { passive: false, signal },
  );
  canvas.addEventListener("blur", release, { signal });
  window.addEventListener("blur", release, { signal });
  document.addEventListener("visibilitychange", release, { signal });
  function clearCursor() {
    if (cursor) {
      URL.revokeObjectURL(cursor);
      cursor = undefined;
    }
  }
  signal.addEventListener("abort", clearCursor, { once: true });
  return {
    control(enabled: boolean) {
      active = enabled;
      canvas.tabIndex = enabled ? 0 : -1;
      canvas.style.touchAction = enabled ? "none" : "auto";
      canvas.style.cursor = enabled && !localCursor ? "none" : "default";
      if (!active) {
        release();
        clearCursor();
      }
      if (localCursor) {
        send(Uint8Array.of(1, Number(enabled)));
      }
    },
    shape(data: Uint8Array<ArrayBuffer>) {
      if (!active || !localCursor) {
        return;
      }
      clearCursor();
      if (data.length < 3) {
        canvas.style.cursor = "default";
        return;
      }
      cursor = URL.createObjectURL(
        new Blob([data.subarray(2)], { type: "image/png" }),
      );
      canvas.style.cursor = `url("${cursor}") ${data[0]} ${data[1]}, default`;
    },
  };
}
