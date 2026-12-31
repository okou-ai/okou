// Run with Node 24+ and Chrome for Testing (set CHROME_BIN outside macOS).
// Keep the extension and browser real. Substitute only the Desktop native port
// in a temporary extension copy and serve synthetic documents on loopback.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { clearField, clickNode } from "./driver-commands.mjs";
import { prepareProfile } from "./profile.mjs";

const documents = {
  "/writer": "<textarea autofocus>unfinished draft</textarea>",
  "/create": `
    <form>
      <label>Name<input autofocus name="title"></label>
      <label>Description<textarea name="description"></textarea></label>
      <button type="button" role="switch" aria-checked="false">Visible</button>
      <button>Create</button>
    </form>
    <script>
      const form = document.forms[0];
      const toggle = form.querySelector("[role=switch]");
      form.elements.title.focus();
      form.oninput = e => {
        document.title += e.isTrusted && !document.hidden && e.target.matches(":focus") && document.hasFocus()
          ? "input-" + e.target.name + "|" : "wrong input|";
      };
      form.onchange = e => document.title += e.isTrusted ? "change|" : "wrong change|";
      form.onpointerdown = e => document.title += e.isTrusted ? "down|" : "wrong press|";
      form.onclick = e => document.title += e.isTrusted ? e.target.textContent + "|" : "wrong click|";
      toggle.onclick = () => toggle.ariaChecked = String(toggle.ariaChecked !== "true");
      form.onsubmit = e => {
        e.preventDefault();
        document.title += [form.elements.title.value, form.elements.description.value, toggle.ariaChecked].join("|");
      };
    </script>`,
  "/compose": `
    <title>Draft</title>
    <label>Title<input form="post"></label>
    <form id="post">
      <input type="image" alt="Preview" width="80" height="24">
      <button>Publish</button>
    </form>
    <form><input type="search"><button>Send</button></form>
    <output></output>
    <script>
      const trace = document.querySelector("output");
      trace.textContent = Array.from(document.querySelectorAll(":default"), el => el.type).join(",");
      for (const name of ["focus", "blur", "keydown", "keypress", "beforeinput", "click", "submit", "keyup"])
        window.addEventListener(name, e => {
          trace.textContent += " " + name + "/" + (e.target.type || e.target.nodeName);
        }, true);
      const title = document.querySelector("input");
      const other = document.querySelector("input[type=search]");
      title.onkeydown = e => {
        if (!e.isTrusted || e.keyCode !== 13 || document.activeElement !== title)
          document.title += " wrong key";
        if (title.value === "redirect") other.focus();
        if (title.value === "replace") document.querySelector("input[type=image]").remove();
      };
      title.onbeforeinput = e => {
        if (e.inputType === "insertLineBreak" && title.value === "cancel") {
          e.preventDefault();
          document.title += " cancelled";
        }
      };
      window.addEventListener("keypress", e => {
        if (e.target === other) document.title += " sent";
      }, true);
      document.onsubmit = e => {
        e.preventDefault();
        document.title += " " + (e.submitter?.alt || "wrong") + "-" + title.value;
      };
    </script>`,
  "/amount": `
    <form><label>Amount<input type="number" name="amount" step="any" value="7"></label><button>Save</button></form>
    <script>
      document.oninput = (event) => {
        if (event.target.value === "999") event.target.value = "42";
      };
      document.onsubmit = (event) => {
        event.preventDefault();
        document.title += new FormData(event.target).get("amount") + "|";
      };
    </script>`,
  "/billing": `
    <form>
      <label>Bill<input name="bill" value="14" maxlength="5"></label>
      <input type="checkbox" name="receipt" aria-label="Receipt">
      <button>Save</button>
    </form>
    <script>
      let price = "14", presses = 0, submissions = 0;
      document.querySelector("button").onpointerdown = (e) => {
        if (e.isTrusted && document.hidden) presses++;
      };
      const { bill } = document.forms[0].elements;
      bill.oninput = () => {
        if (bill.value === "1234") bill.value = "12";
      };
      bill.onchange = () => {
        if (bill.value === "4321") bill.value = "43";
        price = bill.value;
      };
      document.onsubmit = (event) => {
        event.preventDefault();
        submissions++;
        document.title = [price, bill.value, event.target.elements.receipt.checked].join("|");
        if (presses !== 1 || submissions !== 1) document.title = "unexpected activation";
      };
    </script>`,
  "/search": `
    <form><label>Order<input name="q" value="10" required></label><button>Search</button></form>
    <output></output>
    <script>
      const order = document.forms[0].elements.q;
      let changed, committed;
      order.onchange = () => changed = order.value;
      order.onblur = () => committed = changed;
      document.onsubmit = (event) => {
        event.preventDefault();
        document.title += event.target.elements.q.value + "|";
        document.querySelector("output").textContent += committed + "|";
      };
    </script>`,
  "/choices": `
    <input id="choice" role="combobox" value="Default">
    <button>Expand</button>
    <div role="listbox"><div role="option" hidden>Other</div></div>
    <input aria-label="Date" onclick="document.title += 'date|'">
    <script>
      const field = document.querySelector("#choice");
      const option = document.querySelector("[role=option]");
      field.onclick = () => field.select();
      document.querySelector("button").onclick = e => {
        e.stopPropagation();
        field.select();
        option.hidden = false;
      };
      option.onmousedown = e => {
        e.preventDefault();
        document.title += "press|";
      };
      option.onclick = () => {
        if (document.activeElement === field && field.selectionStart === 0 &&
            field.selectionEnd === field.value.length) document.title += "option|";
        field.value = option.textContent;
        field.blur();
      };
    </script>`,
  "/settings": `
    <input type="search" autofocus>
    <button><span>Billing</span></button>
    <script>
      const search = document.querySelector("input");
      document.onpointerdown = e => {
        document.title += e.isTrusted && document.hidden && document.activeElement === search
          ? "press|" : "unexpected press|";
      };
      document.querySelector("button").onclick = e => {
        document.title += e.isTrusted ? "billing" : "unexpected click";
        search.focus();
      };
      document.onkeydown = () => document.title += "key";
    </script>`,
  "/source": `
    <base target="_blank">
    <style>body{margin:0}a{display:block;height:40px}</style>
    <a href="/result?private=1" target="_blank"><span>Result</span></a>
    <a href="/result?private=1" target="">Inherited</a>
    <a href="/result" class="download" download>File</a>
    <a href="/result" class="named" target="report">Named</a>
    <a href="/result" class="opener" rel="opener">Opener</a>
    <button onclick="window.open('/unexpected')">Popup</button>
    <form method="post" target="_self"><button formtarget="_blank">Submit</button></form>
    <div id="uploads">
      <label>Supplier A<input type="file" name="attachment"></label>
      <label>Supplier B<input type="file" name="attachment"></label>
    </div>
    <script>document.onclick = () => document.title = "clicked";</script>`,
  "/result?private=1":
    "<button onclick=\"document.body.textContent='Continued'\">Continue</button>",
};

// This runs in the extension service worker before the production entry point.
function connectHost(base, clearField, clickNode) {
  const replies = new Map();
  const run = crypto.randomUUID();
  const group = crypto.randomUUID();
  let receive;
  chrome.runtime.connectNative = () => ({
    onDisconnect: { addListener() {} },
    onMessage: {
      addListener(listener) {
        receive = listener;
      },
    },
    postMessage(message) {
      if (message.id) replies.get(message.id)(message.body);
      if (message.profileId) {
        exercise(message).catch((error) =>
          fetch(base + "/fail", { method: "POST", body: error.stack }),
        );
      }
    },
  });
  async function request(kind, binding, params = {}) {
    const id = crypto.randomUUID();
    const response = new Promise((resolve) => replies.set(id, resolve));
    receive({ id, kind, binding, run, group, ...params });
    const body = await response;
    replies.delete(id);
    if (body?.error) throw Error(kind + " " + body.error);
    return body;
  }
  async function action(op, args = {}) {
    const id = crypto.randomUUID();
    let response = await request("action", id, { op, args });
    while (response.next === "wait") response = await request("continue", id);
    return response.result;
  }
  async function resolveNode(cdp, role, name) {
    const { nodes } = await cdp("Accessibility.getFullAXTree");
    const input = nodes.find(
      (n) => n.role?.value === role && (!name || n.name?.value === name),
    );
    const { object } = await cdp("DOM.resolveNode", {
      backendNodeId: input.backendDOMNodeId,
    });
    return object;
  }
  async function focusField(cdp, role, name) {
    const { objectId } = await resolveNode(cdp, role, name);
    await cdp("Runtime.callFunctionOn", {
      objectId,
      functionDeclaration: "function() { this.focus(); }",
    });
    return objectId;
  }
  async function replaceField(cdp, role, text, name) {
    const objectId = await focusField(cdp, role, name);
    await cdp("Runtime.callFunctionOn", {
      objectId,
      functionDeclaration: clearField,
    });
    await cdp("Input.insertText", { text });
  }
  async function rejected(operation, expected) {
    try {
      await operation();
    } catch (error) {
      if (error.message.includes(expected)) return;
      throw error;
    }
    throw Error("Expected " + expected);
  }
  async function click(cdp, role, point) {
    const { objectId } = await resolveNode(cdp, role);
    await clickNode(cdp, objectId, point);
  }
  async function createForm(editorId) {
    const url = base + "/create";
    let page;
    if (editorId) {
      page = await chrome.tabs.create({ url, active: true });
      while ((await chrome.tabs.get(page.id)).status !== "complete")
        await new Promise((resolve) => setTimeout(resolve, 30));
    }
    const tab =
      editorId &&
      (await request("tabs")).tabs.find(
        (item) => item.active && item.origin === base,
      ).id;
    const { binding, cdp } = await backgroundPage(tab);
    if (editorId) await chrome.tabs.update(editorId, { active: true });
    else {
      await cdp("Page.navigate", { url });
      [page] = await chrome.tabs.query({ url });
    }
    return async (editor) => {
      const [{ result }] = await chrome.scripting.executeScript({
        target: { tabId: page.id },
        func: () => document.hidden && document.activeElement.name === "title",
      });
      if (!result) throw Error("Expected a hidden autofocused form");
      await replaceField(cdp, "textbox", "Test", "Name");
      await replaceField(cdp, "textbox", "Notes", "Description");
      await click(cdp, "switch");
      await click(cdp, "button");
      const trace = await waitForTabTitle(page.id);
      if (
        trace !==
        "input-title|change|input-description|change|down|Visible|down|Create|Test|Notes|true"
      )
        throw Error("Unexpected background form events: " + trace);
      if (
        !(await verifyEditor(editor)) ||
        !(await chrome.tabs.get(editor)).active
      )
        throw Error("Form interrupted the foreground editor");
      await request("release", binding);
      // Chrome can keep hasFocus() true after a debugger mouse press even
      // without emulation. Check visibility and the browser's active tab.
      const [released] = await chrome.scripting.executeScript({
        target: { tabId: page.id },
        func: () => document.hidden,
      });
      if (
        !released.result ||
        (await chrome.tabs.get(page.id)).active ||
        !(await verifyEditor(editor))
      )
        throw Error("Releasing the form did not restore background visibility");
      await chrome.tabs.remove(page.id);
    };
  }
  async function protectAfterActivation(editorId) {
    const { binding, cdp } = await backgroundPage();
    await cdp("Page.navigate", { url: base + "/settings" });
    const [page] = await chrome.tabs.query({ url: base + "/settings" });
    await focusField(cdp, "searchbox");
    await cdp("Input.insertText", { text: "a" });
    // The tab can briefly become active while the renderer still reports
    // emulated focus. Interrupt the press before it reaches the page.
    const interrupt = async (method, params) => {
      const result = await cdp(method, params);
      if (params?.type === "mousePressed") {
        await chrome.tabs.update(page.id, { active: true });
        await chrome.tabs.update(editorId, { active: true });
      }
      return result;
    };
    await rejected(() => click(interrupt, "button"), "CLICK_BLOCKED");
    await rejected(
      () => replaceField(cdp, "searchbox", "b"),
      "Action unavailable",
    );
    const [{ result }] = await chrome.scripting.executeScript({
      target: { tabId: page.id },
      func: () =>
        document.hidden &&
        !document.title &&
        document.activeElement.value === "a",
    });
    if (!result)
      throw Error(
        "An interrupted form received input or retained emulated focus",
      );
    // A fresh document must not reset the binding's takeover protection.
    await cdp("Page.navigate", { url: base + "/settings" });
    await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
    const [state] = await chrome.scripting.executeScript({
      target: { tabId: page.id },
      func: () => [document.title, document.activeElement.type],
    });
    if (state.result[0] || state.result[1] !== "search")
      throw Error("Click disturbed a previously active tab");
    await request("release", binding);
    await chrome.tabs.remove(page.id);
  }
  async function waitForTabTitle(tabId) {
    // Document title updates cross Chromium's renderer->browser IPC asynchronously,
    // so chrome.tabs.get(tabId).title can lag behind a synchronous click handler.
    const [{ result: expected }] = await chrome.scripting.executeScript({
      target: { tabId },
      func: () => document.title,
    });
    if ((await chrome.tabs.get(tabId)).title === expected) return expected;
    return await new Promise((resolve, reject) => {
      let settled = false;
      const done = (fn, value) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        chrome.tabs.onUpdated.removeListener(onUpdated);
        fn(value);
      };
      const timer = setTimeout(
        () => done(reject, Error("Timed out syncing tab title: " + expected)),
        3000,
      );
      function onUpdated(id, change) {
        if (id === tabId && change.title === expected) done(resolve, expected);
      }
      chrome.tabs.onUpdated.addListener(onUpdated);
      chrome.tabs.get(tabId).then(
        (tab) => {
          if (tab.title === expected) done(resolve, expected);
        },
        (error) => done(reject, error),
      );
    });
  }
  async function choices(cdp) {
    const url = base + "/choices";
    await cdp("Page.navigate", { url });
    const [page] = await chrome.tabs.query({ url });
    const target = { tabId: page.id };
    const inspect = async (func) => {
      const [state] = await chrome.scripting.executeScript({ target, func });
      return state.result;
    };
    const title = () => inspect(() => document.title);
    // The field selects its default without opening the list. The button
    // can also open it directly and move focus to the very same input.
    await click(cdp, "combobox");
    await click(cdp, "button");
    await click(cdp, "option");
    await click(cdp, "textbox");
    if ((await title()) !== "press|option|date|")
      throw Error("Could not select a choice and continue to the date");

    await cdp("Page.navigate", { url });
    await click(cdp, "button");
    await rejected(() => focusField(cdp, "combobox"), "Action unavailable");
    await click(cdp, "textbox");
    if ((await title()) !== "date|")
      throw Error("Could not leave the default after opening the list");

    // A real edit invalidates the click even when the default is restored.
    await cdp("Page.navigate", { url });
    await click(cdp, "button");
    await chrome.debugger.sendCommand(target, "Input.insertText", {
      text: "draft",
    });
    const draft = await inspect(() => {
      const field = document.activeElement;
      const value = field.value;
      field.value = field.defaultValue;
      return value;
    });
    if (draft !== "draft") throw Error("The edit missed the field");
    await rejected(() => click(cdp, "option"), "CLICK_BLOCKED");
    if (await title()) throw Error("A draft received a click");

    // A replacement with identical text has no claim to the original focus.
    await cdp("Page.navigate", { url });
    await click(cdp, "button");
    await inspect(() => {
      const field = document.activeElement;
      const copy = field.cloneNode();
      field.replaceWith(copy);
      copy.select();
    });
    await rejected(() => click(cdp, "option"), "CLICK_BLOCKED");
    if (await title()) throw Error("A replacement received a click");

    // The same selected default without a preceding click is still protected.
    await cdp("Page.navigate", { url });
    await inspect(() => document.querySelector("#choice").select());
    await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
    if (!(await inspect(() => document.querySelector("[role=option]").hidden)))
      throw Error("An existing selection was disturbed");
  }
  async function settings(cdp, editorId) {
    await cdp("Page.navigate", { url: base + "/settings" });
    const [page] = await chrome.tabs.query({ url: base + "/settings" });
    const target = { tabId: page.id };
    const title = async () => (await chrome.tabs.get(page.id)).title;
    await click(cdp, "button");
    const result = await waitForTabTitle(page.id);
    if (result !== "press|billing")
      throw Error("Unexpected background click: " + result);
    if (!(await verifyEditor(editorId)))
      throw Error("Background click interrupted the foreground editor");

    // The page moved focus back to search. The click cannot authorize a key
    // on either the old button or the newly focused field.
    await rejected(async () => {
      for (const type of ["keyDown", "keyUp"])
        await cdp("Input.dispatchKeyEvent", { type, key: "Escape" });
    }, "Action unavailable");
    await chrome.debugger.sendCommand(target, "Input.insertText", {
      text: "draft",
    });
    await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
    const [draft] = await chrome.scripting.executeScript({
      target,
      func: () => document.activeElement.value,
    });
    if (draft.result !== "draft" || (await title()) !== "press|billing")
      throw Error("A protected edit received input or lost focus");
    // A cleared edit is still an edit, even though the field is empty again.
    await chrome.scripting.executeScript({
      target,
      func: () => {
        document.activeElement.value = "";
      },
    });
    await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
    if ((await title()) !== "press|billing")
      throw Error("Clearing an edit allowed another press");

    // The same blank autofocus must not authorize leaving a sensitive field.
    await cdp("Page.navigate", { url: base + "/settings" });
    await chrome.scripting.executeScript({
      target,
      func: () => {
        const field = document.querySelector("input");
        field.autocomplete = "one-time-code";
        field.focus();
      },
    });
    await rejected(() => focusField(cdp, "searchbox"), "Action unavailable");
    await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
    const [protectedField] = await chrome.scripting.executeScript({
      target,
      func: () =>
        !document.title &&
        document.activeElement.autocomplete === "one-time-code",
    });
    if (!protectedField.result)
      throw Error("A sensitive field lost focus or allowed another press");
  }
  async function billing(cdp) {
    await cdp("Page.navigate", { url: base + "/billing" });
    const [page] = await chrome.tabs.query({ url: base + "/billing" });
    const fill = (value) => replaceField(cdp, "textbox", value);
    const checked = async () => {
      const { objectId } = await resolveNode(cdp, "checkbox");
      const { result } = await cdp("Runtime.callFunctionOn", {
        objectId,
        functionDeclaration: `function() {
          var el = this;
          if (el.type === 'checkbox') return el.checked;
          var input = el.querySelector('input[type=checkbox]');
          if (input) return input.checked;
          return false;
        }`,
      });
      return result.value;
    };
    await fill("100");
    await rejected(() => fill("123456"), "Action unavailable");
    await rejected(
      () => replaceField(cdp, "checkbox", "false"),
      "Action unavailable",
    );
    if (await checked()) throw Error("Unexpected receipt selection");
    await click(cdp, "checkbox");
    if (!(await checked())) throw Error("Missing receipt selection");
    await click(cdp, "button");
    await waitForTabTitle(page.id);
    const { result } = await cdp("Runtime.evaluate", {
      expression: "document.title",
    });
    if (result.value !== "100|100|true")
      throw Error("Stale bill submitted: " + result.value);
    // Both handlers must actually run. A rejected edit invalidates the
    // field, so exercise each mutation on a fresh copy of the form.
    for (const [input, changed] of [
      ["1234", "12"],
      ["4321", "43"],
    ]) {
      await cdp("Page.navigate", { url: base + "/billing" });
      await rejected(() => fill(input), "Action unavailable");
      await rejected(() => click(cdp, "button"), "CLICK_BLOCKED");
      const [state] = await chrome.scripting.executeScript({
        target: { tabId: page.id },
        func: () => [document.forms[0].elements.bill.value, document.title],
      });
      if (state.result[0] !== changed || state.result[1])
        throw Error("A page-modified value was not protected");
    }
  }
  async function numbers(cdp) {
    await cdp("Page.navigate", { url: base + "/amount" });
    const tab = (await request("tabs")).tabs.find((t) => t.busy).id;
    const submit = () => action("element.click", { tab, selector: "button" });
    const fill = (value) =>
      action("element.fill", { tab, selector: "input", value });
    const replace = (text) => replaceField(cdp, "spinbutton", text);
    await replace("-12.34");
    // Even the first digit of a multi-character append must leave no prefix.
    await focusField(cdp, "spinbutton");
    await rejected(
      () => cdp("Input.insertText", { text: "1" }),
      "NUMBER_REQUIRES_FILL",
    );
    await rejected(() => replace("12."), "INVALID_NUMBER");
    await rejected(() => fill("-"), "Invalid number");
    await submit();
    await fill("1e3");
    await submit();
    if ((await action("page.read", { tab })).title !== "-12.34|1e3|")
      throw Error("Unexpected amount submitted");
    await rejected(() => replace("999"), "NUMBER_CHANGED");
    await rejected(() => fill("999"), "Number changed");
  }
  async function pressEnter(cdp) {
    for (const type of ["keyDown", "keyUp"])
      await cdp("Input.dispatchKeyEvent", { type, key: "Enter" });
  }
  async function formEnter(cdp) {
    const compose = () => cdp("Page.navigate", { url: base + "/compose" });
    await compose();
    const tab = (await request("tabs")).tabs.find((t) => t.busy).id;
    const enter = async (value) => {
      await replaceField(cdp, "textbox", value);
      await pressEnter(cdp);
    };
    try {
      await enter("first");
      await enter("cancel");
      await enter("second");
      if (
        (await action("page.read", { tab })).title !==
        "Draft Preview-first cancelled Preview-second"
      )
        throw Error("Chrome did not handle repeated Enter on the preview form");
    } catch (error) {
      const { title, text } = await action("page.read", { tab });
      throw Error([error.message, navigator.userAgent, title, text].join("\n"));
    }

    for (const change of ["redirect", "replace"]) {
      await compose();
      await rejected(() => enter(change), "ENTER_UNCONFIRMED");
      const current = (await request("tabs")).tabs.find((t) => t.busy).id;
      if ((await action("page.read", { tab: current })).title !== "Draft")
        throw Error("A changed target received the submission");
    }
  }
  async function search(cdp) {
    await cdp("Page.navigate", { url: base + "/search" });
    const tab = (await request("tabs")).tabs.find((t) => t.busy).id;
    const submit = () => action("element.click", { tab, selector: "button" });
    const fill = (value) =>
      action("element.fill", { tab, selector: "input", value });
    const focus = () => focusField(cdp, "textbox");
    // agent-browser type appends one character at a time. Submit without
    // navigating, then reuse this exact field through both entry points.
    await focus();
    for (const text of "01") await cdp("Input.insertText", { text });
    await submit();
    await fill("2002");
    await submit();
    await focus();
    await cdp("Input.insertText", { text: "3" });
    await submit();
    const result = await action("page.read", { tab });
    if (result.title !== "1001|2002|20023|")
      throw Error("Repeated form edits lost input");
    if (!result.text.includes("1001|2002|20023|"))
      throw Error("Search submitted an unfinished edit");

    // A real browser edit must take precedence even after the field blurs.
    const [source] = await chrome.tabs.query({ url: base + "/search" });
    const target = { tabId: source.id };
    await chrome.scripting.executeScript({
      target,
      func: () => document.querySelector("input").select(),
    });
    await chrome.debugger.sendCommand(target, "Input.insertText", {
      text: "draft",
    });
    await chrome.scripting.executeScript({
      target,
      func: () => document.activeElement.blur(),
    });
    if ((await fill("4004")).skipped !== "user-edit")
      throw Error("User edit was not protected");
    await submit();
    if (!(await action("page.read", { tab })).title.endsWith("|draft|"))
      throw Error("User draft changed");
  }
  async function organizeTabs() {
    const work = await chrome.windows.create({
      url: [base + "/first", base + "/second"],
      focused: true,
    });
    const ids = work.tabs.map((tab) => tab.id);
    for (const id of ids) {
      while ((await chrome.tabs.get(id)).status !== "complete")
        await new Promise((resolve) => setTimeout(resolve, 30));
    }
    const { items } = await action("tabs.query", { query: base });
    if (
      items.length !== 2 ||
      (await chrome.windows.getLastFocused()).id !== work.id
    )
      throw Error("Expected both work tabs in the focused window");
    const args = { tabs: items.map((tab) => tab.id), title: "Research" };
    const { preview } = await action("changes.preview", {
      op: "tabs.group",
      args,
    });
    const other = await chrome.windows.create({
      url: "about:blank",
      focused: true,
    });
    if ((await chrome.windows.getLastFocused()).id !== other.id)
      throw Error("Expected focus to switch after the preview");
    await action("changes.apply", { preview });
    const grouped = await Promise.all(ids.map((id) => chrome.tabs.get(id)));
    if (
      grouped[0].groupId < 0 ||
      grouped.some(
        (tab) => tab.windowId !== work.id || tab.groupId !== grouped[0].groupId,
      )
    )
      throw Error("Grouping moved tabs out of their work window");

    await chrome.tabs.ungroup(ids);
    await chrome.tabs.update(ids[0], { pinned: true });
    const listed = await action("tabs.query", { query: base });
    if (listed.items.filter((tab) => tab.pinned).length !== 1)
      throw Error("Expected one pinned work tab in the listing");
    await rejected(() => action("tabs.group", args), "pinned");
    const [first, second] = await Promise.all(
      ids.map((id) => chrome.tabs.get(id)),
    );
    if (!first.pinned || first.groupId !== -1 || second.groupId !== -1)
      throw Error("Grouping changed a batch containing a pinned tab");
    await chrome.windows.remove(work.id);
    await chrome.windows.remove(other.id);
  }
  async function backgroundPage(tab) {
    const binding = crypto.randomUUID();
    await request(
      "bind",
      binding,
      tab ? { tab } : { newTab: true, title: "Research" },
    );
    const cdp = async (method, params = {}) =>
      (await request("cdp", binding, { method, params })).result;
    await cdp("Runtime.enable");
    return { binding, cdp };
  }
  async function takeover(editorId) {
    const { binding, cdp } = await backgroundPage();
    await cdp("Page.navigate", { url: base + "/compose" });
    await replaceField(cdp, "textbox", "initial");
    await pressEnter(cdp);
    const [compose] = await chrome.tabs.query({ url: base + "/compose" });
    if (compose.active || !(await chrome.tabs.get(editorId)).active)
      throw Error("Form Enter activated its tab");
    // User takeover is permanent for this binding, including after a new
    // navigation and even after the tab is back in the background.
    await chrome.tabs.update(compose.id, { active: true });
    await chrome.tabs.update(editorId, { active: true });
    await cdp("Page.navigate", { url: base + "/compose" });
    await replaceField(cdp, "textbox", "review");
    await rejected(() => pressEnter(cdp), "FORM_ENTER_UNSUPPORTED");
    if ((await chrome.tabs.get(compose.id)).title !== "Draft")
      throw Error("A previously active tab submitted a form");
    await request("release", binding);
  }
  async function exercise(hello) {
    const { before } = await chrome.storage.local.get("before");
    if (before) {
      if (hello.version !== "0.2.10" || hello.profileId !== before.profileId)
        throw Error("Reload did not reconnect the updated profile");
      const [active] = await chrome.tabs.query({
        active: true,
        currentWindow: true,
      });
      if (active.id !== before.editor || !(await verifyEditor(active.id)))
        throw Error("Reload interrupted the editor");
      // Deliberately switching tabs ends the uninterrupted editing test.
      await takeover(active.id);
      return fetch(base + "/pass", { method: "POST" });
    }
    await organizeTabs();
    const editor = await chrome.tabs.create({
      active: true,
      url: base + "/writer",
    });
    while ((await chrome.tabs.get(editor.id)).status !== "complete")
      await new Promise((resolve) => setTimeout(resolve, 30));
    const { cdp } = await backgroundPage();
    await choices(cdp);
    await billing(cdp);
    await numbers(cdp);
    await protectAfterActivation(editor.id);
    await search(cdp);
    const existingForm = await createForm(editor.id);
    await chrome.scripting.executeScript({
      target: { tabId: editor.id },
      func: () => {
        const field = document.querySelector("textarea");
        field.focus();
        field.value += "!";
        field.setSelectionRange(4, 4);
        window.addEventListener("blur", () => (document.title = "lost"), true);
        document.addEventListener(
          "visibilitychange",
          () => (document.title = "lost"),
        );
      },
    });
    if (!(await verifyEditor(editor.id)))
      throw Error("Editor did not acquire focus");
    await existingForm(editor.id);
    const newForm = await createForm();
    await newForm(editor.id);
    await formEnter(cdp);
    if (
      !(await verifyEditor(editor.id)) ||
      !(await chrome.tabs.get(editor.id)).active
    )
      throw Error("Form Enter interrupted the foreground editor");
    await cdp("Page.navigate", { url: base + "/source" });
    const tab = (await request("tabs")).tabs.find((t) => t.busy).id;
    const source = (await chrome.tabs.query({ url: base + "/source" }))[0];
    // Keep the panel closed throughout. A moved or relabeled field must
    // reject the in-flight upload even when name, id and accept still match.
    async function attach(change) {
      const { items } = await action("uploads.choose", { tab });
      const id = crypto.randomUUID();
      const start = await request("action", id, {
        op: "uploads.attach",
        args: { field: items[0].field, file: { name: "note.txt", size: 4 } },
      });
      if (start.next !== "write" || start.offset !== 0)
        throw Error("Expected an immediate upload");
      if (change)
        await chrome.scripting.executeScript({
          target: { tabId: source.id },
          func: change,
        });
      try {
        let reply = await request("continue", id, {
          offset: 0,
          chunk: btoa("note"),
        });
        while (reply.next === "wait") reply = await request("continue", id);
        if (!reply.result.attached || change)
          throw Error("Unexpected attachment");
      } catch (error) {
        if (!change || !error.message.includes("Target unavailable"))
          throw error;
      }
    }
    await attach(() => {
      const list = document.querySelector("#uploads");
      list.append(list.firstElementChild);
    });
    await attach(() => {
      document.querySelector("#uploads label").firstChild.data = "Supplier C";
    });
    await attach();
    const [files] = await chrome.scripting.executeScript({
      target: { tabId: source.id },
      func: () =>
        Array.from(
          document.querySelectorAll("input"),
          (input) => input.files[0]?.name ?? "",
        ),
    });
    if (files.result.join(",") !== "note.txt,")
      throw Error("Wrong upload field");
    const activations = [];
    chrome.tabs.onActivated.addListener((e) => activations.push(e.tabId));
    const created = [];
    chrome.tabs.onCreated.addListener((t) => created.push(t.id));
    for (const selector of [
      "button",
      "form button",
      ".download",
      ".named",
      ".opener",
    ]) {
      const r = await action("element.click", { tab, selector, index: 0 });
      if (r.skipped !== "unsafe-navigation")
        throw Error("Expected a blocked navigation for " + selector);
    }
    for (let i = 0; i < 100; i++) {
      let result;
      if (i % 4 === 0) {
        await click(cdp, "link", { x: 10, y: 10 });
        result = (await action("task.status")).opened.find(
          (o) => o.source === tab,
        );
      } else if (i % 4 === 1)
        result = await action("element.openBackground", {
          tab,
          selector: "span",
        });
      else if (i % 4 === 2)
        result = await action("element.click", {
          tab,
          role: "link",
          text: "Inherited",
        });
      else result = await action("input.click", { tab, x: 10, y: 10 });
      if (
        !result?.tab ||
        JSON.stringify(result).includes("private") ||
        created.length !== 1
      )
        throw Error("Expected one result with a private tab handle at " + i);
      const child = await chrome.tabs.get(created.pop());
      if (
        child.active ||
        child.windowId !== source.windowId ||
        child.groupId < 0 ||
        child.groupId !== source.groupId
      )
        throw Error("Expected an inactive result in the source task group");
      const follow = crypto.randomUUID();
      await request("bind", follow, { tab: result.tab });
      await action("element.click", { tab: result.tab, selector: "button" });
      if ((await action("page.read", { tab: result.tab })).text !== "Continued")
        throw Error("Could not continue on the result");
      await request("release", follow);
      await chrome.tabs.remove(child.id);
      if (
        !(await verifyEditor(editor.id)) ||
        activations.length ||
        (await chrome.tabs.get(source.id)).title === "clicked"
      )
        throw Error("Focus changed or source received a click at " + i);
    }
    await settings(cdp, editor.id);
    await action("task.finish");
    await chrome.storage.local.set({
      before: { editor: editor.id, profileId: hello.profileId },
    });
    await fetch(base + "/upgrade", { method: "POST" });
    // Let the installed worker handle a real alarm and reload itself.
    await chrome.alarms.create("cleanup", { when: Date.now() });
  }
  async function verifyEditor(tabId) {
    const [check] = await chrome.scripting.executeScript({
      target: { tabId },
      func: () => {
        const field = document.querySelector("textarea");
        return (
          !document.title &&
          !document.hidden &&
          document.hasFocus() &&
          document.activeElement === field &&
          field.selectionStart === 4 &&
          field.selectionEnd === 4 &&
          field.value === "unfinished draft!"
        );
      },
    });
    return check.result;
  }
}

test(
  "keep groups in their window, verify form submissions, protect user edits and keep focus across 100 background links",
  { timeout: 90000 },
  async (t) => {
    const root = await mkdtemp(join(tmpdir(), "okou-focus-"));
    let browser;
    let exited;
    t.after(async () => {
      if (browser?.pid && browser.exitCode === null) {
        browser.kill();
        await exited;
      }
      await rm(root, { recursive: true, force: true });
    });
    const outcome = Promise.withResolvers();
    const server = createServer(async (request, response) => {
      if (request.method === "POST" && request.url === "/upgrade") {
        t.diagnostic("Task finished. Staging an unpacked extension update.");
        await writeFile(
          join(dir, "manifest.json"),
          JSON.stringify({ ...manifest, version: "0.2.10" }),
        );
        response.end();
        return;
      }
      if (
        request.method === "POST" &&
        ["/pass", "/fail"].includes(request.url)
      ) {
        let message = "";
        for await (const part of request) message += part;
        outcome.resolve(
          request.url === "/pass" ? "" : message || "Browser test failed",
        );
        response.end();
        return;
      }
      response.writeHead(200, { "content-type": "text/html" });
      response.end(documents[request.url] ?? "");
    });
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    t.after(() => server.close());
    const base = "http://127.0.0.1:" + server.address().port;
    const dir = join(root, "extension");
    execFileSync("python3", ["scripts/build.py", "--unpacked", dir], {
      cwd: new URL("../", import.meta.url),
    });
    await writeFile(
      join(dir, "test-host.js"),
      `(${connectHost})(${JSON.stringify(base)}, ${JSON.stringify(clearField)}, ${clickNode});`,
    );
    await writeFile(
      join(dir, "entry.js"),
      'import "./test-host.js";import "./worker.js";',
    );
    const manifest = JSON.parse(await readFile(join(dir, "manifest.json")));
    manifest.background.service_worker = "entry.js";
    manifest.version = "0.2.9";
    await writeFile(join(dir, "manifest.json"), JSON.stringify(manifest));
    const bin =
      process.env.CHROME_BIN ??
      "/Applications/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing";
    const flags = [
      "--user-data-dir=" + join(root, "profile"),
      "--no-first-run",
      "--no-default-browser-check",
      "--disable-background-networking",
      "--no-proxy-server",
    ];
    await prepareProfile(bin, flags, t.signal);
    t.diagnostic("Developer mode enabled in a temporary Chrome profile.");
    browser = spawn(
      bin,
      [
        ...flags,
        "--disable-extensions-except=" + dir,
        "--load-extension=" + dir,
        "about:blank",
      ],
      { stdio: "ignore" },
    );
    exited = once(browser, "exit");
    assert.equal(
      await Promise.race([
        outcome.promise,
        exited.then(() => "Chrome quit before completing the test"),
      ]),
      "",
    );
  },
);
