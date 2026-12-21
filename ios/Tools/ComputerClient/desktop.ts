import type { DesktopClient } from "../../../turbo/apps/platform/src/signals/remote-desktop-client";
import type { Command } from "./client";

// Translate the native trackpad and input accessory into the same events as
// a physical mouse and keyboard. The web client enforces read-only mode too.
export function desktopControls(
  element: HTMLElement,
  client: DesktopClient,
  controlling: boolean,
  signal: AbortSignal,
) {
  const canvas = element.querySelector("canvas")!;
  let x = 0.5;
  let y = 0.5;
  let zoom = false;
  function key(key: string, down: boolean) {
    canvas.dispatchEvent(
      new KeyboardEvent(down ? "keydown" : "keyup", { key }),
    );
  }
  function pointer(buttons = 0) {
    const rect = canvas.getBoundingClientRect();
    canvas.dispatchEvent(
      new PointerEvent("pointermove", {
        isPrimary: true,
        pointerType: "mouse",
        buttons,
        clientX: rect.left + x * rect.width,
        clientY: rect.top + y * rect.height,
      }),
    );
  }
  function magnify() {
    canvas.style.transformOrigin = x * 100 + "% " + y * 100 + "%";
    canvas.style.transform = zoom ? "scale(2)" : "";
    void window.webkit.messageHandlers.computer.postMessage({
      magnification: zoom ? { x, y } : null,
    });
  }
  magnify();
  return (command: Command) => {
    if (signal.aborted) return;
    if (command.action === "watch") {
      client.control(false);
      return;
    }
    if (command.action === "control") {
      client.control(!controlling);
      return;
    }
    if (command.action === "zoom") {
      zoom = !zoom;
      magnify();
      return;
    }
    if (command.action === "move") {
      x = Math.min(1, Math.max(0, x + (command.x ?? 0) / canvas.clientWidth));
      y = Math.min(1, Math.max(0, y + (command.y ?? 0) / canvas.clientHeight));
      if (zoom) magnify();
      if (controlling) pointer();
      return;
    }
    if (!controlling) return;
    switch (command.action) {
      case "click":
        pointer(command.value === "right" ? 2 : 1);
        pointer();
        break;
      case "scroll":
        canvas.dispatchEvent(
          new WheelEvent("wheel", { deltaY: command.y ?? 0 }),
        );
        break;
      case "key":
        if (command.value) {
          key(command.value, true);
          key(command.value, false);
        }
        break;
      case "text":
        for (const character of command.value ?? "") {
          const name = character === "\n" ? "Enter" : character;
          key(name, true);
          key(name, false);
        }
        break;
    }
  };
}
