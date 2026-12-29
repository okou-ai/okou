import { ActionError, renderInputFrame } from "./common.js";

// Chrome targets the focused widget, not a DOM node. Run before page scripts
// so even a window capture handler cannot submit a different form on keydown.
// This function is serialized into a private world on the new tab only.
function installEnterGuard() {
  if (window !== window.top) return;
  let pending;
  let takenOver = !document.hidden;
  const stop = () => {
    takenOver = true;
    pending = undefined;
  };
  // Editing can temporarily emulate focus. The worker permanently revokes
  // eligibility on tab activation, including while the document appears visible.
  document.addEventListener("visibilitychange", () => {
    if (pending) stop();
  });
  window.addEventListener("pagehide", stop, { once: true });

  // Keep the route in this document. Chrome chooses the submitter, including
  // image buttons and controls associated through a form attribute.
  function submitter(form) {
    return Array.from(
      document.querySelectorAll("button:default,input:default"),
    ).find((el) => el.form === form && ["submit", "image"].includes(el.type));
  }
  function route(form, button) {
    // Named form controls can shadow properties on the form itself.
    const attr = (name) => Element.prototype.getAttribute.call(form, name);
    return [
      document.baseURI,
      attr("action"),
      attr("target"),
      attr("method"),
      attr("novalidate"),
      document.querySelector("base[target]")?.target,
      button?.formAction,
      button?.formTarget,
      button?.formMethod,
      button?.formNoValidate,
      button?.name,
      button?.value,
      button?.matches(":disabled"),
    ];
  }
  function unchanged(press) {
    const { field, form, button } = press;
    return (
      !press.blocked &&
      field.isConnected &&
      field.form === form &&
      field.type === press.type &&
      !field.matches(":disabled,[readonly],[aria-disabled=true]") &&
      submitter(form) === button &&
      route(form, button).every((value, i) => value === press.route[i])
    );
  }
  function guard(event) {
    const press = pending;
    if (!press || press.up || !event.isTrusted || !document.hidden) return;
    const { type } = event;
    const node = event.composedPath()[0];
    if (type === "click") {
      if (!node?.matches?.("button,input[type=submit],input[type=image]"))
        return;
    } else if (type === "beforeinput") {
      if (event.inputType !== "insertLineBreak") return;
    } else if (type !== "submit" && event.key !== "Enter") return;

    if (type === "keyup") press.up = true;
    const { field, form, button } = press;
    const target = type === "click" ? button : type === "submit" ? form : field;
    if (
      node !== target ||
      (type === "submit" && event.submitter !== (button ?? null)) ||
      !unchanged(press)
    ) {
      press.blocked = true;
      event.preventDefault();
      event.stopImmediatePropagation();
      return;
    }
    if (type === "keydown") press.down = true;
  }
  for (const type of [
    "keydown",
    "keypress",
    "beforeinput",
    "click",
    "submit",
    "keyup",
  ])
    window.addEventListener(type, guard, true);

  globalThis.okouEnter = {
    arm(field) {
      const form = field.form;
      if (
        takenOver ||
        !document.hidden ||
        pending ||
        !form ||
        !field.isConnected ||
        field.matches(":disabled,[readonly],[aria-disabled=true]") ||
        !["text", "search", "email", "tel", "url", "number"].includes(
          field.type,
        ) ||
        field.getRootNode() !== document ||
        (document.activeElement !== document.body &&
          document.activeElement !== field)
      )
        return false;
      const button = submitter(form);
      const target =
        button?.formTarget ||
        Element.prototype.getAttribute.call(form, "target") ||
        document.querySelector("base[target]")?.target;
      if (
        target &&
        !["_self", "_top", "_parent"].includes(target.toLowerCase())
      )
        return false;
      const press = {
        field,
        form,
        button,
        type: field.type,
        route: route(form, button),
      };
      pending = press;
      // Keep protection through a slow renderer. Keyup, takeover or teardown
      // ends the guard. A wall-clock timeout could let a late key through.
      field.focus({ preventScroll: true });
      return true;
    },
    ready() {
      return (
        !!pending &&
        document.hidden &&
        document.activeElement === pending.field &&
        unchanged(pending)
      );
    },
    finish() {
      const press = pending;
      pending = undefined;
      return !!(press?.down && press.up && !press.blocked);
    },
  };
}

export async function installFormEnter(tabId) {
  const worldName = crypto.randomUUID();
  await chrome.debugger.sendCommand(
    { tabId },
    "Page.addScriptToEvaluateOnNewDocument",
    {
      worldName,
      source: "(" + installEnterGuard.toString() + ")()",
    },
  );
  return worldName;
}

export async function pressEnter(
  tabId,
  send,
  backendNodeId,
  contextId,
  eligible,
) {
  let objectId;
  let armed = false;
  let sent = false;
  let confirmed = false;
  const invoke = async (fn) => {
    const response = await send("Runtime.callFunctionOn", {
      objectId,
      functionDeclaration: fn.toString(),
      returnByValue: true,
    });
    return response.result.value === true;
  };
  try {
    const { object } = await send("DOM.resolveNode", {
      backendNodeId,
      executionContextId: contextId,
    });
    objectId = object.objectId;
    const tab = await chrome.tabs.get(tabId);
    if (!objectId || tab.active || tab.pendingUrl || !eligible())
      throw new ActionError("FORM_ENTER_UNSUPPORTED");
    armed = await invoke(function () {
      return globalThis.okouEnter.arm(this);
    });
    if (!armed || !eligible()) throw new ActionError("FORM_ENTER_UNSUPPORTED");

    // Rendering can run page handlers and move focus. Recheck the same
    // document, field and route before dispatch, with capture still armed.
    await renderInputFrame(send);
    const ready = await invoke(function () {
      return globalThis.okouEnter.ready();
    });
    if (!ready || !eligible()) throw new ActionError("FORM_ENTER_UNSUPPORTED");

    // Never forward caller-supplied text, editing commands or key codes.
    const key = { key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 };
    sent = true;
    await send("Input.dispatchKeyEvent", {
      ...key,
      type: "keyDown",
      text: "\r",
      unmodifiedText: "\r",
    });
    if (!eligible()) throw new ActionError("ENTER_UNCONFIRMED");
    await send("Input.dispatchKeyEvent", { ...key, type: "keyUp" });
  } catch {
    // The document can be gone before a dispatched key is acknowledged.
    throw new ActionError(
      sent ? "ENTER_UNCONFIRMED" : "FORM_ENTER_UNSUPPORTED",
    );
  } finally {
    try {
      if (armed)
        confirmed = await invoke(function () {
          return globalThis.okouEnter.finish();
        });
      if (objectId) await send("Runtime.releaseObject", { objectId });
    } catch {
      // Navigation or detach may already have released this document.
    }
  }
  if (!confirmed || !eligible()) throw new ActionError("ENTER_UNCONFIRMED");
  return {};
}
