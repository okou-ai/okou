import type {
  Reporter,
  TestCase,
  TestResult,
  TestStep,
} from "@playwright/test/reporter";

// The blob reporter streams steps and attachments before onTestEnd. Even with
// tracing off it records the Checkout URL, Fill values and failed page snapshot.
// Run first and keep only the explicitly masked artifacts for this project.
export default class HostedCheckoutReporter implements Reporter {
  onStepBegin(test: TestCase, _result: TestResult, step: TestStep): void {
    if (test.parent.project()?.name !== "hosted-checkout") return;
    if (step.params?.value !== undefined) step.title = "Fill field";
    step.subtitle = undefined;
    step.params = undefined;
  }

  onStepEnd(test: TestCase, result: TestResult, step: TestStep): void {
    if (test.parent.project()?.name !== "hosted-checkout") return;
    // A caught navigation error still has its own call log in the report.
    if (step.error) {
      step.error = {
        message: "Checkout step failed",
        location: step.error.location,
      };
    }
    retainCheckoutDiagnostics(result);
  }

  onTestEnd(test: TestCase, result: TestResult): void {
    if (test.parent.project()?.name === "hosted-checkout") {
      // Playwright copies failed action logs to the final error and stack,
      // independently of the recorded step. Keep the failure and its source.
      result.errors = result.errors.map(({ location }) => ({
        message: "Hosted Checkout failed. See the masked diagnostics.",
        location,
      }));
      result.error = result.errors[0];
      retainCheckoutDiagnostics(result);
    }
  }
}

function retainCheckoutDiagnostics(result: TestResult): void {
  result.attachments = result.attachments.filter(
    ({ name }) =>
      name === "hosted-checkout-sign-in.json" ||
      name === "hosted-checkout.json" ||
      name === "hosted-checkout.png",
  );
}
