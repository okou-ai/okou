import type { FormEvent } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
  ToggleButton,
} from "@okouai/ui";

import { pageSignal$ } from "../../../../signals/page-signal.ts";
import {
  CONNECTOR_ACCOUNT_NAME_PRESETS,
  type ConnectorAccountNamePreset,
  closeConnectorAccountNamePrompt$,
  connectorAccountNamePromptValue$,
  saveConnectorAccountNamePrompt$,
  setConnectorAccountNamePromptValue$,
} from "../../../../signals/okou-page/settings/connector-account-dialogs.ts";
import { visibleConnectorAccountNamePrompt$ } from "../../../../signals/okou-page/settings/connector-account-name-prompt.ts";
import { detach, Reason } from "../../../../signals/utils.ts";

function presetLabel(t: TFunction, preset: ConnectorAccountNamePreset): string {
  switch (preset) {
    case "primary": {
      return t(($) => {
        return $.connectors.accounts.namePresets.primary;
      });
    }
    case "secondary": {
      return t(($) => {
        return $.connectors.accounts.namePresets.secondary;
      });
    }
    case "personal": {
      return t(($) => {
        return $.connectors.accounts.namePresets.personal;
      });
    }
    case "work": {
      return t(($) => {
        return $.connectors.accounts.namePresets.work;
      });
    }
    case "customer": {
      return t(($) => {
        return $.connectors.accounts.namePresets.customer;
      });
    }
    case "company": {
      return t(($) => {
        return $.connectors.accounts.namePresets.company;
      });
    }
  }
}

export function ConnectorAccountNameDialog() {
  const { t } = useTranslation();
  const prompt = useGet(visibleConnectorAccountNamePrompt$);
  const value = useGet(connectorAccountNamePromptValue$);
  const setValue = useSet(setConnectorAccountNamePromptValue$);
  const close = useSet(closeConnectorAccountNamePrompt$);
  const [renameLoadable, rename] = useLoadableSet(
    saveConnectorAccountNamePrompt$,
  );
  const signal = useGet(pageSignal$);

  if (!prompt) {
    return null;
  }

  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    detach(rename(signal), Reason.DomCallback);
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        return !open && close();
      }}
    >
      <DialogContent maxWidth="md">
        <form className="flex flex-col gap-5" onSubmit={submit}>
          <DialogHeader>
            <DialogTitle className="line-clamp-2 break-words pr-8 leading-snug">
              {t(
                ($) => {
                  return $.connectors.accounts.namePromptTitle;
                },
                { connector: prompt.connectorLabel },
              )}
            </DialogTitle>
            <DialogDescription>
              {t(($) => {
                return $.connectors.accounts.namePromptDescription;
              })}
            </DialogDescription>
          </DialogHeader>
          <div className="flex flex-col gap-2.5">
            <Input
              autoFocus
              aria-label={t(($) => {
                return $.connectors.accounts.accountName;
              })}
              value={value}
              onChange={(event) => {
                return setValue(event.target.value);
              }}
              maxLength={255}
            />
            <div className="flex flex-wrap gap-1.5">
              {CONNECTOR_ACCOUNT_NAME_PRESETS.map((preset) => {
                const label = presetLabel(t, preset);
                return (
                  <ToggleButton
                    key={preset}
                    selected={value.trim() === label}
                    layout="inline"
                    className="h-8 px-3 py-0"
                    onClick={() => {
                      setValue(label);
                    }}
                  >
                    {label}
                  </ToggleButton>
                );
              })}
            </div>
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={close}>
              {t(($) => {
                return $.connectors.accounts.skipName;
              })}
            </Button>
            <Button type="submit" disabled={renameLoadable.state === "loading"}>
              {t(($) => {
                return $.connectors.actions.save;
              })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
