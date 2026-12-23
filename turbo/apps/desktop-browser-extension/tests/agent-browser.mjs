// Exercise the stock executable against a real extension and Chrome. Only
// the Desktop native port is replaced, in a disposable unpacked build.
import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { promisify } from "node:util";
import { chromium } from "@playwright/test";
import { WebSocketServer } from "ws";
import {
  chromePageBinding,
  connectChromeDriver,
} from "../../cli/src/commands/browser/chrome-driver.ts";

const run = promisify(execFile);
// Use the actual release binary, even when the package manager blocks
// postinstall scripts. On Linux it must match the runner image byte for byte.
async function runnerBinary() {
  const target =
    process.platform +
    "-" +
    process.arch +
    (process.platform === "linux" ? "-gnu" : "");
  const binary =
    process.env.AGENT_BROWSER_BIN ??
    createRequire(import.meta.resolve("agent-browser/package.json")).resolve(
      "@agent-browser/cli-" + target + "/bin/agent-browser",
    );
  const template = await readFile(
    new URL(
      "../../../../crates/runner/scripts/build-template.sh",
      import.meta.url,
    ),
    "utf8",
  );
  if (process.platform === "linux") {
    const key = "AGENT_BROWSER_" + process.arch.toUpperCase() + "_SHA256";
    const digest = createHash("sha256")
      .update(await readFile(binary))
      .digest("hex");
    assert.ok(
      template.includes(key + '="' + digest + '"'),
      "runner binary checksum",
    );
  }
  const version = template.match(/^AGENT_BROWSER_VERSION="([0-9.]+)"$/m)?.[1];
  assert.ok(version);
  assert.equal(
    (await run(binary, ["--version"])).stdout.trim(),
    "agent-browser " + version,
  );
  return binary;
}

const form = `<!doctype html><title>Checkout</title>
<form>
  <label>Bill<input id="amount" value="14"></label>
  <select aria-label="Shipping" id="shipping">
    <option value="x">Express</option><option value="y">Pickup</option>
  </select>
  <input type="checkbox" aria-label="Receipt" id="receipt">
  <input type="checkbox" aria-label="Cancelled" id="cancelled">
  <button>Save</button>
</form>
<output id="result"></output>
<script>
  let price = "14", changes = 0, clicks = 0, attempts = 0, enters = 0, pointer = false;
  amount.onchange = () => { price = amount.value; changes++; };
  receipt.onclick = () => clicks++;
  cancelled.onclick = e => { e.preventDefault(); attempts++; };
  document.onkeydown = e => { if (e.key === "Enter") enters++; };
  document.onpointerdown = e => { pointer = e.isTrusted; };
  document.onsubmit = e => {
    e.preventDefault();
    document.title = "Saved " + price;
    result.textContent = [price, changes, shipping.value, receipt.checked, clicks, attempts, enters, pointer].join("|");
  };
</script>`;

function nativePort() {
  const run = crypto.randomUUID();
  const group = crypto.randomUUID();
  const pending = new Map();
  let receive;
  chrome.runtime.connectNative = () => ({
    onDisconnect: { addListener() {} },
    onMessage: {
      addListener(listener) {
        receive = listener;
      },
    },
    postMessage({ id, body, profileId }) {
      if (profileId) globalThis.ready = true;
      if (id) pending.get(id)(body);
    },
  });
  globalThis.exchange = async (message) => {
    const id = crypto.randomUUID();
    const reply = new Promise((resolve) => pending.set(id, resolve));
    receive({ ...message, run, group, id });
    const body = await reply;
    pending.delete(id);
    return body;
  };
}

function commands(binary, root, session) {
  return async (...args) => {
    const { stdout } = await run(binary, ["--session", session, ...args], {
      env: {
        PATH: process.env.PATH,
        HOME: root,
        AGENT_BROWSER_SOCKET_DIR: root,
        AGENT_BROWSER_IDLE_TIMEOUT_MS: "30000",
      },
      timeout: 15000,
    });
    return stdout.trim();
  };
}

function reference(snapshot, label) {
  const line = snapshot
    .split("\n")
    .find((line) => line.includes('"' + label + '"'));
  const number = line?.match(/ref=(e\d+)/)?.[1];
  assert.ok(number, label);
  return "@" + number;
}

// Compare the same checkout through the stock CLI without the extension.
// The browser starts in a separate temporary home with only a local fixture.
test(
  "stock agent-browser commits the checkout directly",
  { timeout: 60000 },
  async (t) => {
    const binary = await runnerBinary();
    const root = await mkdtemp(join(tmpdir(), "okou-direct-"));
    const cli = commands(binary, root, "direct");
    t.after(async () => {
      try {
        await cli("close");
      } finally {
        await rm(root, { force: true, recursive: true });
      }
    });
    await cli(
      "--executable-path",
      process.env.CHROME_BIN ?? chromium.executablePath(),
      "open",
      "data:text/html," + encodeURIComponent(form),
    );
    const snapshot = await cli("snapshot", "-i");
    const ref = (label) => reference(snapshot, label);
    await cli("find", "label", "Bill", "fill", "100");
    await cli("select", ref("Shipping"), "y");
    await cli("check", ref("Receipt"));
    await cli("click", ref("Save"));
    assert.equal(await cli("get", "title"), "Saved 100");
    assert.match(await cli("get", "text", "body"), /100\|1\|y\|true\|1/);
  },
);

test(
  "stock agent-browser preserves the foreground draft and verifies the bound form",
  { timeout: 90000 },
  async (t) => {
    const binary = await runnerBinary();
    const root = await mkdtemp(join(tmpdir(), "okou-driver-"));
    const extension = join(root, "extension");
    const cli = commands(binary, root, "bound");
    let browser, server;
    t.after(async () => {
      for (const client of server?.clients ?? []) client.terminate();
      server?.close();
      await browser?.close();
      await rm(root, { force: true, recursive: true });
    });
    await run("python3", ["scripts/build.py", "--unpacked", extension]);
    await writeFile(
      join(extension, "host.js"),
      "(" + nativePort.toString() + ")()",
    );
    await writeFile(
      join(extension, "entry.js"),
      'import "./host.js";import "./worker.js";',
    );
    const manifest = join(extension, "manifest.json");
    const config = JSON.parse(await readFile(manifest, "utf8"));
    config.background.service_worker = "entry.js";
    await writeFile(manifest, JSON.stringify(config));
    browser = await chromium.launchPersistentContext(join(root, "profile"), {
      executablePath: process.env.CHROME_BIN,
      channel: "chromium",
      args: [
        "--disable-extensions-except=" + extension,
        "--load-extension=" + extension,
      ],
    });
    const worker =
      browser.serviceWorkers()[0] ??
      (await browser.waitForEvent("serviceworker"));
    await worker.evaluate(async () => {
      while (!globalThis.ready)
        await new Promise((resolve) => setTimeout(resolve, 25));
    });
    const grant = randomUUID();
    const request = (kind, params = {}) =>
      worker.evaluate((message) => globalThis.exchange(message), {
        kind,
        binding: grant,
        ...params,
      });
    const page = await browser.newPage();
    await page.route("https://shop.test/**", (route) =>
      route.fulfill({ contentType: "text/html", body: form }),
    );
    await page.goto("https://shop.test/");
    const draft = await browser.newPage();
    await draft.setContent("<textarea>Unsent</textarea>");
    await draft.locator("textarea").focus();
    await draft
      .locator("textarea")
      .evaluate((el) => el.setSelectionRange(2, 2));
    const tabs = await request("tabs");
    const tab = tabs.tabs.find((item) => item.origin === "https://shop.test");
    assert.ok(tab);
    const bound = chromePageBinding.parse(
      await request("bind", { tab: tab.id }),
    );
    assert.equal(bound.background, true);
    server = new WebSocketServer({ host: "127.0.0.1", port: 0 });
    server.on("connection", (socket) => {
      connectChromeDriver(socket, bound.origin, (message) =>
        request("cdp", message),
      );
    });
    await once(server, "listening");
    const endpoint =
      "ws://127.0.0.1:" + server.address().port + "/devtools/browser/local";
    await cli("--no-pin-tab", "connect", endpoint);
    let snapshot = await cli("snapshot", "-i");
    const ref = (label) => reference(snapshot, label);
    assert.equal(await cli("get", "text", ref("Save")), "Save");
    await assert.rejects(cli("press", "Enter"));
    await cli("find", "label", "Bill", "fill", "100");
    await assert.rejects(cli("select", ref("Shipping"), "missing"));
    assert.equal(await page.getByLabel("Shipping").inputValue(), "x");
    await cli("select", ref("Shipping"), "y");
    await assert.rejects(cli("press", "Control+Enter"));
    await cli("press", "Enter");
    await cli("check", ref("Receipt"));
    await cli("check", ref("Receipt"));
    await assert.rejects(cli("check", ref("Cancelled")));
    await cli("click", ref("Save"));
    assert.equal(await cli("get", "title"), "Saved 100");
    assert.equal(
      await page.locator("output").textContent(),
      "100|1|y|true|1|1|1|true",
    );
    assert.match(await cli("get", "text", "body"), /100\|1\|y/);
    assert.deepEqual(
      await draft.evaluate(() => [
        document.hidden,
        document.activeElement.value,
        document.activeElement.selectionStart,
      ]),
      [false, "Unsent", 2],
    );

    // Force a real multi-frame screenshot, not just a small CDP reply.
    await page.evaluate(() => {
      const canvas = document.createElement("canvas");
      canvas.width = 768;
      canvas.height = 544;
      const ctx = canvas.getContext("2d");
      const image = ctx.createImageData(canvas.width, canvas.height);
      for (let i = 0; i < image.data.length; i += 65536)
        crypto.getRandomValues(image.data.subarray(i, i + 65536));
      ctx.putImageData(image, 0, 0);
      document.body.append(canvas);
    });
    const png = join(root, "form.png");
    await cli("screenshot", png, "--full");
    const bytes = await readFile(png);
    assert.ok(bytes.length > 1000000, "expected a chunked PNG");
    assert.equal(bytes.subarray(0, 8).toString("hex"), "89504e470d0a1a0a");
    await cli("uncheck", ref("Receipt"));
    await page.bringToFront();
    await page.getByLabel("Receipt").check();
    await page.getByLabel("Receipt").blur();
    await page.getByLabel("Shipping").press("ArrowUp");
    await page.getByLabel("Shipping").blur();
    assert.equal(await page.getByLabel("Shipping").inputValue(), "x");
    await draft.bringToFront();
    snapshot = await cli("snapshot", "-i");
    await assert.rejects(cli("uncheck", ref("Receipt")));
    assert.equal(await page.getByLabel("Receipt").isChecked(), true);
    await assert.rejects(cli("select", ref("Shipping"), "y"));
    assert.equal(await page.getByLabel("Shipping").inputValue(), "x");
    // The user's active field cannot receive fallback keystrokes or script.
    await assert.rejects(cli("eval", "document.title = 'unexpected'"));
    assert.equal(await page.title(), "Saved 100");
    // A navigation can leave the CLI with a stale reference to an identical
    // control on another document. Never let that reference submit a new form.
    const stale = ref("Save");
    await page.goto("https://shop.test/next");
    await assert.rejects(cli("click", stale));
    assert.equal(await page.title(), "Checkout");
    assert.equal(await page.locator("output").textContent(), "");
    await cli("close");
    await request("release");
    assert.equal(page.isClosed(), false);
    assert.equal(
      (await request("cdp", { method: "Page.getFrameTree" })).closed,
      true,
    );
  },
);
