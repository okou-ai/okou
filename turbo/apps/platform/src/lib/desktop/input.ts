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

export function desktopInput(
  canvas: HTMLCanvasElement,
  localCursor: boolean,
  send: (data: Uint8Array<ArrayBuffer>) => void,
  signal: AbortSignal,
) {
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
  function pointer(mask: number) {
    send(Uint8Array.of(3, mask, x >> 8, x, y >> 8, y));
  }
  function release() {
    releaseKeys();
    if (buttons) {
      buttons = 0;
      pointer(0);
    }
  }
  function position(event: MouseEvent) {
    const rect = canvas.getBoundingClientRect();
    const pixel = (at: number, size: number, pixels: number) => {
      return Math.min(
        pixels - 1,
        Math.max(0, Math.floor((at * pixels) / size)),
      );
    };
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
    const mask = event.buttons;
    buttons = (mask & 1) | ((mask & 2) << 1) | ((mask & 4) >> 1);
    pointer(buttons);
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
