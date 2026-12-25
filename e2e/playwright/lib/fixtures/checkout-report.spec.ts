import { test } from "../../fixtures";

test("payment-field-failure", async ({ page }, info) => {
  await page.route("**/*", (route) =>
    route.fulfill({ contentType: "text/html", body: "<input disabled>" }),
  );
  const value = "sensitive" + "FieldFixture";
  await page.goto("https://checkout.stripe.com/c/pay/cs_test_" + value);
  await info.attach("hosted-checkout.json", {
    body: "{}",
    contentType: "application/json",
  });
  // Fail a real action so the runner produces both step and final call logs.
  await page.locator("input").fill(value, { timeout: 500 });
});
