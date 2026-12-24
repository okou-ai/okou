import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";

// Chrome protects this preference on macOS. Use the normal switch in a fresh
// test profile, then close the setup browser before loading the extension.
async function enableDeveloperMode() {
  const toolbar = document
    .querySelector("extensions-manager")
    .shadowRoot.querySelector("extensions-toolbar");
  const toggle = toolbar.shadowRoot.querySelector("#devMode");
  if (toggle.disabled) throw Error("Developer mode is unavailable");

  // The toggle fires "change" before the toolbar confirms the profile update.
  const { promise, resolve, reject } = Promise.withResolvers();
  const observer = new MutationObserver(() => {
    if (toolbar.inDevMode) resolve();
  });
  observer.observe(toolbar, { attributeFilter: ["in-dev-mode"] });
  const timeout = setTimeout(
    () => reject(Error("Timed out enabling Chrome developer mode")),
    5000,
  );
  try {
    if (!toggle.checked) toggle.click();
    if (!toolbar.inDevMode) await promise;
    return toggle.checked;
  } finally {
    clearTimeout(timeout);
    observer.disconnect();
  }
}

export async function prepareProfile(bin, flags, signal) {
  const browser = spawn(
    bin,
    [...flags, "--remote-debugging-pipe", "about:blank"],
    {
      stdio: ["ignore", "ignore", "ignore", "pipe", "pipe"],
      signal,
    },
  );
  const exited = once(browser, "exit");
  // Chrome's private test pipe carries NUL-delimited DevTools messages.
  const output = browser.stdio[4].setEncoding("utf8")[Symbol.asyncIterator]();
  let buffer = "";
  async function read() {
    while (!buffer.includes("\0")) {
      const { value, done } = await output.next();
      if (done) throw Error("Chrome closed the profile setup pipe");
      buffer += value;
    }
    const end = buffer.indexOf("\0");
    const message = JSON.parse(buffer.slice(0, end));
    buffer = buffer.slice(end + 1);
    return message;
  }
  let id = 0;
  async function send(method, params, sessionId) {
    browser.stdio[3].write(
      JSON.stringify({ id: ++id, method, params, sessionId }) + "\0",
    );
    for (;;) {
      const message = await read();
      if (message.id !== id) continue;
      if (message.error) throw Error(message.error.message);
      return message.result;
    }
  }
  try {
    const { targetId } = await send("Target.createTarget", {
      url: "about:blank",
    });
    const { sessionId } = await send("Target.attachToTarget", {
      targetId,
      flatten: true,
    });
    await send("Page.enable", {}, sessionId);
    await send("Page.navigate", { url: "chrome://extensions/" }, sessionId);
    while ((await read()).method !== "Page.loadEventFired") continue;
    const { result, exceptionDetails } = await send(
      "Runtime.evaluate",
      {
        expression: "(" + enableDeveloperMode.toString() + ")()",
        awaitPromise: true,
      },
      sessionId,
    );
    assert.equal(result.value, true, exceptionDetails?.exception?.description);
    await send("Browser.close");
    await exited;
  } finally {
    if (browser.exitCode === null) browser.kill();
  }
}
