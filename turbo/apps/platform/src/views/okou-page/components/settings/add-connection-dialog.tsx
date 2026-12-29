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
  cancelBuiltinConnectorConnection$,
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
import { reverificationPending$ } from "../../../../signals/reverification.ts";

import { ConnectorIcon } from "./connector-icons.tsx";
import { detach, onDomEventFn, Reason } from "../../../../signals/utils.ts";
import { ConnectorHelpText } from "./connector-help-text.tsx";
import { i18n } from "../../../../i18n/index.ts";
import type {
  ConnectorAccountConnectMode,
  ConnectorAccountMutationOptions,
} from "../../../../signals/okou-page/settings/connector-account-dialogs.ts";
import { ScopeReview } from "./scope-review-modal.tsx";
import { useConnectorAccountLabel } from "./use-connector-account-label.ts";
import { MercuryDisclosure } from "./mercury-disclosure.tsx";

// ---------------------------------------------------------------------------
// Connected status text helper
// ---------------------------------------------------------------------------

export function connectedStatusText(
  item: PlatformConnectorCatalogStatusItem,
): string {
  const connectionStatus = builtinConnectorCurrentConnectionStatus(item);
  const reconnectReason = item.connection?.reconnectReason;
  if (
    connectionStatus === "unavailable" ||
    reconnectReason === "configuration_invalid"
  ) {
    return i18n.t(($) => {
      return $.connectors.accounts.setupUnavailable;
    });
  }
  if (reconnectReason === "configuration_incomplete") {
    return i18n.t(($) => {
      return $.connectors.accounts.setupIncomplete;
    });
  }
  if (reconnectReason || connectionStatus === "reconnect-required") {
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
  const externalUsername = item.connection?.externalUsername;
  if (externalUsername) {
    return i18n.t(
      ($) => {
        return $.connectors.connectDialog.connectedAs;
      },
      {
        username: externalUsername.startsWith("arn:")
          ? externalUsername
          : `@${externalUsername}`,
      },
    );
  }
  return i18n.t(($) => {
    return $.connectors.card.connected;
  });
}

function ErrorAlert({
  message,
  compact,
}: {
  readonly message: string;
  readonly compact?: boolean;
}) {
  return (
    <p
      role="alert"
      className={
        compact ? "text-xs text-destructive" : "text-sm text-destructive"
      }
    >
      {message}
    </p>
  );
}

function ConnectingStatus() {
  const { t } = useTranslation();
  return (
    <p role="status" className="text-sm text-muted-foreground">
      {t(($) => {
        return $.connectors.connectDialog.progress.connecting;
      })}
    </p>
  );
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

type CodeFlow =
  BuiltinConnectorOAuthDeviceAuthState | BuiltinConnectorExternalCodeState;

function codeFlowIsActive(
  state: CodeFlow,
  connectorSlug: ConnectorSlug,
): boolean {
  return state.connectorSlug === connectorSlug && state.status === "pending";
}

function codeFlowForMethod<Flow extends Exclude<CodeFlow, { status: "idle" }>>(
  state: Flow | Extract<CodeFlow, { status: "idle" }>,
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
) {
  if (
    state.connectorSlug !== connectorSlug ||
    state.status === "idle" ||
    state.authMethod !== authMethod
  ) {
    return null;
  }
  return state;
}

// ---------------------------------------------------------------------------
// Manual grant form (shown inside connect modal)
// ---------------------------------------------------------------------------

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
  const fieldValues = useGet(builtinManualGrantFormValuesFor$)(
    connectorSlug,
    authMethod,
  );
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
          options: { connectorLabel, ...accountOptions },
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
        <p className="text-sm text-muted-foreground mac-window:select-text">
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
          <ConnectorHelpText className="mt-2" text={method.description} />
        </details>
      )}
      {operation.state === "hasError" && (
        <ErrorAlert message={String(operation.error)} />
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
        <p className="text-sm text-muted-foreground mac-window:select-text">
          {t(($) => {
            return $.connectors.connectDialog.methods.signIn;
          })}
        </p>
      )}
      {operation.state === "hasError" && (
        <ErrorAlert message={String(operation.error)} />
      )}
      {operation.state === "loading" && <ConnectingStatus />}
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
                  displayAccount:
                    accountMode?.kind === "reconnect"
                      ? accountMode.account
                      : (item.connection ?? undefined),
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
                { connector: item.label },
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
      <p className="text-sm text-muted-foreground mac-window:select-text">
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
              className="mt-1 break-all font-mono text-2xl font-semibold tracking-normal mac-window:select-all"
              data-testid="connector-oauth-device-code"
            >
              {state.approval.userCode}
            </p>
          </div>
          <CopyButton
            type="button"
            text={state.approval.userCode}
            className="-m-1 p-1.5 hover:bg-state-hover"
          />
        </div>
      </div>
      {state.errorMessage && (
        <ErrorAlert compact message={state.errorMessage} />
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

/** Only currently declared options may be displayed or sent. */
function selectedDeviceAuthStartOptions(
  startOptions: readonly PublicConnectorCatalogStartOption[],
  saved: Record<string, string>,
): Record<string, string> {
  return Object.fromEntries(
    startOptions.flatMap((option) => {
      const value =
        deviceAuthStartOptionValue(saved, option.id) ?? option.defaultValue;
      return value === null ? [] : ([[option.id, value]] as const);
    }),
  );
}

function deviceAuthStartOptionValue(
  values: Record<string, string>,
  name: string,
): string | undefined {
  return Object.hasOwn(values, name) ? values[name] : undefined;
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
              value={deviceAuthStartOptionValue(values, option.id) ?? null}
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
  const setStartOptionValue = useSet(
    setBuiltinConnectorOAuthDeviceAuthStartOptionValue$,
  );
  const startOptions =
    props.method.grantKind === "device-auth" ? props.method.startOptions : [];
  const startOptionValues = useGet(
    builtinConnectorOAuthDeviceAuthStartOptionValuesFor$,
  )(props.item.slug, props.authMethod);
  const current = codeFlowForMethod(state, props.item.slug, props.authMethod);

  if (operation.state === "loading" && current?.status !== "pending") {
    return <ConnectingStatus />;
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

  const effectiveStartOptionValues = selectedDeviceAuthStartOptions(
    startOptions,
    startOptionValues,
  );
  const startOptionsFilled = startOptions.every((option) => {
    return (
      !option.required ||
      Boolean(deviceAuthStartOptionValue(effectiveStartOptionValues, option.id))
    );
  });
  const message = current
    ? current.message
    : operation.state === "hasError"
      ? String(operation.error)
      : undefined;
  const start = onDomEventFn(async () => {
    await connect(
      {
        connectorSlug: props.item.slug,
        authMethod: props.authMethod,
        origin: props.origin,
        surface: "connect-modal",
        options: { connectorLabel: props.item.label, ...props.accountOptions },
        startOptions: effectiveStartOptionValues,
      },
      signal,
    );
  });

  return (
    <div className="flex flex-col gap-3">
      {!message && (
        <p className="text-sm text-muted-foreground mac-window:select-text">
          {t(($) => {
            return $.connectors.connectDialog.device.intro;
          })}
        </p>
      )}
      <OAuthDeviceAuthStartOptionsForm
        connectorSlug={props.item.slug}
        authMethod={props.authMethod}
        startOptions={startOptions}
        values={effectiveStartOptionValues}
        setValue={(name, value) => {
          setStartOptionValue({
            connectorSlug: props.item.slug,
            authMethod: props.authMethod,
            name,
            value,
          });
        }}
      />
      {message && <ErrorAlert message={message} />}
      <Button
        type="button"
        variant="outline"
        onClick={start}
        disabled={!startOptionsFilled}
        className="w-full"
      >
        {t(
          ($) => {
            return $.connectors.connectDialog.device.connect;
          },
          { connector: props.item.label },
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
  current: Extract<
    BuiltinConnectorExternalCodeState,
    { readonly status: "pending" }
  >;
  completing: boolean;
  onOpen: () => void;
  onCodeChange: (code: string) => void;
  onComplete: (event: FormEvent<HTMLFormElement>) => void;
}) {
  const { t } = useTranslation();
  return (
    <form className="flex flex-col gap-3" onSubmit={onComplete}>
      {method.description ? (
        <ConnectorHelpText text={method.description} />
      ) : (
        <p className="text-sm text-muted-foreground mac-window:select-text">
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
        <ErrorAlert compact message={current.errorMessage} />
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
  const current = codeFlowForMethod(state, props.item.slug, props.authMethod);

  if (
    operation.state === "loading" ||
    (completion.state === "loading" && current?.status !== "pending")
  ) {
    return <ConnectingStatus />;
  }

  if (current?.status === "pending") {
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
    return (
      <>
        {completion.state === "hasError" && (
          <ErrorAlert message={String(completion.error)} />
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

  return (
    <>
      {operation.state === "hasError" && (
        <ErrorAlert message={String(operation.error)} />
      )}
      <div className="flex flex-col gap-3">
        {props.method.description && (
          <ConnectorHelpText text={props.method.description} />
        )}
        {current?.message && <ErrorAlert message={current.message} />}
        <Button
          type="button"
          variant="outline"
          onClick={start}
          className="w-full"
        >
          {t(
            ($) => {
              return $.connectors.connectDialog.external.start;
            },
            { connector: props.item.label },
          )}
        </Button>
      </div>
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
        options: { connectorLabel: props.item.label, ...props.accountOptions },
      },
      signal,
    );
  });

  return (
    <div className="flex flex-col gap-3">
      {operation.state === "hasError" && (
        <ErrorAlert message={String(operation.error)} />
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

const CONNECT_METHOD_CONTENT = {
  "auth-code": OAuthAuthCodeConnectMethodContent,
  automatic: OAuthAuthCodeConnectMethodContent,
  "openid-auth": OAuthAuthCodeConnectMethodContent,
  "device-auth": OAuthDeviceAuthConnectMethodContent,
  "external-code": ExternalCodeConnectMethodContent,
  manual: ManualGrantConnectMethodContent,
  none: NoAuthConnectMethodContent,
  managed: null,
} as const satisfies Record<
  PublicConnectorCatalogAuthMethodDetail["grantKind"],
  ConnectMethodContentComponent | null
>;

const METHOD_ICONS = {
  manual: KeyRound,
  "device-auth": MonitorSmartphone,
  "external-code": SquareTerminal,
  "auth-code": AppWindow,
  "openid-auth": AppWindow,
  automatic: AppWindow,
  none: Plug,
  managed: Plug,
} as const satisfies Record<
  PublicConnectorCatalogAuthMethodDetail["grantKind"],
  typeof Plug
>;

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
    const Content = CONNECT_METHOD_CONTENT[method.grantKind];
    return Content ? [{ authMethod: method.id, method, Content }] : [];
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
  return {
    label,
    heading: label,
    Icon: METHOD_ICONS[method.grantKind],
    recommended,
  };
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
    return (
      <div className="rounded-md border border-dashed border-border bg-muted/30 p-3">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.connectors.connectDialog.unavailable.title;
          })}
        </p>
        <p className="mt-1 text-sm text-muted-foreground mac-window:select-text">
          {t(($) => {
            return $.connectors.connectDialog.unavailable.description;
          })}
        </p>
      </div>
    );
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

  const methods = entries
    .map((entry) => {
      return {
        ...entry,
        ...methodPresentation(props.item.label, entry.method),
      };
    })
    .sort((left, right) => {
      return Number(right.recommended) - Number(left.recommended);
    });

  return (
    <Tabs
      key={props.item.slug}
      defaultValue={methods[0].authMethod}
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
      {methods.map(({ authMethod, method, heading, Content }) => {
        return (
          <TabsContent
            key={authMethod}
            value={authMethod}
            keepMounted
            className="mt-4"
          >
            <div className="flex flex-col gap-3">
              <h3 className="text-sm font-semibold text-foreground">
                {heading}
              </h3>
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
  accountLabel: suppliedLabel,
  accountOptions,
  accountMode,
  reconnectAuthMethod: suppliedMethod,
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
  const label = useConnectorAccountLabel();
  const selected =
    accountOptions.account.intent === "reconnect" &&
    item.connection?.id === accountOptions.account.connectionId
      ? item.connection
      : null;
  const scopeDiff$ = selected ? item.scopeDiff$ : undefined;
  const accountLabel =
    suppliedLabel ?? (selected ? label(selected) : undefined);
  const reconnectAuthMethod = suppliedMethod ?? selected?.authMethod;
  const entries = getConnectEntries(item, accountMode, reconnectAuthMethod);
  const title =
    accountLabel && accountLabel !== item.label
      ? `${item.label} · ${accountLabel}`
      : item.label;
  const connectorOAuthDeviceAuthState = useGet(
    builtinConnectorOAuthDeviceAuthState$,
  );
  const connectorExternalCodeState = useGet(builtinConnectorExternalCodeState$);
  const cancelConnection = useSet(cancelBuiltinConnectorConnection$);
  const verifying = useGet(reverificationPending$);

  const methods = (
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
  );
  const selectedConnectorSlug = item.slug;

  const connectFlowActive =
    codeFlowIsActive(connectorOAuthDeviceAuthState, selectedConnectorSlug) ||
    codeFlowIsActive(connectorExternalCodeState, selectedConnectorSlug);

  const cancel = () => {
    cancelConnection(selectedConnectorSlug, onClose);
  };

  return (
    <Dialog
      open
      onOpenChange={(open, eventDetails) => {
        if (open) {
          return;
        }
        if (
          verifying ||
          (connectFlowActive && eventDetails.reason === "outside-press")
        ) {
          eventDetails.cancel();
          return;
        }
        cancel();
      }}
    >
      <DialogContent
        maxWidth="md"
        aria-describedby={undefined}
        hidden={verifying}
      >
        <DialogHeader>
          <div className="flex items-center gap-3">
            <div className="flex h-5 w-5 shrink-0 items-center justify-center">
              <ConnectorIcon icon={item.icon} size={20} />
            </div>
            <DialogTitle>
              {scopeDiff$
                ? t(
                    ($) => {
                      return $.connectors.permissions.scopeReview.title;
                    },
                    { connector: title },
                  )
                : entries.length > 1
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

        {item.connection && !accountMode && !item.scopeDiff$ && (
          <p className="wrap-anywhere text-sm text-muted-foreground">
            {connectedStatusText(item)}
          </p>
        )}

        {item.connectNotice === "google-security-warning" && (
          <p className="text-sm text-muted-foreground mac-window:select-text">
            {t(($) => {
              return $.connectors.accounts.googleWarning;
            })}
          </p>
        )}
        {scopeDiff$ ? (
          <ScopeReview diff$={scopeDiff$}>{methods}</ScopeReview>
        ) : (
          methods
        )}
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
