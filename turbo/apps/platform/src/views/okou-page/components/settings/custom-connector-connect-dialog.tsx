import { ChevronRight } from "lucide-react";
import type { FormEvent } from "react";
import type { ActiveCustomReconnectAction } from "../../../../signals/chat-page/connector-action-block.ts";

import {
  isIntegrationManagedCustomConnector,
  customConnectorManagedStatusSchema,
} from "@okouai/api-contracts/validators/custom-connectors";
import type {
  CustomConnectorValueInput,
  CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  Button,
  Dialog,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { Input } from "@okouai/ui/components/ui/input";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import {
  connectorAccountSetup,
  connectorAccountSetupRef$,
} from "../../../../signals/okou-page/settings/connector-accounts.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";

import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { reverificationPending$ } from "../../../../signals/reverification.ts";
import {
  customConnectorConnectForm$,
  setCustomConnectorBasicAuthField$,
  setCustomConnectorConnectField$,
  type CustomConnectorBasicAuthDraft,
} from "../../../../signals/okou-page/settings/custom-connectors.ts";
import {
  cancelCustomConnectorConnectionFrom$,
  submitCustomConnectorConnectionAndContinue$,
  type CustomConnectorConnectOrigin,
} from "../../../../signals/okou-page/settings/connector-connect-continuation.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { CustomConnectorIcon } from "./custom-connector-icon.tsx";
import type {
  ConnectorAccountConnectMode,
  CustomConnectorAccountMutationOptions,
} from "../../../../signals/okou-page/settings/connector-account-dialogs.ts";

const BASIC_AUTH_SECRET_TEMPLATE_RE =
  /^Basic\s+\{\{\s*secrets\.([a-z][a-z0-9_]*)\s*\}\}$/iu;

function basicAuthSecretKeys(
  connector: CustomConnectorResponse,
): ReadonlySet<string> {
  const keys = new Set<string>();
  for (const injection of connector.headerInjections) {
    const match = BASIC_AUTH_SECRET_TEMPLATE_RE.exec(
      injection.valueTemplate.trim(),
    );
    const key = match?.[1];
    if (key) {
      keys.add(key);
    }
  }
  return keys;
}

function formValue(
  values: Readonly<Record<string, string>>,
  key: string,
): string {
  return Object.hasOwn(values, key) ? values[key] : "";
}

function basicAuthDraft(
  drafts: Readonly<Record<string, CustomConnectorBasicAuthDraft>>,
  key: string,
): CustomConnectorBasicAuthDraft | undefined {
  return Object.hasOwn(drafts, key) ? drafts[key] : undefined;
}

function hasInvalidBasicAuthDraft(
  connector: CustomConnectorResponse,
  drafts: Readonly<Record<string, CustomConnectorBasicAuthDraft>>,
): boolean {
  const secretKeys = basicAuthSecretKeys(connector);
  return connector.fields.some((field) => {
    return (
      field.kind === "secret" &&
      secretKeys.has(field.key) &&
      basicAuthDraft(drafts, field.key)?.username.includes(":") === true
    );
  });
}

function declaredValuesFromForm(
  connector: CustomConnectorResponse,
  values: Readonly<Record<string, string>>,
): readonly CustomConnectorValueInput[] {
  return connector.fields.flatMap((field): CustomConnectorValueInput[] => {
    const value = formValue(values, field.key).trim();
    return value.length > 0
      ? [{ key: field.key, kind: field.kind, value }]
      : [];
  });
}

function requiredFieldKeys(
  connector: CustomConnectorResponse,
): readonly string[] {
  return connector.fields.flatMap((field) => {
    return field.required ? [field.key] : [];
  });
}

function customConnectorValuesReady(
  connector: CustomConnectorResponse,
  values: readonly CustomConnectorValueInput[],
  mode: ConnectorAccountConnectMode | undefined,
  missingRequiredFields: readonly string[],
): boolean {
  const submittedKeys = new Set(
    values.map((value) => {
      return value.key;
    }),
  );
  const requiredKeys =
    mode?.kind === "add" ? requiredFieldKeys(connector) : missingRequiredFields;
  return requiredKeys.every((key) => {
    return submittedKeys.has(key);
  });
}

function BasicAuthHelper({
  fieldKey,
  inputPrefix,
  draft,
  setBasicAuthField,
}: {
  readonly fieldKey: string;
  readonly inputPrefix: string;
  readonly draft: CustomConnectorBasicAuthDraft | undefined;
  readonly setBasicAuthField: (args: {
    readonly key: string;
    readonly field: "username" | "password";
    readonly value: string;
  }) => void;
}) {
  const { t } = useTranslation();
  const username = draft?.username ?? "";
  const password = draft?.password ?? "";
  const hasInvalidColon = username.includes(":");
  const usernameId = `${inputPrefix}-basic-username`;
  const passwordId = `${inputPrefix}-basic-password`;

  return (
    <details className="group">
      <summary className="flex cursor-default list-none items-center gap-1.5 rounded-lg py-1 text-xs font-medium text-muted-foreground hover:text-foreground [&::-webkit-details-marker]:hidden">
        <ChevronRight
          size={14}
          className="shrink-0 transition-transform group-open:rotate-90"
        />
        <span>
          {t(($) => {
            return $.connectors.custom.connect.basicAuthToggle;
          })}
        </span>
      </summary>
      <div className="mt-2 flex flex-col gap-3 rounded-lg border border-border p-3">
        <p className="text-xs text-muted-foreground">
          {t(($) => {
            return $.connectors.custom.connect.basicAuthDescription;
          })}
        </p>
        <div className="grid gap-3 sm:grid-cols-2">
          <div className="flex flex-col gap-1.5">
            <label
              htmlFor={usernameId}
              className="text-xs font-medium text-foreground"
            >
              {t(($) => {
                return $.connectors.custom.connect.basicAuthUsername;
              })}
            </label>
            <Input
              id={usernameId}
              type="text"
              value={username}
              onChange={(event) => {
                setBasicAuthField({
                  key: fieldKey,
                  field: "username",
                  value: event.target.value,
                });
              }}
              autoComplete="off"
            />
          </div>
          <div className="flex flex-col gap-1.5">
            <label
              htmlFor={passwordId}
              className="text-xs font-medium text-foreground"
            >
              {t(($) => {
                return $.connectors.custom.connect.basicAuthPassword;
              })}
            </label>
            <Input
              id={passwordId}
              type="password"
              value={password}
              onChange={(event) => {
                setBasicAuthField({
                  key: fieldKey,
                  field: "password",
                  value: event.target.value,
                });
              }}
              autoComplete="off"
            />
          </div>
        </div>
        {hasInvalidColon && (
          <p role="alert" className="text-xs text-destructive">
            {t(($) => {
              return $.connectors.custom.connect.basicAuthUsernameColonError;
            })}
          </p>
        )}
      </div>
    </details>
  );
}

function CredentialFields({
  connector,
  configuredFieldKeys,
  values,
  basicAuth,
  setField,
}: {
  readonly connector: CustomConnectorResponse;
  readonly configuredFieldKeys: readonly string[];
  readonly values: Readonly<Record<string, string>>;
  readonly basicAuth: Readonly<Record<string, CustomConnectorBasicAuthDraft>>;
  readonly setField: (args: {
    readonly key: string;
    readonly value: string;
  }) => void;
}) {
  const { t } = useTranslation();
  const setBasicAuthField = useSet(setCustomConnectorBasicAuthField$);
  const configuredKeys = new Set(configuredFieldKeys);
  const basicSecretKeys = basicAuthSecretKeys(connector);
  return connector.fields.map((field, index) => {
    const inputId = `cc-connect-field-${index}`;
    const statusId = `${inputId}-status`;
    const descriptionId = field.description
      ? `${inputId}-description`
      : undefined;
    const configured = configuredKeys.has(field.key);
    const status = field.required
      ? t(($) => {
          return $.connectors.card.required;
        })
      : t(($) => {
          return $.connectors.card.optional;
        });
    const configuredStatus = configured
      ? t(($) => {
          return $.connectors.custom.connect.configured;
        })
      : null;

    return (
      <div key={field.key} className="flex flex-col gap-2">
        <div className="flex items-center justify-between gap-3">
          <label
            htmlFor={inputId}
            className="text-sm font-medium text-foreground"
          >
            {field.label}
          </label>
          <span id={statusId} className="text-xs text-muted-foreground">
            {status}
            {configuredStatus ? ` · ${configuredStatus}` : ""}
          </span>
        </div>
        {field.description && (
          <p id={descriptionId} className="text-xs text-muted-foreground">
            {field.description}
          </p>
        )}
        <Input
          id={inputId}
          name={`custom-connector-${connector.id}-${field.key}`}
          type={field.kind === "secret" ? "password" : "text"}
          value={formValue(values, field.key)}
          onChange={(event) => {
            setField({ key: field.key, value: event.target.value });
          }}
          autoComplete="off"
          aria-describedby={
            descriptionId ? `${descriptionId} ${statusId}` : statusId
          }
          autoFocus={index === 0}
        />
        {field.kind === "secret" && basicSecretKeys.has(field.key) && (
          <BasicAuthHelper
            fieldKey={field.key}
            inputPrefix={inputId}
            draft={basicAuthDraft(basicAuth, field.key)}
            setBasicAuthField={setBasicAuthField}
          />
        )}
      </div>
    );
  });
}

export function CustomReconnectDialog({
  action,
}: {
  readonly action: ActiveCustomReconnectAction;
}) {
  return (
    <CustomConnectorConnectDialog
      connector={action.connector}
      accountMode={{
        kind: "reconnect",
        connectionId: action.account.id,
        account: action.account,
      }}
      accountOptions={{
        account: { intent: "reconnect", connectionId: action.account.id },
      }}
      origin={{ kind: "chat-action" }}
    />
  );
}

interface CustomConnectorConnectDialogProps {
  readonly connector: CustomConnectorResponse;
  /** Where the connection was started; it decides what follows and closes. */
  readonly origin: CustomConnectorConnectOrigin;
  readonly accountOptions: CustomConnectorAccountMutationOptions;
  readonly accountMode?: ConnectorAccountConnectMode;
}

interface CustomConnectorSetupState {
  readonly setupAvailable: boolean;
  readonly missingRequiredFields: readonly string[];
  readonly configuredFieldKeys: readonly string[];
}

function CustomConnectorValuesConnectDialog(
  props: CustomConnectorConnectDialogProps,
) {
  const accounts = useLastLoadable(connectorAccountSetup.accounts$);
  const setupRef = useSet(connectorAccountSetupRef$);
  const account =
    props.accountMode?.kind === "reconnect"
      ? props.accountMode.account
      : props.accountMode?.kind === "add"
        ? undefined
        : accounts.state === "hasData"
          ? accounts.data.defaultConnection
          : undefined;
  const setup: CustomConnectorSetupState = {
    setupAvailable:
      props.accountMode !== undefined ||
      (accounts.state === "hasData" && accounts.data.available),
    missingRequiredFields:
      account?.missingRequiredFields ?? requiredFieldKeys(props.connector),
    configuredFieldKeys: account?.configuredFieldKeys ?? [],
  };
  return (
    <div
      ref={setupRef}
      data-account-setup-custom-id={
        props.accountMode ? undefined : props.connector.id
      }
    >
      <CustomConnectorConnectDialogContent {...props} {...setup} />
    </div>
  );
}

export function CustomConnectorConnectDialog(
  props: CustomConnectorConnectDialogProps,
) {
  const { connector } = props;
  if (isIntegrationManagedCustomConnector(connector)) {
    const status = customConnectorManagedStatusSchema.parse(connector);
    return (
      <CustomConnectorConnectDialogContent
        {...props}
        setupAvailable
        missingRequiredFields={status.missingRequiredFields}
        configuredFieldKeys={status.configuredFieldKeys}
      />
    );
  }
  if (connector.authMode === "oauth" || connector.authMode === "automatic") {
    // Authorization starts resolve the account in their command; no saved
    // field configuration is needed before opening the provider window.
    return (
      <CustomConnectorConnectDialogContent
        {...props}
        setupAvailable
        missingRequiredFields={[]}
        configuredFieldKeys={[]}
      />
    );
  }
  return <CustomConnectorValuesConnectDialog {...props} />;
}

function useConnectSubmitLabel(
  submitting: boolean,
  authorization: boolean,
  noAuth: boolean,
): string {
  const { t } = useTranslation();
  if (submitting) {
    return authorization || noAuth
      ? t(($) => {
          return $.connectors.custom.connect.connecting;
        })
      : t(($) => {
          return $.connectors.custom.connect.saving;
        });
  }
  if (authorization) {
    return t(($) => {
      return $.connectors.custom.connect.continue;
    });
  }
  return noAuth
    ? t(($) => {
        return $.connectors.custom.connect.connect;
      })
    : t(($) => {
        return $.connectors.custom.connect.save;
      });
}

function CustomConnectorConnectHeader({
  connector,
}: {
  readonly connector: CustomConnectorResponse;
}) {
  const { t } = useTranslation();
  const isSingleSecret =
    connector.authMode === "manual" &&
    connector.fields.length === 1 &&
    connector.fields[0]?.kind === "secret";
  return (
    <>
      <DialogHeader>
        <div className="flex items-center gap-3">
          <CustomConnectorIcon
            id={connector.id}
            iconDataUrl={connector.iconDataUrl}
            displayName={connector.displayName}
            size={20}
          />
          <DialogTitle>
            {t(
              ($) => {
                return $.connectors.custom.connect.title;
              },
              { connector: connector.displayName },
            )}
          </DialogTitle>
        </div>
      </DialogHeader>
      {isSingleSecret && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.custom.connect.description;
          })}
        </p>
      )}
    </>
  );
}

function CustomConnectorConnectDialogContent({
  connector,
  origin,
  accountOptions,
  accountMode,
  setupAvailable,
  missingRequiredFields,
  configuredFieldKeys,
}: CustomConnectorConnectDialogProps & CustomConnectorSetupState) {
  const { t } = useTranslation();
  const form = useGet(customConnectorConnectForm$);
  const verifying = useGet(reverificationPending$);
  const setField = useSet(setCustomConnectorConnectField$);
  const [connectionLoadable, submit] = useLoadableSet(
    submitCustomConnectorConnectionAndContinue$,
  );
  const submitting = connectionLoadable.state === "loading";
  const cancelConnection = useSet(cancelCustomConnectorConnectionFrom$);
  const signal = useGet(pageSignal$);
  const authorization =
    connector.authMode === "oauth" || connector.authMode === "automatic";
  const noAuth = connector.authMode === "none";
  const values = declaredValuesFromForm(connector, form.values);
  const hasRequiredValues = customConnectorValuesReady(
    connector,
    values,
    accountMode,
    missingRequiredFields,
  );
  const canSubmit =
    !submitting &&
    setupAvailable &&
    !hasInvalidBasicAuthDraft(connector, form.basicAuth) &&
    (authorization || (hasRequiredValues && (noAuth || values.length > 0)));
  const submitLabel = useConnectSubmitLabel(submitting, authorization, noAuth);
  const cancel = () => {
    cancelConnection(origin, signal);
  };
  const onSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!canSubmit) {
      return;
    }
    detach(
      submit({ connector, values, accountOptions, origin }, signal),
      Reason.DomCallback,
    );
  };

  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (open) {
          return;
        }
        if (verifying || (submitting && details.reason === "outside-press")) {
          details.cancel();
          return;
        }
        cancel();
      }}
    >
      <DialogContent
        maxWidth="md"
        aria-describedby={undefined}
        hidden={verifying}
        closeLabel={t(($) => {
          return $.connectors.actions.close;
        })}
      >
        <CustomConnectorConnectHeader connector={connector} />
        <div>
          {connectionLoadable.state === "hasError" && (
            <p role="alert" className="text-sm text-destructive">
              {String(connectionLoadable.error)}
            </p>
          )}
          <form
            autoComplete="off"
            className="flex flex-col gap-4"
            onSubmit={onSubmit}
          >
            {authorization ? (
              <p className="text-sm text-muted-foreground">
                {t(($) => {
                  return connector.authMode === "automatic"
                    ? $.connectors.custom.connect.continueWithAutomatic
                    : $.connectors.custom.connect.continueToProvider;
                })}
              </p>
            ) : (
              <CredentialFields
                connector={connector}
                configuredFieldKeys={configuredFieldKeys}
                values={form.values}
                basicAuth={form.basicAuth}
                setField={setField}
              />
            )}
            <DialogFooter>
              <Button
                type="button"
                variant="outline"
                onClick={cancel}
                disabled={submitting && !authorization}
              >
                {t(($) => {
                  return $.connectors.actions.cancel;
                })}
              </Button>
              <Button type="submit" disabled={!canSubmit}>
                {submitLabel}
              </Button>
            </DialogFooter>
          </form>
          {!setupAvailable && (
            <p role="alert" className="text-sm text-muted-foreground">
              {t(($) => {
                return $.connectors.accounts.setupUnavailable;
              })}
            </p>
          )}
        </div>
      </DialogContent>
    </Dialog>
  );
}
