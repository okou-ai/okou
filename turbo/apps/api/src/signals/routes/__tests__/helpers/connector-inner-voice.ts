import { runInnerVoiceContract } from "@okouai/api-contracts/contracts/runners";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { runInnerVoiceRoutes } from "../../run-inner-voice";

export async function connectorWhisper(
  context: TestContext,
  headers: { readonly authorization: string },
) {
  const innerVoice = setupApp({ context, routes: runInnerVoiceRoutes })(
    runInnerVoiceContract,
  );
  const result = await accept(
    innerVoice.connectors({ headers, body: {} }),
    [200],
  );
  return result.body.prompt;
}
