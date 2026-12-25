import assert from "node:assert/strict";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import { chromium, expect } from "@playwright/test";

import { formatErrorReport } from "./error-report";
import { capturePaidOnboardingFailure } from "./paid-onboarding-diagnostics";
import {
  collectStripeCheckoutState,
  fillStripeCheckout,
  submitHostedCheckout,
} from "./stripe-checkout";
import { observeStripeCheckout } from "./stripe-checkout-observation";

const CHECKOUT_URL = "https://checkout.stripe.com/c/pay/cs_test_fixture";
const APP_ORIGIN = "https://app.example.test";

test("hosted Checkout rejects non-test or off-origin links before navigation", async (context) => {
  const browser = await chromium.launch();
  context.after(() => browser.close());
  const page = await browser.newPage();
  const requests: string[] = [];
  await page.route("**/*", (route) => {
    requests.push(route.request().url());
    return route.abort();
  });
  for (const url of [
    "https://checkout.stripe.com/c/pay/cs_live_fixture?session=cs_test_fixture",
    "https://checkout.stripe.com/c/pay/cs_live_fixture/cs_test_fixture",
    "https://checkout.stripe.com/pay/other#cs_test_fixture",
    "https://checkout.stripe.com.example.test/c/pay/cs_test_fixture",
    "http://checkout.stripe.com/c/pay/cs_test_fixture",
  ]) {
    await assert.rejects(submitHostedCheckout(page, url, APP_ORIGIN), {
      message: /^Expected the original hosted Stripe test Checkout session/,
    });
  }
  assert.deepEqual(requests, []);
});

test("hosted Checkout verifies the return before the app consumes the session", async (context) => {
  const browser = await chromium.launch();
  context.after(() => browser.close());
  const page = await browser.newPage();
  const checkout = "https://checkout.stripe.com/pay/cs_test_fixture-1";
  await page.route(checkout, (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html><form>
        <input name="email"><input name="cardNumber">
        <input name="cardExpiry"><input name="cardCvc">
        <input name="billingName"><input name="billingPostalCode">
        <button>Subscribe</button>
      </form>
      <script>
        document.querySelector('form').onsubmit = event => {
          event.preventDefault();
          location.href = '${APP_ORIGIN}/?billing=pro&billing_session_id=cs_test_fixture-1';
        };
      </script>`,
    }),
  );
  await page.route(`${APP_ORIGIN}/**`, (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html><script>history.replaceState(null, "", "/")</script>`,
    }),
  );
  await submitHostedCheckout(page, checkout, APP_ORIGIN);
  assert.equal(page.url(), `${APP_ORIGIN}/`);
});

function gate() {
  let resolve: () => void = () => {};
  const promise = new Promise<void>((release) => {
    resolve = release;
  });
  return { promise, resolve };
}

test("card checkout stays opted out of Link after email updates", async (context) => {
  const browser = await chromium.launch();
  context.after(() => browser.close());
  const page = await browser.newPage();
  await page.route(CHECKOUT_URL, (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html>
        <form>
          <label for="email">Email</label><input id="email" name="email" type="email" required>
          <label for="cardNumber">Card number</label><input id="cardNumber" name="cardNumber" required>
          <label for="cardExpiry">Expiry</label><input id="cardExpiry" name="cardExpiry" required>
          <label for="cardCvc">CVC</label><input id="cardCvc" name="cardCvc" required>
          <label for="billingName">Cardholder name</label><input id="billingName" name="billingName">
          <label for="billingPostalCode">ZIP</label><input id="billingPostalCode" name="billingPostalCode">
          <label><input id="saveInfo" type="checkbox" checked>Save my information with Link</label>
          <label id="phoneLabel">Phone number<input id="phone" type="tel" required></label>
          <button type="submit">Subscribe</button>
        </form>
        <output></output>
        <script>
          const email = document.getElementById('email');
          const saveInfo = document.getElementById('saveInfo');
          const phone = document.getElementById('phone');
          const phoneLabel = document.getElementById('phoneLabel');
          function updateLink() {
            phone.required = saveInfo.checked;
            phoneLabel.hidden = !saveInfo.checked;
          }
          saveInfo.addEventListener('change', updateLink);
          email.addEventListener('input', () => {
            saveInfo.checked = true;
            updateLink();
          });
          document.querySelector('form').addEventListener('submit', (event) => {
            event.preventDefault();
            document.querySelector('output').textContent = saveInfo.checked
              ? 'Checkout completed with Link'
              : 'Checkout completed without Link';
          });
        </script>`,
    }),
  );
  await page.goto(CHECKOUT_URL);

  await fillStripeCheckout(page);

  await expect(page.getByRole("status")).toHaveText(
    "Checkout completed without Link",
  );
});

for (const location of ["main", "descendant"] as const) {
  test(`checkout completes once when email commit reflows the ${location} form`, async (context) => {
    const browser = await chromium.launch();
    context.after(() => browser.close());
    const page = await browser.newPage();
    const body = `<!doctype html>
      <form>
        <label>Email<input name="email" type="email" required></label>
        <label>Card number<input name="cardNumber" required></label>
        <label>Expiry<input name="cardExpiry" required></label>
        <label>CVC<input name="cardCvc" required></label>
        <label>Cardholder name<input name="billingName"></label>
        <label>ZIP<input name="billingPostalCode"></label>
        <label><input type="checkbox">Save my information with Link</label>
        <section aria-label="Invoice summary"></section>
        <button type="submit">Subscribe</button>
      </form>
      <output></output>
      <script>
        let activations = 0;
        let submissions = 0;
        document.querySelector('[name=email]').addEventListener('change', () => {
          const summary = document.querySelector('section');
          summary.textContent = 'Billing details updated';
          summary.style.height = '200px';
        });
        document.querySelector('button').addEventListener('click', event => {
          if (event.isTrusted) activations++;
        });
        document.querySelector('form').addEventListener('submit', event => {
          event.preventDefault();
          submissions++;
          document.querySelector('output').textContent =
            'Checkout completed with ' + activations + ' activation and ' + submissions + ' submission';
        });
      </script>`;
    await page.route(CHECKOUT_URL, (route) =>
      route.fulfill({
        contentType: "text/html",
        body:
          location === "main"
            ? body
            : '<iframe style="width:900px;height:700px" src="https://js.stripe.com/form"></iframe>',
      }),
    );
    await page.route("https://js.stripe.com/form", (route) =>
      route.fulfill({ contentType: "text/html", body }),
    );
    await page.goto(CHECKOUT_URL);

    assert.equal(await fillStripeCheckout(page), location);

    const form =
      location === "main"
        ? page.mainFrame()
        : page.frame({ url: "https://js.stripe.com/form" });
    assert.ok(form);
    await expect(
      form.getByRole("region", { name: "Invoice summary" }),
    ).toHaveText("Billing details updated");
    await expect(form.getByRole("status")).toHaveText(
      "Checkout completed with 1 activation and 1 submission",
    );
  });
}

test("checkout completes in a late nested Stripe form with collapsed Card controls", async (context) => {
  const browser = await chromium.launch();
  context.after(() => browser.close());
  const page = await browser.newPage();
  const observer = await observeStripeCheckout(page);
  context.after(() => observer.dispose());
  const attachRequested = gate();
  const attachReleased = gate();
  const cardRequested = gate();
  const cardReleased = gate();
  await page.route(CHECKOUT_URL, (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html>
        <button hidden>Subscribe</button>
        <iframe src="https://js.stripe.com/controller"></iframe>
        <output></output>
        <script>
          addEventListener('message', (event) => {
            if (event.origin === 'https://js.stripe.com') {
              document.querySelector('output').textContent = event.data;
            }
          });
        </script>`,
    }),
  );
  await page.route("https://js.stripe.com/controller", (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html><button>Pay securely with Link</button><script>
        fetch('/attach-form').then(() => {
          const form = document.createElement('iframe');
          form.src = '/form';
          document.body.append(form);
        });
      </script>`,
    }),
  );
  await page.route("https://js.stripe.com/attach-form", async (route) => {
    attachRequested.resolve();
    await attachReleased.promise;
    await route.fulfill({ body: "ready" });
  });
  await page.route("https://js.stripe.com/form", (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html>
        <form>
          <label>Email<input name="email" type="text" inputmode="email" required></label>
          <button type="button" id="card">Card</button>
          <section id="fields"></section>
          <label><input id="saveInfo" type="checkbox" checked>Save my information for faster checkout</label>
          <label id="phoneLabel">Phone number<input id="phone" type="tel" required></label>
          <button type="submit">Subscribe</button>
        </form>
        <script>
          const saveInfo = document.getElementById('saveInfo');
          const phone = document.getElementById('phone');
          const phoneLabel = document.getElementById('phoneLabel');
          function updateLink() {
            phone.required = saveInfo.checked;
            phoneLabel.hidden = !saveInfo.checked;
          }
          saveInfo.addEventListener('change', updateLink);
          document.querySelector('[name=email]').addEventListener('input', () => {
            saveInfo.checked = true;
            updateLink();
          });
          document.getElementById('card').addEventListener('click', (event) => {
            if (!event.isTrusted) return;
            fetch('/card-fields').then(response => response.text()).then(html => {
              document.getElementById('fields').innerHTML = html;
            });
          }, {once: true});
          document.querySelector('form').addEventListener('submit', (event) => {
            event.preventDefault();
            window.top.postMessage(saveInfo.checked
              ? 'Checkout completed with Link'
              : 'Checkout completed without Link', 'https://checkout.stripe.com');
          });
        </script>`,
    }),
  );
  await page.route("https://js.stripe.com/card-fields", async (route) => {
    cardRequested.resolve();
    await cardReleased.promise;
    await route.fulfill({
      contentType: "text/html",
      body: `<label>Card number<input name="cardNumber" required></label>
        <label>Expiration (MM/YY)<input name="cardExpiry" required></label>
        <label>Security code<input name="cardCvc" required></label>
        <label>Name on card<input name="billingName" required></label>
        <label>ZIP code<input name="billingPostalCode" required></label>`,
    });
  });

  try {
    await page.goto(CHECKOUT_URL, {
      waitUntil: "domcontentloaded",
    });
    await attachRequested.promise;
    const checkout = fillStripeCheckout(page);
    attachReleased.resolve();
    // Observe Card activation before releasing the delayed fields. A timeout
    // must also release the fixture gates so teardown can drain the routes.
    await Promise.race([cardRequested.promise, checkout]);
    cardReleased.resolve();
    await checkout;
    await expect(page.getByRole("status")).toHaveText(
      "Checkout completed without Link",
    );
    const state = await collectStripeCheckoutState(page);
    const form = state.frames.find((frame) => frame.submit.visible);
    assert.equal(form?.formEvents?.emailInputEvents, 1);
    assert.equal(form?.formEvents?.emailChangeEvents, 1);
    assert.equal(form?.formEvents?.emailBlurEvents, 1);
  } finally {
    attachReleased.resolve();
    cardReleased.resolve();
    await page.unrouteAll({ behavior: "wait" });
  }
});

test("missing submit readiness retains its cause and sanitized payment diagnostics", async (context) => {
  const browser = await chromium.launch();
  context.after(() => browser.close());
  const directory = await mkdtemp(join(tmpdir(), "checkout-diagnostics-"));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const page = await browser.newPage();
  const sentinel = "privateCheckoutSentinel";
  await page.route("https://checkout.stripe.com/**", (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html><title>${sentinel}</title>
        <label>Email<input value="${sentinel}@example.com"></label>
        <iframe src="https://js.stripe.com/${sentinel}?secret=${sentinel}"></iframe>`,
    }),
  );
  await page.route("https://js.stripe.com/**", (route) =>
    route.fulfill({
      contentType: "text/html",
      body: `<!doctype html>
        <button>Card</button><button hidden>Start trial</button>
        <label>Card number<input name="cardNumber" value="${sentinel}"></label>`,
    }),
  );
  await page.goto(
    `https://checkout.stripe.com/c/pay/cs_test_${sentinel}?secret=${sentinel}#${sentinel}`,
  );

  await assert.rejects(fillStripeCheckout(page), (error: unknown) => {
    assert.ok(error instanceof Error);
    assert.match(error.message, /Stripe Checkout form did not become ready/u);
    assert.ok(error.cause instanceof Error);
    assert.match(
      error.cause.message,
      /Stripe Checkout submit control must be visible/u,
    );
    assert.doesNotMatch(formatErrorReport(error), new RegExp(sentinel, "u"));
    return true;
  });
  await capturePaidOnboardingFailure(page, "fixture.json", directory);
  const output = join(directory, "e2e-runner-checkout-diagnostics", "fixture");
  const json = await readFile(`${output}.json`, "utf8");
  assert.doesNotMatch(json, new RegExp(sentinel, "u"));
  const report = JSON.parse(json);
  assert.equal(report.clerk.state.route, "https://checkout.stripe.com");
  assert.equal(report.stripe.frames[0].readyState, "complete");
  assert.deepEqual(report.stripe.frames[0].submit, {
    count: 0,
    visible: false,
  });
  const embedded = report.stripe.frames.find(
    (frame: { origin: string }) => frame.origin === "https://js.stripe.com",
  );
  assert.deepEqual(embedded.submit, { count: 0, visible: false });
  assert.deepEqual(embedded.payWithCard, { count: 1, visible: true });
  assert.deepEqual(
    (await readFile(`${output}.png`)).subarray(1, 4),
    Buffer.from("PNG"),
  );
});
