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
        // Match the native surface to the Retina screenshot's device scale.
        "--force-device-scale-factor=2",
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
    let resolutions = 0;
    server.on("connection", (socket) => {
      // The real bridge accepts only one client. A reconnect would hide a lost binding.
      server.close();
      connectChromeDriver(socket, bound, (message) => {
        if (message.method === "DOM.resolveNode") resolutions++;
        return request("cdp", message);
      });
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
    assert.equal(await cli("get", "value", ref("Shipping")), "y");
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
    await page.getByLabel("Shipping").press("e");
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
    await t.test(
      "check confirms the selected radio without replaying a click",
      async () => {
        await page.route("https://shop.test/plans", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<form>
            <label><input type="radio" name="plan" value="monthly" checked>Monthly</label>
            <label><input type="radio" name="plan" value="blocked">Blocked</label>
            <label><input type="radio" name="plan" value="reset">Reset</label>
            <label><input type="radio" name="plan" value="replace">Replace</label>
            <label><input type="radio" name="plan" value="annual">Annual</label>
          </form>
          <script>
            document.onclick = e => {
              document.title += e.target.value + "!";
              if (e.target.value === "blocked") e.preventDefault();
              if (e.target.value === "replace") e.target.replaceWith(e.target.cloneNode());
            };
            document.onchange = e => {
              if (e.target.value === "reset") e.target.form.reset();
            };
          </script>`,
          }),
        );
        await page.goto("https://shop.test/plans");
        snapshot = await cli("snapshot", "-i");
        for (const plan of ["Blocked", "Reset"]) {
          await assert.rejects(
            cli("check", ref(plan)),
            /Checked state unconfirmed/,
          );
          assert.equal(await page.getByLabel("Monthly").isChecked(), true);
        }
        // The clone looks selected but is no longer the verified target.
        await assert.rejects(
          cli("check", ref("Replace")),
          /Checked state unconfirmed/,
        );
        assert.equal(await page.getByLabel("Replace").isChecked(), true);
        await cli("check", ref("Annual"));
        await cli("check", ref("Annual"));
        assert.equal(await page.getByLabel("Annual").isChecked(), true);
        assert.equal(await page.title(), "blocked!reset!replace!annual!");
        await cli("click", ref("Annual"));
        assert.equal(
          await page.title(),
          "blocked!reset!replace!annual!annual!",
        );
      },
    );
    await t.test(
      "select transparent radios only through their own hit area with a visible label",
      async () => {
        await page.route("https://shop.test/delivery", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<style>input { opacity: 0; width: 40px; height: 40px }</style>
              <form>
                <input type="radio" name="delivery" id="pickup" checked>
                <label for="pickup">Pickup</label>
                <input type="radio" name="delivery" id="ship">
                <label for="ship"><span>Ship</span></label>
                <input type="radio" name="delivery" aria-label="Unlabeled">
                <input type="radio" name="delivery" id="hidden">
                <label for="hidden" style="opacity:0">Hidden</label>
                <label><input type="radio" name="delivery" style="pointer-events:none">Pass through</label>
                <label><input type="radio" name="delivery" disabled>Disabled</label>
                <label><input type="checkbox">Insurance</label>
                <label>Note<textarea></textarea></label>
              </form>
              <script>
                document.onclick = e => document.title += e.target.id + "!";
                document.querySelector("textarea").onblur = () => {
                  document.querySelector("label[for=ship]").hidden = true;
                };
              </script>`,
          }),
        );
        await page.goto("https://shop.test/delivery");
        snapshot = await cli("snapshot", "-i");
        await cli("check", ref("Ship"));
        await cli("check", ref("Ship"));
        assert.equal(await page.getByLabel("Ship").isChecked(), true);
        assert.equal(await page.getByLabel("Pickup").isChecked(), false);
        await cli("click", ref("Pickup"));
        for (const name of [
          "Unlabeled",
          "Hidden",
          "Pass through",
          "Disabled",
          "Insurance",
        ])
          await assert.rejects(cli("check", ref(name)));
        await cli("type", ref("Note"), "Leave at door");
        await assert.rejects(cli("check", ref("Ship")), /Click blocked/);
        assert.equal(
          await page.getByText("Ship", { exact: true }).isVisible(),
          false,
        );
        assert.equal(await page.getByLabel("Pickup").isChecked(), true);
        assert.equal(await page.title(), "ship!pickup!");
      },
    );
    await t.test(
      "use the file chooser opened by one click among identical inputs",
      async () => {
        await page.route("https://shop.test/receipts", (route) =>
          route.fulfill({
            contentType: "text/html",
            body:
              Array.from(
                { length: 7 },
                (_, i) =>
                  `<div><button onclick="this.nextElementSibling.click()">Receipt ${i + 1}</button>
             <input type="file" hidden accept="application/pdf"></div>`,
              ).join("") + "<button>Cancel</button>",
          }),
        );
        await page.goto("https://shop.test/receipts");
        snapshot = await cli("snapshot", "-i");
        const tab = (await request("tabs")).tabs.find((item) => item.busy).id;
        async function exchange(kind, { binding = randomUUID(), ...args }) {
          let response = await request(kind, { binding, ...args });
          while (response.next === "wait")
            response = await request("continue", { binding });
          return response;
        }
        const choose = (args) =>
          exchange("action", { op: "uploads.choose", args: { tab, ...args } });
        const fields = (await choose()).result.items;
        assert.equal(fields.length, 7);
        assert.equal(new Set(fields.map((item) => item.label)).size, 1);
        async function capture(label) {
          const armed = await choose({ nextClick: true });
          const chooser = armed.result.chooser;
          assert.ok(chooser);
          await cli("click", ref(label));
          const selected = await choose({ chooser });
          assert.ok((await choose({ chooser })).error);
          return selected;
        }
        const start = (field, binding) =>
          exchange("action", {
            binding,
            op: "uploads.attach",
            args: { field, file: { name: "five.pdf", size: 4 } },
          });
        const finish = (binding) =>
          exchange("continue", { binding, offset: 0, chunk: btoa("test") });
        assert.match((await capture("Cancel")).error, /No unique file chooser/);
        const previous = (await capture("Receipt 1")).result.items[0];
        const stale = randomUUID();
        assert.equal((await start(previous.field, stale)).next, "write");
        const selected = await capture("Receipt 5");
        assert.match((await finish(stale)).error, /Upload target changed/);
        assert.equal(selected.result.items.length, 1);
        const { field, accept } = selected.result.items[0];
        assert.equal(accept, "application/pdf");
        const binding = randomUUID();
        assert.equal((await start(field, binding)).next, "write");
        assert.equal((await finish(binding)).result.attached, true);
        assert.match((await start(field)).error, /Upload target changed/);
        assert.deepEqual(
          await page
            .locator("input")
            .evaluateAll((nodes) =>
              nodes.map((node) => node.files[0]?.name ?? ""),
            ),
          ["", "", "", "", "five.pdf", "", ""],
        );
      },
    );
    await t.test(
      "read and set ARIA switches and checkboxes once, even with a stale snapshot",
      async () => {
        await page.route("https://shop.test/preferences", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<button role="switch" aria-checked="true">Newsletter</button>
              <div role="checkbox" aria-checked="false">Reminders</div>
              <button role="switch" aria-checked="false" aria-disabled="true">Locked</button>
              <div role="checkbox" aria-checked="mixed">All</div>
              <button role="switch">Unknown</button>
              <button role="switch" aria-checked="true">Rejected</button>
              <script>
                document.onclick = ({ target }) => {
                  document.title += target.textContent + "!";
                  if (target.textContent !== "Rejected")
                    target.ariaChecked = String(target.ariaChecked !== "true");
                };
              </script>`,
          }),
        );
        await page.goto("https://shop.test/preferences");
        snapshot = await cli("snapshot", "-i");
        assert.match(snapshot, /switch "Newsletter".*checked=true/);
        assert.match(snapshot, /checkbox "Reminders".*checked=false/);
        assert.match(snapshot, /switch "Locked".*disabled/);
        const newsletter = ref("Newsletter");
        assert.equal(await cli("is", "checked", newsletter), "true");
        await cli("check", newsletter);
        await cli("uncheck", newsletter);
        await cli("uncheck", newsletter);
        assert.equal(await cli("is", "checked", newsletter), "false");
        await cli("check", ref("Reminders"));
        await assert.rejects(cli("check", ref("Locked")), /disabled/);
        await assert.rejects(cli("uncheck", ref("All")));
        await assert.rejects(cli("is", "checked", ref("Unknown")));
        await assert.rejects(cli("check", ref("Unknown")));
        await assert.rejects(
          cli("uncheck", ref("Rejected")),
          /Checked state unconfirmed/,
        );
        assert.equal(await page.title(), "Newsletter!Reminders!Rejected!");
        snapshot = await cli("snapshot", "-i");
        assert.match(snapshot, /switch "Newsletter".*checked=false/);
        assert.match(snapshot, /checkbox "Reminders".*checked=true/);
        assert.match(snapshot, /switch "Rejected".*checked=true/);
      },
    );
    await t.test(
      "a blur can change the switch before the press and a click can replace it",
      async () => {
        await page.route("https://shop.test/alerts", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<label>Email<input></label>
              <button role="switch" aria-checked="false">Alerts</button>
              <script>
                const alerts = document.querySelector("button");
                document.querySelector("input").onblur = () => alerts.ariaChecked = "true";
                alerts.onclick = () => {
                  document.title += "Clicked";
                  alerts.replaceWith(alerts.cloneNode(true));
                };
              </script>`,
          }),
        );
        await page.goto("https://shop.test/alerts");
        snapshot = await cli("snapshot", "-i");
        await cli("type", ref("Email"), "a");
        await assert.rejects(cli("check", ref("Alerts")), /Click blocked/);
        assert.equal(await cli("is", "checked", ref("Alerts")), "true");
        await assert.rejects(
          cli("uncheck", ref("Alerts")),
          /Checked state unconfirmed/,
        );
        assert.equal(await page.title(), "Clicked");
      },
    );
    await t.test(
      "refuse form Enter on an existing tab before page handlers can submit",
      async () => {
        await page.route("https://shop.test/compose", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<title>Draft</title>
              <label>Title<input form="post"></label>
              <form id="post">
                <input type="image" alt="Preview" width="80" height="24">
                <button>Publish</button>
              </form>
              <label>Find<input></label>
              <script>
                document.onkeydown = e => { if (e.key === "Enter") document.title += " key"; };
                document.onsubmit = e => {
                  e.preventDefault();
                  document.title += " " + (e.submitter?.alt || "published");
                };
              </script>`,
          }),
        );
        await page.goto("https://shop.test/compose");
        snapshot = await cli("snapshot", "-i");
        await cli("fill", ref("Title"), "Report");
        await assert.rejects(
          cli("press", "Enter"),
          /Enter was not sent to this form/,
        );
        assert.equal(await page.title(), "Draft");
        await cli("click", ref("Preview"));
        assert.equal(await page.title(), "Draft Preview");
        await cli("fill", ref("Find"), "keyword");
        await cli("press", "Enter");
        assert.equal(await page.title(), "Draft Preview key");
      },
    );
    await t.test(
      "read ordinary controls but keep secrets and user edits private",
      async () => {
        await page.route("https://shop.test/fields", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<label>Note<input value="Hello"></label>
            <label>Details<textarea></textarea></label>
            <label>Passphrase<input type="password" value="secret"></label>
            <label>Code<input autocomplete="one-time-code" value="123456"></label>
            <label>Card<input autocomplete="section-billing cc-number" value="1234"></label>
            <label>Masked<input style="-webkit-text-security:disc" value="1234"></label>`,
          }),
        );
        await page.goto("https://shop.test/fields");
        snapshot = await cli("snapshot", "-i");
        assert.equal(await cli("get", "value", ref("Note")), "Hello");
        await cli("fill", ref("Details"), "Hello 你好");
        assert.equal(await cli("get", "value", ref("Details")), "Hello 你好");
        for (const name of ["Passphrase", "Code", "Card", "Masked"])
          await assert.rejects(cli("get", "value", ref(name)));
        await page.bringToFront();
        await page.getByLabel("Note").press("End");
        await page.getByLabel("Note").press("!");
        await page.getByLabel("Note").blur();
        await draft.bringToFront();
        await assert.rejects(cli("get", "value", ref("Note")));
        assert.equal(await page.getByLabel("Note").inputValue(), "Hello!");
      },
    );

    await t.test(
      "submit completed edits once across reads, field switches and clicks",
      async () => {
        await page.route("https://shop.test/address", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<title>Shipping</title><form>
              <label>Address<input name="address" value="Room 1"></label>
              <label>Note<textarea name="note"></textarea></label>
              <button>Save</button>
            </form>
            <output></output>
            <script>
              const { address, note } = document.forms[0].elements;
              const changes = [];
              const draft = {};
              document.onchange = e => {
                changes.push(e.target.value);
                document.title = "Draft " + e.target.value;
              };
              address.onblur = () => draft.address = address.value;
              document.addEventListener("focusout", e => draft[e.target.name + "Done"] = e.target.value);
              note.onblur = () => draft.note = note.value;
              document.onsubmit = e => {
                e.preventDefault();
                document.querySelector("output").textContent = JSON.stringify({draft, changes});
              };
            </script>`,
          }),
        );
        await page.goto("https://shop.test/address");
        snapshot = await cli("snapshot", "-i");
        await cli("type", ref("Address"), "2");
        snapshot = await cli("snapshot", "-i");
        await cli("type", ref("Address"), "5");
        assert.equal(await cli("get", "value", ref("Address")), "Room 125");
        snapshot = await cli("snapshot", "-i");
        assert.equal(await page.title(), "Shipping");
        await cli("fill", ref("Note"), "Upstairs");
        snapshot = await cli("snapshot", "-i");
        await cli("click", ref("Save"));
        assert.deepEqual(
          JSON.parse(await page.locator("output").textContent()),
          {
            draft: {
              address: "Room 125",
              addressDone: "Room 125",
              note: "Upstairs",
              noteDone: "Upstairs",
            },
            changes: ["Room 125", "Upstairs"],
          },
        );
        assert.deepEqual(
          await draft.evaluate(() => [
            document.hidden,
            document.activeElement.value,
            document.activeElement.selectionStart,
          ]),
          [false, "Unsent", 2],
        );
      },
    );
    await t.test(
      "continue a form after the user chooses a recovery method",
      async () => {
        await page.route("https://shop.test/recovery", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<form>
              <label><input type="radio" name="method" value="password" checked>Password</label>
              <label><input type="radio" name="method" value="id">Account ID</label>
              <label>Email<input name="email" type="email"></label>
              <button>Send</button>
            </form>
            <output></output>
            <script>
              document.onsubmit = e => {
                e.preventDefault();
                document.querySelector("output").textContent +=
                  Array.from(new FormData(e.target).values()).join("|");
              };
            </script>`,
          }),
        );
        await page.bringToFront();
        await page.goto("https://shop.test/recovery");
        await page.getByLabel("Account ID").check();
        await draft.bringToFront();
        snapshot = await cli("snapshot", "-i");
        assert.equal(await cli("is", "checked", ref("Account ID")), "true");
        await cli("fill", ref("Email"), "reader@example.test");
        await cli("click", ref("Send"));
        assert.equal(
          await page.locator("output").textContent(),
          "id|reader@example.test",
        );
      },
    );
    await t.test(
      "keep the user's receipt choice while filling the rest of the form",
      async () => {
        await page.bringToFront();
        await page.goto("https://shop.test/checkout");
        await page.getByLabel("Receipt").check();
        await draft.bringToFront();
        snapshot = await cli("snapshot", "-i");
        await assert.rejects(cli("uncheck", ref("Receipt")), /Click blocked/);
        await cli("fill", ref("Bill"), "25");
        await cli("click", ref("Save"));
        assert.equal(
          await page.locator("output").textContent(),
          "25|1|x|true|1|0|0|true",
        );
      },
    );
    await t.test(
      "do not submit after a user edit or a blur that replaces the button",
      async () => {
        await page.route("https://shop.test/review", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<title>Review</title>
              <label>City<input></label>
              <button onclick="document.title='Submitted'">Save</button>
              <script>
                const city = document.querySelector("input");
                city.onchange = () => document.title = city.value;
                city.onblur = () => {
                  const save = document.querySelector("button");
                  save.replaceWith(save.cloneNode(true));
                };
              </script>`,
          }),
        );
        await page.goto("https://shop.test/review");
        snapshot = await cli("snapshot", "-i");
        await cli("type", ref("City"), "Paris");
        await assert.rejects(cli("click", ref("Save")));
        assert.equal(await page.title(), "Paris");

        snapshot = await cli("snapshot", "-i");
        await cli("type", ref("City"), "!");
        await page.bringToFront();
        await page.getByLabel("City").fill("User draft");
        await draft.bringToFront();
        // Chrome commits the user's edit when their real input loses focus.
        assert.equal(await page.title(), "User draft");
        await assert.rejects(cli("click", ref("Save")));
        assert.equal(await page.getByLabel("City").inputValue(), "User draft");
        assert.equal(await page.title(), "User draft");
      },
    );
    await t.test(
      "choose a search result without blurring its combobox",
      async (t) => {
        const name = "United States of America";
        await page.route("https://shop.test/countries*", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<label>Country<input role="combobox" aria-controls="countries"
            aria-expanded="false" aria-activedescendant="us"></label>
            <div hidden id="popup">
              <div role="listbox" id="countries" style="width:0;height:0;overflow:hidden">
                <div role="option" aria-label="${name}" id="us">US</div>
              </div>
              <div id="rows"><div title="${name}"><span>${name}</span></div></div>
            </div>
            <form id="form"></form>
            <button>Continue</button><output></output>
            <span>${name}</span>
            <script>
              const field = document.querySelector("input");
              const output = document.querySelector("output");
              const popup = document.querySelector("#popup");
              const rows = document.querySelector("#rows");
              if (location.search === "?plain") {
                rows.remove();
                document.querySelector("#countries").removeAttribute("style");
              }
              if (location.search === "?arrow") field.removeAttribute("aria-activedescendant");
              if (location.search === "?form") field.setAttribute("form", "form");
              field.oninput = () => { popup.hidden = false; field.ariaExpanded = "true"; };
              field.onblur = () => { popup.hidden = true; field.ariaExpanded = "false"; };
              function select(event) {
                if (popup.hidden || !event.isTrusted) return;
                output.textContent += event.type + "|";
                if (location.search !== "?cancel") field.value = "${name}";
                field.ariaExpanded = "false";
                popup.hidden = true;
              }
              popup.onmousedown = e => e.preventDefault();
              popup.onclick = select;
              field.onkeydown = e => {
                if (e.isTrusted && e.which === 40) field.setAttribute("aria-activedescendant", "us");
                if (e.which === 13 && field.hasAttribute("aria-activedescendant")) select(e);
              };
              document.querySelector("button").onclick = () => output.textContent += field.value;
            </script>`,
          }),
        );
        const search = async (query = "", text = "United States") => {
          await page.goto("https://shop.test/countries" + query);
          snapshot = await cli("snapshot", "-i");
          await cli("fill", ref("Country"), text);
          snapshot = await cli("snapshot", "-i");
          return ref(name);
        };
        const result = page.locator("output");
        await t.test(
          "click a rendered row by reference or exact text",
          async () => {
            await cli("click", await search());
            await cli("click", ref("Continue"));
            assert.equal(await result.textContent(), "click|" + name);

            await cli("click", await search("?plain"));
            assert.equal(await page.getByRole("combobox").inputValue(), name);

            await search();
            await cli("find", "text", name, "click", "--exact");
            assert.equal(await page.getByRole("combobox").inputValue(), name);
          },
        );

        await t.test(
          "use trusted keys after refreshing the snapshot",
          async () => {
            await search("?arrow");
            await cli("press", "ArrowDown");
            await cli("press", "Enter");
            await cli("click", ref("Continue"));
            assert.equal(await result.textContent(), "keydown|" + name);
          },
        );

        await t.test(
          "reject ambiguous rows and never retry a cancelled selection",
          async () => {
            const option = await search();
            await page
              .locator("#rows")
              .evaluate((rows) => rows.append(rows.firstChild.cloneNode(true)));
            await assert.rejects(cli("click", option));
            assert.equal(
              await page.getByRole("combobox").inputValue(),
              "United States",
            );

            await assert.rejects(
              cli("click", await search("?cancel", name)),
              /unconfirmed/,
            );
            assert.equal(await result.textContent(), "click|");
          },
        );

        await t.test(
          "refuse disabled options and implicit form submissions",
          async () => {
            await search();
            await page
              .locator("#us")
              .evaluate((el) => (el.ariaDisabled = "true"));
            await assert.rejects(cli("press", "Enter"));
            assert.equal(await result.textContent(), "");
            await search("?form");
            await assert.rejects(cli("press", "Enter"));
            assert.equal(await result.textContent(), "");
          },
        );

        await t.test(
          "preserve a foreground caret that moved after fill",
          async (t) => {
            await page.bringToFront();
            t.after(() => draft.bringToFront());
            await search();
            await cli("press", "Enter");
            assert.equal(await result.textContent(), "keydown|");
            await search();
            await page.getByRole("button").focus();
            await assert.rejects(cli("press", "Enter"));
            assert.equal(await result.textContent(), "");
            assert.equal(
              await page.evaluate(() => document.activeElement.tagName),
              "BUTTON",
            );
          },
        );
      },
    );
    await t.test(
      "hit the intended control after scrolling both axes",
      async () => {
        await page.route("https://shop.test/scroll", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<button style="position:absolute;top:3000px;left:2600px"
            onclick="document.title+='!'">Far away</button>
            <button style="position:absolute;top:2960px;left:2600px"
            onclick="document.title+='?'">Nearby</button>
            <button style="position:absolute;top:2920px;left:2600px">Covered</button>
            <div style="position:absolute;top:2920px;left:2600px;width:160px;height:32px"
              onclick="document.title='Wrong target'"></div>`,
          }),
        );
        await page.goto("https://shop.test/scroll");
        snapshot = await cli("snapshot", "-i");
        await cli("click", ref("Far away"));
        assert.equal(await page.title(), "!");
        await cli("click", ref("Nearby"));
        assert.equal(await page.title(), "!?");
        await assert.rejects(cli("click", ref("Covered")));
        assert.equal(await page.title(), "!?");
      },
    );

    await t.test(
      "fill an autofocused form, check once, then submit the same values once",
      async () => {
        await page.route("https://shop.test/create", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<form>
              <label>Name<input name="title" autofocus></label>
              <label>Description<textarea name="description"></textarea></label>
              <button type="button" role="switch" aria-checked="false">Visible</button>
              <button>Create</button>
            </form>
            <script>
              const form = document.forms[0], toggle = form.querySelector("[role=switch]");
              form.elements.title.focus();
              form.onpointerdown = e => document.title += e.isTrusted ? "press|" : "untrusted|";
              toggle.onclick = () => toggle.ariaChecked = String(toggle.ariaChecked !== "true");
              form.onsubmit = e => {
                e.preventDefault();
                document.title += [form.elements.title.value, form.elements.description.value, toggle.ariaChecked].join("|");
              };
            </script>`,
          }),
        );
        const open = async () => {
          await page.goto("https://shop.test/create");
          snapshot = await cli("snapshot", "-i");
        };
        await open();
        await cli("fill", ref("Name"), "Example");
        await cli("fill", ref("Description"), "Notes");
        snapshot = await cli("snapshot", "-i");
        await cli("check", ref("Visible"));
        await cli("check", ref("Visible"));
        await cli("click", ref("Create"));
        assert.equal(await page.title(), "press|press|Example|Notes|true");
        assert.deepEqual(
          await draft.evaluate(() => [
            document.activeElement.value,
            document.activeElement.selectionStart,
            document.activeElement.selectionEnd,
          ]),
          ["Unsent", 2, 2],
        );

        await open();
        await cli("fill", ref("Name"), "Original");
        await cli("fill", ref("Description"), "Notes");
        await page
          .getByLabel("Name")
          .evaluate((field) => (field.value = "Changed"));
        await assert.rejects(
          cli("check", ref("Visible")),
          /Click blocked before dispatch/,
        );
        await assert.rejects(
          cli("click", ref("Create")),
          /Click blocked before dispatch/,
        );
        assert.equal(await page.title(), "");
      },
    );

    await t.test(
      "refuse an existing draft and do not follow a page's redirected insertion",
      async () => {
        await page.route("https://shop.test/redirect", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<label>From<input autofocus></label>
              <label>To<textarea>Unsent</textarea></label>
              <button onpointerdown="document.title += 'pressed'">Send</button>
              <script>
                const field = document.querySelector("input");
                field.focus();
                field.onbeforeinput = () => document.querySelector("textarea").focus();
              </script>`,
          }),
        );
        await page.goto("https://shop.test/redirect");
        snapshot = await cli("snapshot", "-i");
        await assert.rejects(cli("fill", ref("From"), "New"));
        assert.equal(await page.getByLabel("From").inputValue(), "");
        assert.equal(await page.getByLabel("To").inputValue(), "Unsent");
        await assert.rejects(cli("fill", ref("To"), "Overwrite"));
        await assert.rejects(
          cli("click", ref("Send")),
          /Click blocked before dispatch/,
        );
        assert.equal(await page.getByLabel("To").inputValue(), "Unsent");
        assert.equal(await page.title(), "");
      },
    );
    await t.test(
      "report a blocked click before touching focus on an existing tab",
      async () => {
        await page.route("https://shop.test/settings", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<title>Settings</title><input type="search">
              <button onpointerdown="document.title+='!'">Billing</button>`,
          }),
        );
        await page.goto("https://shop.test/settings");
        await page.getByRole("searchbox").focus();
        snapshot = await cli("snapshot", "-i");
        await assert.rejects(
          cli("click", ref("Billing")),
          /Click blocked before dispatch/,
        );
        assert.equal(await page.title(), "Settings");
        assert.equal(
          await page.evaluate(() => document.activeElement.type),
          "search",
        );
      },
    );

    await t.test(
      "a lost click is unconfirmed and the press is not replayed",
      async () => {
        await page.route("https://shop.test/disappear", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: `<button onmousedown="document.title+='!';this.remove()">Disappear</button>`,
          }),
        );
        await page.goto("https://shop.test/disappear");
        snapshot = await cli("snapshot", "-i");
        await assert.rejects(
          cli("click", ref("Disappear")),
          /delivery unconfirmed/,
        );
        assert.equal(await page.title(), "!");
      },
    );

    await t.test(
      "confirm a link once even when it replaces the document",
      async () => {
        await page.route("https://shop.test/list", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: '<a href="/next" onclick="window.name+=1">View checkout</a>',
          }),
        );
        await page.goto("https://shop.test/list");
        snapshot = await cli("snapshot", "-i");
        await cli("click", ref("View checkout"));
        await page.waitForURL("https://shop.test/next");
        assert.equal(await page.evaluate(() => window.name), "1");
        assert.equal(await cli("get", "title"), "Checkout");
        snapshot = await cli("snapshot", "-i");
        await cli("fill", ref("Bill"), "88");
        assert.equal(await page.getByLabel("Bill").inputValue(), "88");
        assert.equal(
          await draft.evaluate(() => document.activeElement.value),
          "Unsent",
        );
      },
    );
    await t.test(
      "keep the binding through repeated control and link snapshots",
      async () => {
        const links = Array.from(
          { length: 120 },
          (_, i) => `<a href="/private/${i}">Item ${i}</a>`,
        );
        await page.route("https://shop.test/repeat", (route) =>
          route.fulfill({
            contentType: "text/html",
            body:
              "<title>Repeated</title>" +
              `<button onclick="document.title+='!'">Edit</button>`.repeat(
                120,
              ) +
              links.join(""),
          }),
        );
        await page.goto("https://shop.test/repeat");
        const current = (await request("tabs")).tabs.find(
          (item) => item.origin === bound.origin,
        );
        assert.ok(current);
        const before = resolutions;
        snapshot = await cli("snapshot", "-i");
        assert.equal((snapshot.match(/button "Edit"/g) ?? []).length, 120);
        assert.equal(await cli("get", "title"), "Repeated");
        snapshot = await cli("snapshot", "-i", "-u");
        assert.equal((snapshot.match(/link "Item /g) ?? []).length, 120);
        assert.doesNotMatch(snapshot, /\/private\//);
        assert.equal(resolutions, before);
        const status = await request("action", {
          binding: randomUUID(),
          op: "task.status",
          args: {},
        });
        assert.deepEqual(status.result.held, [current.id]);
        assert.equal(await cli("get", "text", ref("Edit")), "Edit");
        await cli("click", ref("Edit"));
        assert.equal(await page.title(), "Repeated!");
      },
    );
    await t.test(
      "the activity glow is smooth on a wide Retina display",
      async () => {
        // Start on a blank page with a still glow and no interaction markers.
        await page.emulateMedia({ reducedMotion: "reduce" });
        await page.bringToFront();
        // Resize the actual window too. Emulation alone can tile the old
        // 1280-pixel surface across a 3840-pixel screenshot.
        const viewport = { width: 1920, height: 960 };
        await page.setViewportSize(viewport);
        const session = await browser.newCDPSession(page);
        await session.send("Emulation.setDeviceMetricsOverride", {
          ...viewport,
          deviceScaleFactor: 2,
          mobile: false,
        });
        await page.route("https://shop.test/glow", (route) =>
          route.fulfill({
            contentType: "text/html",
            body: "<!doctype html><title>Glow</title>",
          }),
        );
        await page.goto("https://shop.test/glow");
        await page.locator("html > [inert]").waitFor();
        // Capture the user's view. The driver's own screenshot hides the glow.
        const { data } = await session.send("Page.captureScreenshot", {
          clip: { x: 0, y: 0, width: viewport.width, height: 40, scale: 1 },
        });
        const glow = await page.evaluate(async (png) => {
          const img = new Image();
          img.src = "data:image/png;base64," + png;
          await img.decode();
          const ctx = new OffscreenCanvas(img.width, 80).getContext("2d");
          ctx.drawImage(img, 0, 0);
          const { data } = ctx.getImageData(0, 0, img.width, 80);
          const red = (x, y) => data[4 * (y * img.width + x)];
          // Across the diagonal the two neighbors lie tangent to the curve.
          // A stair step or a double-painted join creates a local spike.
          let corner = 0;
          for (let i = 1; i < 64; i++) {
            const mean = (red(i - 1, i + 1) + red(i + 1, i - 1)) / 2;
            corner = Math.max(corner, Math.abs(red(i, i) - mean));
          }
          let edge = 0;
          for (let x = 150; x < img.width - 150; x++)
            edge = Math.max(edge, Math.abs(red(x, 6) - red(x - 1, 6)));
          return {
            width: img.width,
            contrast: red(60, 60) - red(0, 0),
            corner,
            edge,
          };
        }, data);
        assert.equal(glow.width, viewport.width * 2);
        const { contrast, corner, edge } = glow;
        assert.ok(contrast > 100, "the blue rim fades into the page");
        assert.ok(corner <= 2.5, `corner spike: ${corner}`);
        assert.ok(edge <= 3, `edge color jump: ${edge}`);
      },
    );
    await cli("close");
    await request("release");
    assert.equal(page.isClosed(), false);
    assert.equal(
      (await request("cdp", { method: "Page.getFrameTree" })).closed,
      true,
    );
  },
);
