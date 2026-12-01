import type { FormEvent, ReactElement } from "react";
import {
  AppWindow,
  ArrowUpRight,
  ChevronDown,
  KeyRound,
  MonitorSmartphone,
  Plug,
  SquareTerminal,
} from "lucide-react";
import { Badge } from "@okouai/ui/components/ui/badge";
import {
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
} from "@okouai/ui/components/ui/tabs";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Input } from "@okouai/ui/components/ui/input";
import { Button } from "@okouai/ui/components/ui/button";
import { CopyButton } from "@okouai/ui/components/ui/copy-button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import type { ConnectorDeviceAuthStartOptions } from "@okouai/connectors/connector-config";
import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type {
  PublicConnectorCatalogAuthMethodDetail,
  PublicConnectorCatalogStartOption,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type { PlatformConnectorCatalogStatusItem } from "../../../../signals/connector-domain.ts";
import {
  builtinConnectorExternalCodeState$,
  builtinConnectorOAuthDeviceAuthState$,
  connectBuiltinConnectorExternalCode$,
  openBuiltinConnectorExternalCodeAuthorizationPage$,
  openBuiltinConnectorOAuthDeviceAuthVerificationPage$,
  clearBuiltinConnectorExternalCode$,
  cancelBuiltinConnectorConnection$,
  clearBuiltinConnectorOAuthDeviceAuth$,
  builtinConnectorOAuthDeviceAuthStartOptionValuesFor$,
  setBuiltinConnectorOAuthDeviceAuthStartOptionValue$,
  setBuiltinConnectorExternalCodeAuthorizationCode$,
  setBuiltinManualGrantFormValue$,
  builtinManualGrantFormValuesFor$,
  builtinConnectorCurrentConnectionStatus,
  builtinConnectorExpiryCountdownText,
  manualGrantInputValuesForMethod,
  type BuiltinConnectorExternalCodeState,
  type BuiltinConnectorOAuthDeviceAuthState,
} from "../../../../signals/okou-page/settings/connectors.ts";
import {
  completeBuiltinConnectorExternalCodeAndContinue$,
  connectBuiltinConnectorNoAuthAndContinue$,
  connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  connectBuiltinConnectorOAuthDeviceAuthAndContinue$,
  submitBuiltinManualGrantAndContinue$,
  type ConnectorConnectOrigin,
} from "../../../../signals/okou-page/settings/connector-connect-continuation.ts";
import { hasTokenInputValue } from "../../../../signals/okou-page/settings/token-input.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";

import { ConnectorIcon } from "./connector-icons.tsx";
import { detach, onDomEventFn, Reason } from "../../../../signals/utils.ts";
import { ConnectorHelpText } from "./connector-help-text.tsx";
import { i18n } from "../../../../i18n/index.ts";
import type {
  ConnectorAccountConnectMode,
  ConnectorAccountMutationOptions,
} from "../../../../signals/okou-page/settings/connector-account-dialogs.ts";
import { MercuryDisclosure } from "./mercury-disclosure.tsx";

// ---------------------------------------------------------------------------
// Connected status text helper
// ---------------------------------------------------------------------------

function connectedStatusText(item: PlatformConnectorCatalogStatusItem): string {
  const connectionStatus = builtinConnectorCurrentConnectionStatus(item);
  if (connectionStatus === "unavailable") {
    return i18n.t(($) => {
      return $.connectors.accounts.setupUnavailable;
    });
  }
  const reconnectReason = item.connection?.reconnectReason;
  if (reconnectReason === "configuration_invalid") {
    return i18n.t(($) => {
      return $.connectors.accounts.setupUnavailable;
    });
  }
  if (reconnectReason === "configuration_incomplete") {
    return i18n.t(($) => {
      return $.connectors.accounts.setupIncomplete;
    });
  }
  if (
    item.connection?.reconnectReason ||
    connectionStatus === "reconnect-required"
  ) {
    return i18n.t(($) => {
      return $.connectors.card.connectionExpired;
    });
  }
  if (connectionStatus === "scope-mismatch") {
    return i18n.t(($) => {
      return $.connectors.card.updatePermissions;
    });
  }
  const expiryText = builtinConnectorExpiryCountdownText(item);
  if (expiryText) {
    return expiryText;
  }
  if (item.connection?.externalUsername) {
    if (item.connection.externalUsername.startsWith("arn:")) {
      return i18n.t(
        ($) => {
          return $.connectors.connectDialog.connectedAs;
        },
        { username: item.connection.externalUsername },
      );
    }
    return i18n.t(
      ($) => {
        return $.connectors.connectDialog.connectedAs;
      },
      { username: `@${item.connection.externalUsername}` },
    );
  }
  return i18n.t(($) => {
    return $.connectors.card.connected;
  });
}

type ConnectModalContentProps = {
  item: PlatformConnectorCatalogStatusItem;
  origin: ConnectorConnectOrigin;
  accountOptions: ConnectorAccountMutationOptions;
  accountMode?: ConnectorAccountConnectMode;
  reconnectAuthMethod?: ConnectorAuthMethodId;
};

type ConnectMethodContentProps = ConnectModalContentProps & {
  tabbed?: boolean;
  authMethod: ConnectorAuthMethodId;
  method: PublicConnectorCatalogAuthMethodDetail;
};

type ConnectMethodContentComponent = (
  props: ConnectMethodContentProps,
) => ReactElement | null;

type ConnectMethodContentEntry = {
  authMethod: ConnectorAuthMethodId;
  method: PublicConnectorCatalogAuthMethodDetail;
  Content: ConnectMethodContentComponent;
};

function connectorOAuthDeviceAuthFlowIsActive(
  state: BuiltinConnectorOAuthDeviceAuthState,
  connectorSlug: ConnectorSlug,
): boolean {
  return state.connectorSlug === connectorSlug && state.status === "pending";
}

function connectorExternalCodeFlowIsActive(
  state: BuiltinConnectorExternalCodeState,
  connectorSlug: ConnectorSlug,
): boolean {
  return state.connectorSlug === connectorSlug && state.status === "pending";
}

function connectorOAuthDeviceAuthStateForMethod(
  state: BuiltinConnectorOAuthDeviceAuthState,
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
): BuiltinConnectorOAuthDeviceAuthState | null {
  if (state.connectorSlug !== connectorSlug || state.status === "idle") {
    return null;
  }
  return state.authMethod === authMethod ? state : null;
}

function connectorExternalCodeStateForMethod(
  state: BuiltinConnectorExternalCodeState,
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
): BuiltinConnectorExternalCodeState | null {
  if (state.connectorSlug !== connectorSlug || state.status === "idle") {
    return null;
  }
  return state.authMethod === authMethod ? state : null;
}

// ---------------------------------------------------------------------------
// Manual grant form (shown inside connect modal)
// ---------------------------------------------------------------------------

function ManualGrantInstructions({
  description,
  accessToken,
}: {
  description: string;
  accessToken: boolean;
}) {
  const { t } = useTranslation();
  return (
    <details className="group">
      <summary className="inline-flex cursor-default list-none items-center gap-1 rounded-md text-sm font-medium text-muted-foreground hover:text-foreground [&::-webkit-details-marker]:hidden">
        <ChevronDown aria-hidden className="size-4 group-open:rotate-180" />
        {accessToken
          ? t(($) => {
              return $.connectors.connectDialog.methods.getToken;
            })
          : t(($) => {
              return $.connectors.connectDialog.methods.instructions;
            })}
      </summary>
      <ConnectorHelpText className="mt-2" text={description} />
    </details>
  );
}

function ManualGrantConnectMethodContent({
  item,
  authMethod,
  method,
  origin,
  accountOptions,
  tabbed,
}: ConnectMethodContentProps) {
  const { slug: connectorSlug, label: connectorLabel } = item;
  const { t } = useTranslation();
  const accessToken = tabbed === true && isAccessTokenMethod(method);
  const [operation, submit] = useLoadableSet(
    submitBuiltinManualGrantAndContinue$,
  );
  const submitting = operation.state === "loading";
  const setFormValue = useSet(setBuiltinManualGrantFormValue$);
  const pageSignal = useGet(pageSignal$);
  const manualGrantFormValuesFor = useGet(builtinManualGrantFormValuesFor$);
  const fieldValues = manualGrantFormValuesFor(connectorSlug, authMethod);

  const allFilled = method.manualFields.every((field) => {
    return !field.required || hasTokenInputValue(fieldValues[field.id]);
  });

  const handleSubmit = onDomEventFn(
    async (event: FormEvent<HTMLFormElement>) => {
      event.preventDefault();
      if (!allFilled || submitting) {
        return;
      }
      await submit(
        {
          connectorSlug,
          authMethod,
          inputValues: manualGrantInputValuesForMethod(method, fieldValues),
          options: {
            connectorLabel,
            ...accountOptions,
          },
          origin,
          surface: "connect-modal",
        },
        pageSignal,
      );
    },
  );

  return (
    <form
      autoComplete="off"
      className="flex flex-col gap-3"
      onSubmit={handleSubmit}
    >
      {!tabbed && method.description && (
        <ConnectorHelpText text={method.description} />
      )}
      {accessToken && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.connectDialog.methods.pasteToken;
          })}
        </p>
      )}
      {method.manualFields.map((fieldConfig) => {
        return (
          <label key={fieldConfig.id} className="flex flex-col gap-1.5">
            <span className="text-sm font-medium text-foreground">
              {fieldConfig.label}
            </span>
            <Input
              type={fieldConfig.inputType}
              autoComplete="off"
              placeholder={
                accessToken
                  ? t(($) => {
                      return $.connectors.connectDialog.methods
                        .tokenPlaceholder;
                    })
                  : (fieldConfig.placeholder ?? undefined)
              }
              value={fieldValues[fieldConfig.id] ?? ""}
              onChange={(e) => {
                return setFormValue(
                  connectorSlug,
                  authMethod,
                  fieldConfig.id,
                  e.target.value,
                );
              }}
            />
          </label>
        );
      })}
      {tabbed && method.description && (
        <ManualGrantInstructions
          description={method.description}
          accessToken={accessToken}
        />
      )}
      {operation.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {String(operation.error)}
        </p>
      )}
      <Button
        type="submit"
        disabled={!allFilled || submitting}
        className="w-full"
      >
        {submitting
          ? t(($) => {
              return $.connectors.actions.saving;
            })
          : accessToken
            ? t(($) => {
                return $.connectors.connectDialog.methods.saveToken;
              })
            : t(($) => {
                return $.connectors.actions.save;
              })}
      </Button>
    </form>
  );
}

function UnavailableConnectMethodsContent() {
  const { t } = useTranslation();
  return (
    <div className="rounded-md border border-dashed border-border bg-muted/30 p-3">
      <p className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.connectors.connectDialog.unavailable.title;
        })}
      </p>
      <p className="mt-1 text-sm text-muted-foreground">
        {t(($) => {
          return $.connectors.connectDialog.unavailable.description;
        })}
      </p>
    </div>
  );
}

function OAuthAuthCodeConnectMethodContent({
  item,
  method,
  origin,
  accountOptions,
  accountMode,
  reconnectAuthMethod,
  tabbed,
}: ConnectMethodContentProps) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [operation, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  );
  return (
    <>
      {tabbed && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.connectDialog.methods.signIn;
          })}
        </p>
      )}
      {operation.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {String(operation.error)}
        </p>
      )}
      {operation.state === "loading" && (
        <p role="status" className="text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.connectDialog.progress.connecting;
          })}
        </p>
      )}
      <Button
        variant={tabbed ? "default" : "outline"}
        disabled={operation.state === "loading"}
        onClick={() => {
          return detach(
            connect(
              {
                connectorSlug: item.slug,
                method,
                origin,
                surface: "connect-modal",
                options: {
                  connectorLabel: item.label,
                  connectorIcon: item.icon,
                  ...accountOptions,
                },
              },
              signal,
            ),
            Reason.DomCallback,
          );
        }}
        className={tabbed ? "w-full font-semibold" : "w-full"}
      >
        {accountMode?.kind === "reconnect" || reconnectAuthMethod !== undefined
          ? t(($) => {
              return $.connectors.actions.reconnect;
            })
          : tabbed
            ? t(
                ($) => {
                  return $.connectors.connectDialog.methods.continueTo;
                },
                {
                  connector: item.label,
                },
              )
            : t(($) => {
                return $.connectors.actions.connect;
              })}
        {tabbed && <ArrowUpRight aria-hidden />}
      </Button>
    </>
  );
}

function OAuthDeviceAuthCodePanel({
  state,
  onOpenVerificationPage,
}: {
  state: Extract<
    BuiltinConnectorOAuthDeviceAuthState,
    { readonly status: "pending" }
  >;
  onOpenVerificationPage: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3">
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.connectors.connectDialog.device.description;
        })}
      </p>
      <div className="rounded-lg border border-border bg-muted/30 p-3">
        <div className="flex items-start justify-between gap-3">
          <div className="min-w-0">
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.connectors.connectDialog.device.verificationCode;
              })}
            </p>
            <p
              className="mt-1 break-all font-mono text-2xl font-semibold tracking-normal"
              data-testid="connector-oauth-device-code"
            >
              {state.userCode}
            </p>
          </div>
          <CopyButton
            type="button"
            text={state.userCode}
            className="-m-1 p-1.5 hover:bg-state-hover"
          />
        </div>
      </div>
      {state.errorMessage && (
        <p className="text-xs text-destructive" role="alert">
          {state.errorMessage}
        </p>
      )}
      <Button
        type="button"
        variant="outline"
        className="w-full"
        onClick={onOpenVerificationPage}
        data-testid="connector-oauth-device-open"
      >
        {t(($) => {
          return $.connectors.connectDialog.device.openPage;
        })}
      </Button>
      <p className="text-xs text-muted-foreground" role="status">
        {t(($) => {
          return $.connectors.connectDialog.device.waiting;
        })}
      </p>
    </div>
  );
}

function defaultDeviceAuthStartOptionValues(
  startOptions: readonly PublicConnectorCatalogStartOption[],
): Record<string, string> {
  return Object.fromEntries(
    startOptions.flatMap((option) => {
      return option.defaultValue === null
        ? []
        : ([[option.id, option.defaultValue]] as const);
    }),
  );
}

function deviceAuthStartOptionValue(
  values: Record<string, string>,
  name: string,
): string | undefined {
  return Object.hasOwn(values, name) ? values[name] : undefined;
}

function selectedDeviceAuthStartOptions(
  startOptions: readonly PublicConnectorCatalogStartOption[],
  values: Record<string, string>,
): ConnectorDeviceAuthStartOptions | undefined {
  if (startOptions.length === 0) {
    return undefined;
  }
  const selectedEntries = startOptions.flatMap((option) => {
    const value =
      deviceAuthStartOptionValue(values, option.id) ??
      option.defaultValue ??
      undefined;
    return value === undefined ? [] : ([[option.id, value]] as const);
  });
  return selectedEntries.length === 0
    ? undefined
    : Object.fromEntries(selectedEntries);
}

function deviceAuthStartOptionsFilled(
  startOptions: readonly PublicConnectorCatalogStartOption[],
  values: Record<string, string>,
): boolean {
  return startOptions.every((option) => {
    return (
      !option.required ||
      Boolean(
        deviceAuthStartOptionValue(values, option.id) ?? option.defaultValue,
      )
    );
  });
}

function OAuthDeviceAuthStartOptionsForm({
  connectorSlug,
  authMethod,
  startOptions,
  values,
  setValue,
}: {
  connectorSlug: ConnectorSlug;
  authMethod: ConnectorAuthMethodId;
  startOptions: readonly PublicConnectorCatalogStartOption[];
  values: Record<string, string>;
  setValue: (name: string, value: string) => void;
}) {
  const { t } = useTranslation();
  if (startOptions.length === 0) {
    return null;
  }

  return (
    <>
      {startOptions.map((option) => {
        const inputId = `connector-device-auth-option-${connectorSlug}-${authMethod}-${option.id}`;
        return (
          <div key={option.id} className="flex flex-col gap-1.5">
            <label
              htmlFor={inputId}
              className="text-sm font-medium text-foreground"
            >
              {option.label}
            </label>
            <Select
              items={option.options}
              value={
                deviceAuthStartOptionValue(values, option.id) ??
                option.defaultValue ??
                null
              }
              onValueChange={(value, details) => {
                if (
                  value === null ||
                  !option.options.some((choice) => {
                    return choice.value === value;
                  })
                ) {
                  details.cancel();
                  return;
                }
                setValue(option.id, value);
              }}
            >
              <SelectTrigger id={inputId} className="h-9">
                <SelectValue
                  placeholder={t(
                    ($) => {
                      return $.connectors.connectDialog.device.selectOption;
                    },
                    { option: option.label },
                  )}
                />
              </SelectTrigger>
              <SelectContent>
                {option.options.map((choice) => {
                  return (
                    <SelectItem key={choice.value} value={choice.value}>
                      {choice.label}
                    </SelectItem>
                  );
                })}
              </SelectContent>
            </Select>
          </div>
        );
      })}
    </>
  );
}

function OAuthDeviceAuthStartContent({
  connectorSlug,
  connectorLabel,
  authMethod,
  startOptions,
  values,
  message,
  starting,
  startOptionsFilled,
  setValue,
  onStart,
}: {
  connectorSlug: ConnectorSlug;
  connectorLabel: string;
  authMethod: ConnectorAuthMethodId;
  startOptions: readonly PublicConnectorCatalogStartOption[];
  values: Record<string, string>;
  message?: string;
  starting: boolean;
  startOptionsFilled: boolean;
  setValue: (name: string, value: string) => void;
  onStart: (event: unknown) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3">
      {message ? null : (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.connectDialog.device.intro;
          })}
        </p>
      )}
      <OAuthDeviceAuthStartOptionsForm
        connectorSlug={connectorSlug}
        authMethod={authMethod}
        startOptions={startOptions}
        values={values}
        setValue={setValue}
      />
      {message ? (
        <p className="text-sm text-destructive" role="alert">
          {message}
        </p>
      ) : null}
      <Button
        type="button"
        variant="outline"
        onClick={onStart}
        disabled={starting || !startOptionsFilled}
        className="w-full"
      >
        {starting
          ? t(($) => {
              return $.connectors.connectDialog.device.starting;
            })
          : t(
              ($) => {
                return $.connectors.connectDialog.device.connect;
              },
              { connector: connectorLabel },
            )}
      </Button>
    </div>
  );
}

function OAuthDeviceAuthConnectMethodContent(props: ConnectMethodContentProps) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const state = useGet(builtinConnectorOAuthDeviceAuthState$);
  const [operation, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthDeviceAuthAndContinue$,
  );
  const openVerificationPage = useSet(
    openBuiltinConnectorOAuthDeviceAuthVerificationPage$,
  );
  const setStartOptionValueCommand = useSet(
    setBuiltinConnectorOAuthDeviceAuthStartOptionValue$,
  );
  const startOptions =
    props.method.grantKind === "device-auth" ? props.method.startOptions : [];
  const connectorOAuthDeviceAuthStartOptionValuesFor = useGet(
    builtinConnectorOAuthDeviceAuthStartOptionValuesFor$,
  );
  const startOptionValues = connectorOAuthDeviceAuthStartOptionValuesFor(
    props.item.slug,
    props.authMethod,
  );
  const effectiveStartOptionValues = {
    ...defaultDeviceAuthStartOptionValues(startOptions),
    ...startOptionValues,
  };
  const startOptionsFilled = deviceAuthStartOptionsFilled(
    startOptions,
    effectiveStartOptionValues,
  );
  const setStartOptionValue = (name: string, value: string) => {
    setStartOptionValueCommand({
      connectorSlug: props.item.slug,
      authMethod: props.authMethod,
      name,
      value,
    });
  };
  const current = connectorOAuthDeviceAuthStateForMethod(
    state,
    props.item.slug,
    props.authMethod,
  );
  const starting =
    operation.state === "loading" && current?.status !== "pending";

  const start = onDomEventFn(async () => {
    await connect(
      {
        connectorSlug: props.item.slug,
        authMethod: props.authMethod,
        origin: props.origin,
        surface: "connect-modal",
        options: {
          connectorLabel: props.item.label,
          ...props.accountOptions,
        },
        startOptions: selectedDeviceAuthStartOptions(
          startOptions,
          effectiveStartOptionValues,
        ),
      },
      signal,
    );
  });

  if (starting) {
    return (
      <p role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.connectors.connectDialog.progress.connecting;
        })}
      </p>
    );
  }

  if (current?.status === "pending") {
    return (
      <OAuthDeviceAuthCodePanel
        state={current}
        onOpenVerificationPage={() => {
          openVerificationPage(props.item.slug, props.authMethod);
        }}
      />
    );
  }

  if (
    current?.status === "denied" ||
    current?.status === "expired" ||
    current?.status === "error"
  ) {
    return (
      <OAuthDeviceAuthStartContent
        connectorSlug={props.item.slug}
        connectorLabel={props.item.label}
        authMethod={props.authMethod}
        startOptions={startOptions}
        values={effectiveStartOptionValues}
        message={current.message}
        starting={starting}
        startOptionsFilled={startOptionsFilled}
        setValue={setStartOptionValue}
        onStart={start}
      />
    );
  }

  return (
    <OAuthDeviceAuthStartContent
      connectorSlug={props.item.slug}
      connectorLabel={props.item.label}
      authMethod={props.authMethod}
      startOptions={startOptions}
      values={effectiveStartOptionValues}
      message={
        operation.state === "hasError" ? String(operation.error) : undefined
      }
      starting={starting}
      startOptionsFilled={startOptionsFilled}
      setValue={setStartOptionValue}
      onStart={start}
    />
  );
}

type PendingConnectorExternalCodeState = Extract<
  BuiltinConnectorExternalCodeState,
  { readonly status: "pending" }
>;
type ExternalCodeButtonHandler = (event: unknown) => void;
type ExternalCodeSubmitHandler = (event: FormEvent<HTMLFormElement>) => void;

function ExternalCodeStartContent({
  connectorLabel,
  method,
  current,
  starting,
  onStart,
}: {
  connectorLabel: string;
  method: PublicConnectorCatalogAuthMethodDetail;
  current: BuiltinConnectorExternalCodeState | null;
  starting: boolean;
  onStart: ExternalCodeButtonHandler;
}) {
  const { t } = useTranslation();
  const terminalMessage =
    current?.status === "expired" || current?.status === "error"
      ? current.message
      : null;
  return (
    <div className="flex flex-col gap-3">
      {method.description && <ConnectorHelpText text={method.description} />}
      {terminalMessage ? (
        <p className="text-sm text-destructive" role="alert">
          {terminalMessage}
        </p>
      ) : null}
      <Button
        type="button"
        variant="outline"
        onClick={onStart}
        disabled={starting}
        className="w-full"
      >
        {starting
          ? t(($) => {
              return $.connectors.connectDialog.device.starting;
            })
          : t(
              ($) => {
                return $.connectors.connectDialog.external.start;
              },
              { connector: connectorLabel },
            )}
      </Button>
    </div>
  );
}

function ExternalCodePendingContent({
  connectorLabel,
  method,
  current,
  completing,
  onOpen,
  onCodeChange,
  onComplete,
}: {
  connectorLabel: string;
  method: PublicConnectorCatalogAuthMethodDetail;
  current: PendingConnectorExternalCodeState;
  completing: boolean;
  onOpen: ExternalCodeButtonHandler;
  onCodeChange: (code: string) => void;
  onComplete: ExternalCodeSubmitHandler;
}) {
  const { t } = useTranslation();
  return (
    <form className="flex flex-col gap-3" onSubmit={onComplete}>
      {method.description && <ConnectorHelpText text={method.description} />}
      {!method.description && (
        <p className="text-sm text-muted-foreground">
          {t(
            ($) => {
              return $.connectors.connectDialog.external.description;
            },
            { connector: connectorLabel },
          )}
        </p>
      )}
      <div className="flex items-center gap-2">
        <Button
          type="button"
          variant="outline"
          className="min-w-0 flex-1"
          onClick={onOpen}
        >
          {t(
            ($) => {
              return $.connectors.connectDialog.external.open;
            },
            { connector: connectorLabel },
          )}
        </Button>
        <CopyButton
          type="button"
          text={current.authorizationUrl}
          className="p-2 hover:bg-state-hover"
        />
      </div>
      <label className="sr-only" htmlFor="connector-external-code-input">
        {t(($) => {
          return $.connectors.connectDialog.external.code;
        })}
      </label>
      <Input
        id="connector-external-code-input"
        value={current.code}
        onChange={(event) => {
          onCodeChange(event.target.value);
        }}
        placeholder={t(($) => {
          return $.connectors.connectDialog.external.code;
        })}
        autoComplete="one-time-code"
        data-testid="connector-external-code-input"
      />
      {current.errorMessage && (
        <p className="text-xs text-destructive" role="alert">
          {current.errorMessage}
        </p>
      )}
      <Button
        type="submit"
        disabled={completing || current.code.trim().length === 0}
        className="w-full"
        data-testid="connector-external-code-complete"
      >
        {completing
          ? t(($) => {
              return $.connectors.actions.connecting;
            })
          : t(($) => {
              return $.connectors.connectDialog.external.complete;
            })}
      </Button>
    </form>
  );
}

function ExternalCodeConnectMethodContent(props: ConnectMethodContentProps) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const state = useGet(builtinConnectorExternalCodeState$);
  const [operation, connect] = useLoadableSet(
    connectBuiltinConnectorExternalCode$,
  );
  const [completion, completeConnection] = useLoadableSet(
    completeBuiltinConnectorExternalCodeAndContinue$,
  );
  const setCode = useSet(setBuiltinConnectorExternalCodeAuthorizationCode$);
  const openAuthorizationPage = useSet(
    openBuiltinConnectorExternalCodeAuthorizationPage$,
  );
  const current = connectorExternalCodeStateForMethod(
    state,
    props.item.slug,
    props.authMethod,
  );
  const starting = operation.state === "loading";

  const start = onDomEventFn(async () => {
    await connect(
      {
        connectorSlug: props.item.slug,
        authMethod: props.authMethod,
        ...props.accountOptions,
      },
      signal,
    );
  });

  const complete = onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    await completeConnection(
      {
        connectorSlug: props.item.slug,
        authMethod: props.authMethod,
        origin: props.origin,
        surface: "connect-modal",
        options: {
          connectorLabel: props.item.label,
          ...props.accountOptions,
        },
      },
      signal,
    );
  });

  if (
    starting ||
    (completion.state === "loading" && current?.status !== "pending")
  ) {
    return (
      <p role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.connectors.connectDialog.progress.connecting;
        })}
      </p>
    );
  }

  if (current?.status === "pending") {
    return (
      <>
        {completion.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {String(completion.error)}
          </p>
        )}
        <ExternalCodePendingContent
          connectorLabel={props.item.label}
          method={props.method}
          current={current}
          completing={completion.state === "loading"}
          onOpen={() => {
            openAuthorizationPage(props.item.slug, props.authMethod);
          }}
          onCodeChange={(code) => {
            setCode({
              connectorSlug: props.item.slug,
              authMethod: props.authMethod,
              code,
            });
          }}
          onComplete={complete}
        />
      </>
    );
  }

  return (
    <>
      {operation.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {String(operation.error)}
        </p>
      )}
      <ExternalCodeStartContent
        connectorLabel={props.item.label}
        method={props.method}
        current={current}
        starting={starting}
        onStart={start}
      />
    </>
  );
}

function NoAuthConnectMethodContent(props: ConnectMethodContentProps) {
  const [operation, connect] = useLoadableSet(
    connectBuiltinConnectorNoAuthAndContinue$,
  );
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const enable = onDomEventFn(async () => {
    await connect(
      {
        connectorSlug: props.item.slug,
        authMethod: props.authMethod,
        origin: props.origin,
        surface: "connect-modal",
        options: {
          connectorLabel: props.item.label,
          ...props.accountOptions,
        },
      },
      signal,
    );
  });

  return (
    <div className="flex flex-col gap-3">
      {operation.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {String(operation.error)}
        </p>
      )}
      {props.method.description && (
        <ConnectorHelpText text={props.method.description} />
      )}
      <Button
        type="button"
        variant="outline"
        onClick={enable}
        disabled={operation.state === "loading"}
        className="w-full"
      >
        {operation.state === "loading"
          ? t(($) => {
              return $.connectors.connectDialog.noAuth.enabling;
            })
          : t(
              ($) => {
                return $.connectors.connectDialog.noAuth.enable;
              },
              { connector: props.item.label },
            )}
      </Button>
    </div>
  );
}

function getConnectMethodContentComponent(
  method: PublicConnectorCatalogAuthMethodDetail,
): ConnectMethodContentComponent | null {
  switch (method.grantKind) {
    case "auth-code": {
      return OAuthAuthCodeConnectMethodContent;
    }
    case "automatic": {
      return OAuthAuthCodeConnectMethodContent;
    }
    case "openid-auth": {
      return OAuthAuthCodeConnectMethodContent;
    }
    case "device-auth": {
      return OAuthDeviceAuthConnectMethodContent;
    }
    case "external-code": {
      return ExternalCodeConnectMethodContent;
    }
    case "manual": {
      return ManualGrantConnectMethodContent;
    }
    case "none": {
      return NoAuthConnectMethodContent;
    }
    case "managed": {
      return null;
    }
  }
}

function getConnectEntries(
  item: PlatformConnectorCatalogStatusItem,
  accountMode: ConnectorAccountConnectMode | undefined,
  reconnectAuthMethod: ConnectorAuthMethodId | undefined,
): ConnectMethodContentEntry[] {
  const requiredAuthMethod =
    accountMode?.kind === "reconnect"
      ? accountMode.authMethod
      : reconnectAuthMethod;
  return item.authMethods.flatMap((method) => {
    if (requiredAuthMethod !== undefined && method.id !== requiredAuthMethod) {
      return [];
    }
    const authMethod = method.id;
    const Content = getConnectMethodContentComponent(method);
    return Content ? [{ authMethod, method, Content }] : [];
  });
}

// The catalog's display label carries its optional recommendation suffix.
const recommendationSuffix = /\s*\(recommended\)$/iu;

function isAccessTokenMethod(method: PublicConnectorCatalogAuthMethodDetail) {
  return (
    method.grantKind === "manual" &&
    method.manualFields.length === 1 &&
    /^(?:OAuth )?Access Token$/iu.test(
      method.label.replace(recommendationSuffix, ""),
    )
  );
}

function methodPresentation(
  connector: string,
  method: PublicConnectorCatalogAuthMethodDetail,
) {
  const label = method.label.replace(recommendationSuffix, "");
  const recommended = label !== method.label;
  if (method.grantKind === "auth-code" && method.id === "oauth") {
    return {
      label: i18n.t(
        ($) => {
          return $.connectors.connectDialog.methods.via;
        },
        { connector },
      ),
      heading: i18n.t(
        ($) => {
          return $.connectors.connectDialog.methods.authorizeOn;
        },
        { connector },
      ),
      Icon: AppWindow,
      recommended,
    };
  }
  if (isAccessTokenMethod(method)) {
    return {
      label: i18n.t(($) => {
        return $.connectors.connectDialog.methods.accessToken;
      }),
      heading: i18n.t(($) => {
        return $.connectors.connectDialog.methods.useToken;
      }),
      Icon: KeyRound,
      recommended,
    };
  }
  const icons = {
    manual: KeyRound,
    "device-auth": MonitorSmartphone,
    "external-code": SquareTerminal,
    "auth-code": AppWindow,
    "openid-auth": AppWindow,
    automatic: AppWindow,
    none: Plug,
    managed: Plug,
  };
  return { label, heading: label, Icon: icons[method.grantKind], recommended };
}

function ConnectMethodsContent({
  entries,
  ...props
}: ConnectModalContentProps & {
  entries: readonly ConnectMethodContentEntry[];
}) {
  const { t } = useTranslation();
  if (props.item.authMethods.length === 0) {
    return (
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.connectors.connectDialog.noMethod;
        })}
      </p>
    );
  }

  if (entries.length === 0) {
    return <UnavailableConnectMethodsContent />;
  }

  const [first] = entries;
  if (entries.length === 1) {
    return (
      <first.Content
        {...props}
        authMethod={first.authMethod}
        method={first.method}
      />
    );
  }

  const methods = entries.map((entry) => {
    return {
      ...entry,
      ...methodPresentation(props.item.label, entry.method),
    };
  });
  const preferred =
    methods.find((method) => {
      return method.recommended;
    }) ?? first;

  return (
    <Tabs
      key={props.item.slug}
      defaultValue={preferred.authMethod}
      className="min-w-0"
    >
      <TabsList
        activateOnFocus
        aria-label={t(($) => {
          return $.connectors.connectDialog.methods.label;
        })}
        className="flex h-auto w-full flex-wrap items-stretch border border-border bg-gray-50"
      >
        {methods.map(({ authMethod, label, Icon }) => {
          return (
            <TabsTrigger
              key={authMethod}
              value={authMethod}
              className="h-auto min-h-8 min-w-0 grow shrink basis-24 px-2 py-1 font-semibold whitespace-normal"
            >
              <Icon aria-hidden />
              <span className="min-w-0 wrap-anywhere">{label}</span>
            </TabsTrigger>
          );
        })}
      </TabsList>
      {methods.map(({ authMethod, method, heading, recommended, Content }) => {
        return (
          <TabsContent
            key={authMethod}
            value={authMethod}
            keepMounted
            className="mt-4"
          >
            <div className="flex flex-col gap-3">
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-sm font-semibold text-foreground">
                  {heading}
                </h3>
                {recommended && (
                  <Badge className="border-transparent bg-primary/15 text-xs font-medium text-brand-text">
                    {t(($) => {
                      return $.connectors.connectDialog.methods.recommended;
                    })}
                  </Badge>
                )}
              </div>
              <Content
                {...props}
                authMethod={authMethod}
                method={method}
                tabbed
              />
            </div>
          </TabsContent>
        );
      })}
    </Tabs>
  );
}

// ---------------------------------------------------------------------------
// Connect modal opened when configuring a connector.
// ---------------------------------------------------------------------------

export function ConnectModal({
  item,
  onClose,
  origin,
  accountLabel,
  accountOptions,
  accountMode,
  reconnectAuthMethod,
}: {
  item: PlatformConnectorCatalogStatusItem;
  onClose: () => void;
  /** Where the connection was started; it decides what follows and closes. */
  origin: ConnectorConnectOrigin;
  accountLabel?: string;
  accountOptions: ConnectorAccountMutationOptions;
  accountMode?: ConnectorAccountConnectMode;
  reconnectAuthMethod?: ConnectorAuthMethodId;
}) {
  const { t } = useTranslation();
  const entries = getConnectEntries(item, accountMode, reconnectAuthMethod);
  const title =
    accountLabel && accountLabel !== item.label
      ? `${item.label} · ${accountLabel}`
      : item.label;
  const clearConnectorOAuthDeviceAuth = useSet(
    clearBuiltinConnectorOAuthDeviceAuth$,
  );
  const clearConnectorExternalCode = useSet(clearBuiltinConnectorExternalCode$);
  const connectorOAuthDeviceAuthState = useGet(
    builtinConnectorOAuthDeviceAuthState$,
  );
  const connectorExternalCodeState = useGet(builtinConnectorExternalCodeState$);
  const cancelConnection = useSet(cancelBuiltinConnectorConnection$);

  const selectedConnectorSlug = item.slug;

  const connectFlowActive =
    connectorOAuthDeviceAuthFlowIsActive(
      connectorOAuthDeviceAuthState,
      selectedConnectorSlug,
    ) ||
    connectorExternalCodeFlowIsActive(
      connectorExternalCodeState,
      selectedConnectorSlug,
    );

  const cancel = () => {
    cancelConnection();
    clearConnectorOAuthDeviceAuth();
    clearConnectorExternalCode();
    onClose();
  };

  return (
    <Dialog
      open
      onOpenChange={(open, eventDetails) => {
        if (
          !open &&
          connectFlowActive &&
          eventDetails.reason === "outside-press"
        ) {
          eventDetails.cancel();
          return;
        }
        if (!open) {
          cancel();
        }
      }}
    >
      <DialogContent maxWidth="md" aria-describedby={undefined}>
        <DialogHeader>
          <div className="flex items-center gap-3">
            <div className="flex h-5 w-5 shrink-0 items-center justify-center">
              <ConnectorIcon icon={item.icon} size={20} />
            </div>
            <DialogTitle>
              {entries.length > 1
                ? t(
                    ($) => {
                      return $.connectors.card.connectAria;
                    },
                    { connector: title },
                  )
                : title}
            </DialogTitle>
          </div>
        </DialogHeader>

        {item.connection && !accountMode && (
          <p className="wrap-anywhere text-sm text-muted-foreground">
            {connectedStatusText(item)}
          </p>
        )}

        <div>
          <ConnectMethodsContent
            entries={entries}
            item={item}
            accountOptions={accountOptions}
            accountMode={accountMode}
            reconnectAuthMethod={reconnectAuthMethod}
            origin={origin}
          />
        </div>
        {item.slug === "mercury" ? (
          <MercuryDisclosure className="border-t border-border/50 pt-4" />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

// ---------------------------------------------------------------------------
// Connector card (shows Connect button when not connected)
// ---------------------------------------------------------------------------
