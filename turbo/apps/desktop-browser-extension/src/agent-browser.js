// agent-browser's CDP client uses JavaScript for several operations. Recognize
// its requests, but only dispatch local functions on current snapshot nodes.
// No caller-supplied source is ever evaluated, even on a signature match.
export function operation(source) {
  const code =
    typeof source === "string" ? source.replace(/\s+/g, " ").trim() : "";
  if (code === "function() { return this.isConnected; }") return "connected";
  if (
    code ===
    "function() { return typeof this.value === 'string' ? this.value : ''; }"
  )
    return "value";
  if (code === "function() { this.focus(); }") return "focus";
  if (code.startsWith("function() { this.select && this.select();"))
    return "clear";
  if (code.startsWith("function(x, y) { let topDoc = this.ownerDocument"))
    return "hit";
  if (
    code.startsWith("function() { var el = this;") &&
    code.includes("el.type === 'checkbox'") &&
    code.includes("return el.checked;") &&
    code.endsWith("if (input) return input.checked; return false; }")
  )
    return "checked";
  if (
    code ===
      "function() { return this.innerText || this.textContent || ''; }" ||
    (code.startsWith("function() { const domToString =") &&
      code.endsWith(
        "return get(this, 'innerText') || get(this, 'textContent') || ''; }",
      ))
  )
    return "text";
  if (
    (code.startsWith("async function(vals, by) {") ||
      code.startsWith("function(vals) {")) &&
    code.endsWith("return { matched: wanted.size }; }")
  )
    return "select";

  // 0.45.1 resolves and probes the same control several times. Keep the
  // original node identity and never return its contents or active selection.
  if (code.startsWith("function() { const isTextControl =")) {
    if (code.endsWith("return el; }")) return "control";
    if (code.endsWith("return boxOf(el); }")) return "box";
    if (
      code.endsWith(
        "boxDisabled: box ? box.matches(':disabled') : false, clickable, }; }",
      )
    )
      return "probe";
    if (code.includes("return { landed:")) return "land";
    if (code.includes("this.select && this.select(); this.value = '';"))
      return "clear";
  }
  if (
    code.startsWith("function(mode) { const isTextControl =") &&
    code.endsWith("return { ok: true }; }")
  )
    return "precheck";
  if (
    code.startsWith(
      "function() { return Boolean(this && this.nodeType === 1",
    ) &&
    code.endsWith("(this.type === 'checkbox' || this.type === 'radio')); }")
  )
    return "toggle";
  if (
    code.startsWith("async function() { const domToString =") &&
    code.endsWith(
      "return { connected: true, x: point.x, y: point.y, reason: notActionable(this, point.inView) }; }",
    )
  )
    return "point";
}

// A label argument is one JSON string. Only look up a unique, already
// disclosed accessible name. Never use a selector supplied by the page.
export function findLabel(expression, nodes) {
  if (
    typeof expression !== "string" ||
    !(
      (expression.startsWith("((root) => {") &&
        expression.endsWith("})(document)")) ||
      (expression.startsWith("(() => {") &&
        expression.includes("data-agent-browser-located"))
    ) ||
    !expression.includes("'aria-labelledby'")
  )
    return;
  const match =
    /const matches = \(s\) => !!s && s\.includes\(("(?:[^"\\]|\\.)*")\);/.exec(
      expression,
    );
  const exact =
    /const matches = \(s\) => !!s && s\.trim\(\) === ("(?:[^"\\]|\\.)*");/.exec(
      expression,
    );
  if (!match && !exact) return;
  const label = JSON.parse((match ?? exact)[1]);
  if (!label) return;
  let id;
  for (const [node, name] of nodes) {
    if (exact ? name?.trim() !== label : !name?.includes(label)) continue;
    if (id !== undefined) throw new Error("Ambiguous label");
    id = node;
  }
  return id;
}

// Each of these functions is serialized and runs independently in the tab.
export function controlValue() {
  const activity = globalThis.okouActivity;
  if (
    !activity ||
    !this.isConnected ||
    !this.matches("input,textarea,select") ||
    ![
      "text",
      "search",
      "email",
      "url",
      "tel",
      "number",
      "textarea",
      "select-one",
      "select-multiple",
    ].includes(this.type) ||
    this.matches(":disabled,[readonly],:autofill") ||
    /(?:^|\s)(?:one-time-code|current-password|new-password|username|cc-\S+|webauthn)(?:$|\s)/i.test(
      this.getAttribute("autocomplete") ?? "",
    ) ||
    getComputedStyle(this).webkitTextSecurity !== "none" ||
    !this.checkVisibility({
      visibilityProperty: true,
      opacityProperty: true,
    }) ||
    activity.editing(this, true)
  )
    throw new Error("Field unavailable");
  return this.value;
}

export function probe() {
  const form = this.matches("input,textarea,select");
  const custom = !form && this.matches("[role=switch i],[role=checkbox i]");
  if (!this.isConnected || (!form && !custom))
    throw new Error("Expected a form control");
  const native = this.matches("input[type=checkbox],input[type=radio]");
  const aria = custom ? this.getAttribute("aria-checked") : null;
  // An absent or mixed ARIA state cannot safely be treated as unchecked.
  let checked = null;
  if (native) checked = this.checked;
  else if (aria === "true" || aria === "false") checked = aria === "true";
  return {
    tag: this.localName,
    type: form ? this.type : "",
    maxLength: -1,
    disabled: this.matches(":disabled,[aria-disabled=true i]"),
    checkable: checked !== null,
    checked,
    radio: native && this.type === "radio",
    native,
    clickable: checked !== null && !!this.getClientRects().length,
  };
}

export function point() {
  if (!this.isConnected) return { connected: false };
  this.scrollIntoView({
    behavior: "instant",
    block: "nearest",
    inline: "nearest",
  });
  const rect = this.getBoundingClientRect();
  const style = getComputedStyle(this);
  const unavailable =
    this.matches(":disabled,[aria-disabled=true]") ||
    !rect.width ||
    !rect.height ||
    style.visibility !== "visible" ||
    Number(style.opacity) === 0;
  return {
    connected: true,
    x: rect.x + rect.width / 2,
    y: rect.y + rect.height / 2,
    reason: unavailable ? "not actionable" : null,
  };
}

export function choose(isolated, values, by) {
  const activity = isolated ? globalThis.okouActivity : undefined;
  if (
    !this.isConnected ||
    !this.matches("select:enabled") ||
    (activity?.editing(this, true) ??
      this.matches(":focus,:user-valid,:user-invalid")) ||
    (!this.multiple && values.length !== 1)
  )
    throw new Error("Selection unavailable");
  const options = Array.from(this.options);
  const wanted = new Set();
  for (const value of values) {
    const matches = options.filter(
      (o) =>
        (by !== "label" && o.value === value) ||
        (by !== "value" && o.label.trim() === value),
    );
    if (matches.length !== 1 || matches[0].matches(":disabled"))
      throw new Error("Expected one enabled option");
    wanted.add(matches[0]);
  }
  const accepted = () =>
    this.isConnected &&
    this.selectedOptions.length === wanted.size &&
    Array.from(this.selectedOptions).every((o) => wanted.has(o));
  if (!accepted()) {
    for (const option of options) option.selected = wanted.has(option);
    activity?.written.add(this);
    this.dispatchEvent(new Event("input", { bubbles: true }));
    if (accepted()) this.dispatchEvent(new Event("change", { bubbles: true }));
    if (!accepted()) throw new Error("Selection changed");
  }
  return { matched: wanted.size };
}
