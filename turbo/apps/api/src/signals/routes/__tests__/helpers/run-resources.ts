import { runResourcesContract } from "@okouai/api-contracts/contracts/run-resources";
import { expect } from "vitest";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { runResourceRoutes } from "../../run-resources";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./chat-events-fixture";

export function resources(context: TestContext) {
  return setupApp({ context, routes: runResourceRoutes })(runResourcesContract);
}
export async function pullTemplate(
  context: TestContext,
  execution: RunnerExecutionInput,
  templateId: string,
  kind: "custom" | "presentation",
) {
  expect(execution.prompt).toContain(
    `okou template pull ${templateId}${kind === "presentation" ? " --presentation" : ""}`,
  );
  const response = await accept(
    resources(context).template({
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
      params: { templateId, kind },
    }),
    [200],
  );
  return {
    ...response.body,
    templateKind: response.headers.get("x-okou-template-kind"),
  };
}
