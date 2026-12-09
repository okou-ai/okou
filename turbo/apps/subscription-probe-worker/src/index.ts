import { Container, getContainer } from "@cloudflare/containers";
import { handleProbeWorkerFetch, type ProbeHandlerEnv } from "./handler";

export interface Env extends ProbeHandlerEnv {
  readonly SUBSCRIPTION_PROBE_CONTAINER: DurableObjectNamespace<SubscriptionProbeContainer>;
}

export class SubscriptionProbeContainer extends Container<Env> {
  override defaultPort = 8080;
  override sleepAfter = "2m";
  override enableInternet = true;
}

export default {
  fetch(request: Request, env: Env): Promise<Response> {
    return handleProbeWorkerFetch(request, env, (slot) => {
      return getContainer(env.SUBSCRIPTION_PROBE_CONTAINER, slot);
    });
  },
};
