import { command, computed, state, type Command, type Computed } from "ccstate";
import { uuid } from "zod";
import type { ThreadConnectorSignals } from "../chat-page/thread-connector-signals.ts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { resetSignal } from "../utils.ts";

import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";

import {
  customConnectors$,
  canConnectCustomDirectly,
  connectCustomConnectorDirectly$,
  resetCustomConnectorConnectInput$,
} from "../okou-page/settings/custom-connectors.ts";
interface CustomReconnectConnectorActionDescriptor {
  readonly originalUrl: string;
  readonly kind: "custom-reconnect";
  readonly customConnectorId: string;
  readonly connectionId: string;
}

export type ReconnectConnectorStatus<Definition> =
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ready";
      readonly account: ConnectorAccountConnection;
      readonly connector: Definition;
    };

export type CustomReconnectConnectorSignals =
  CustomReconnectConnectorActionDescriptor & {
    readonly status$: Computed<
      Promise<ReconnectConnectorStatus<CustomConnectorResponse>>
    >;
    readonly activate$: Command<Promise<void>, [AbortSignal]>;
  };

export type ActiveCustomReconnectAction =
  CustomReconnectConnectorActionDescriptor & {
    readonly account: ConnectorAccountConnection;
    readonly connector: CustomConnectorResponse;
  };

const directedCustomReconnectDialogState$ =
  state<ActiveCustomReconnectAction | null>(null);

export const directedCustomReconnectDialog$ = computed((get) => {
  return get(directedCustomReconnectDialogState$);
});

const resetConnectorDialog$ = resetSignal();
const setDirectedCustomReconnectDialog$ = command(
  (
    { set },
    action: ActiveCustomReconnectAction | null,
    owner?: AbortSignal,
  ): void => {
    const dialog = set(resetConnectorDialog$);
    set(directedCustomReconnectDialogState$, action);
    owner?.addEventListener(
      "abort",
      () => {
        set(setDirectedCustomReconnectDialog$, null);
      },
      { once: true, signal: dialog },
    );
  },
);

export const closeDirectedCustomReconnectDialog$ = command(({ set }) => {
  set(setDirectedCustomReconnectDialog$, null);
});

export function customReconnectConnectorId(
  selector: string | undefined,
): string | null {
  if (!selector?.startsWith("custom:")) {
    return null;
  }
  const id = uuid().safeParse(selector.slice("custom:".length));
  return id.success ? id.data.toLowerCase() : null;
}

export function createCustomReconnectConnectorSignals(
  descriptor: CustomReconnectConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): CustomReconnectConnectorSignals {
  const targetSignals = shared.target({
    kind: "custom",
    customConnectorId: descriptor.customConnectorId,
  });
  const { connection$ } = targetSignals.connection(descriptor.connectionId);
  const status$ = computed(async (get) => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id.toLowerCase() === descriptor.customConnectorId;
    });
    if (!connector) {
      return { kind: "unavailable" as const };
    }
    const account = await get(connection$);
    return account
      ? { kind: "ready" as const, account, connector }
      : { kind: "unavailable" as const };
  });
  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    const status = await get(status$);
    signal.throwIfAborted();
    if (status.kind !== "ready") {
      return;
    }
    const { account, connector } = status;
    if (canConnectCustomDirectly(connector)) {
      const result = await set(
        connectCustomConnectorDirectly$,
        {
          connector,
          account: { intent: "reconnect", connectionId: account.id },
          displayAccount: account,
        },
        signal,
      );
      if (result) {
        result.attemptSignal.throwIfAborted();
        set(targetSignals.invalidate$);
      }
      return;
    }
    set(resetCustomConnectorConnectInput$);
    set(
      setDirectedCustomReconnectDialog$,
      { ...descriptor, connector, account },
      signal,
    );
  });
  return { ...descriptor, status$, activate$ };
}
