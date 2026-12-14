import type { Editor } from "@tiptap/core";
import { resolvePlatformEnvironment } from "./platform-host.ts";

interface TraceRow {
  ms: number;
  event: string;
  mount: number;
  visible: boolean;
  active: boolean;
  composing: boolean;
  nativeComposing?: boolean;
  trusted?: boolean;
  inputType?: string;
  changed?: boolean;
  selectionSet?: boolean;
}

declare global {
  interface Window {
    __composerImeTrace?: TraceRow[];
  }
}

export function imePreviewMode(): string | null {
  return resolvePlatformEnvironment() === "production"
    ? null
    : new URLSearchParams(location.search).get("imeTrace");
}

export function traceComposer(editor: Editor, signal: AbortSignal): void {
  const mode = imePreviewMode();
  if (mode !== "1" && mode !== "lab") {
    return;
  }
  const rows = (window.__composerImeTrace ??= []);
  const mount = (rows.at(-1)?.mount ?? 0) + 1;
  const view = editor.view;
  const dom = view.dom;
  function record(event: string, extra: Partial<TraceRow> = {}) {
    if (rows.length >= 600) {
      rows.shift();
    }
    rows.push({
      ms: Math.round(performance.now() * 10) / 10,
      event,
      mount,
      visible: !document.hidden,
      active: document.activeElement === dom,
      composing: view.composing,
      ...extra,
    });
  }
  record("mount");
  function observe(event: Event) {
    record(event.type, {
      trusted: event.isTrusted,
      ...(event instanceof InputEvent ? { inputType: event.inputType } : {}),
      ...(event instanceof InputEvent || event instanceof KeyboardEvent
        ? { nativeComposing: event.isComposing }
        : {}),
    });
  }
  for (const name of [
    "focus",
    "blur",
    "compositionstart",
    "compositionupdate",
    "compositionend",
    "keydown",
    "beforeinput",
    "input",
  ]) {
    dom.addEventListener(name, observe, { capture: true, signal });
  }
  document.addEventListener("visibilitychange", observe, { signal });
  document.addEventListener(
    "selectionchange",
    () => {
      if (document.activeElement === dom) {
        record("selectionchange");
      }
    },
    { signal },
  );
  for (const name of ["focus", "blur"]) {
    window.addEventListener(
      name,
      () => {
        return record("window." + name);
      },
      { signal },
    );
  }
  const transaction = ({
    transaction: tr,
  }: {
    transaction: Editor["state"]["tr"];
  }) => {
    record("transaction", {
      changed: tr.docChanged,
      selectionSet: tr.selectionSet,
    });
  };
  editor.on("transaction", transaction);
  signal.addEventListener("abort", () => {
    record("unmount");
    editor.off("transaction", transaction);
  });
}
