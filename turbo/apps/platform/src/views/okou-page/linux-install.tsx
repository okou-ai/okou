import { Button, CopyButton } from "@okouai/ui";
import { SquareTerminal } from "lucide-react";
import { useTranslation } from "react-i18next";

const installCommand = "curl -fsSL https://node.okou.ai | sh";

export function LinuxInstall() {
  const { t } = useTranslation();
  const copy = t(($) => {
    return $.remoteDevices.copyCommand;
  });
  return (
    <div className="grid min-w-0 gap-2">
      <div className="flex flex-wrap items-center gap-2">
        <SquareTerminal size={18} aria-hidden />
        <h3 className="text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.linux;
          })}
        </h3>
        <CopyButton
          text={installCommand}
          aria-label={copy}
          className="ml-auto"
          render={(props) => {
            return (
              <Button {...props} variant="neutral" size="sm">
                {props.children}
                {copy}
              </Button>
            );
          }}
        />
      </div>
      <code
        dir="ltr"
        className="block overflow-x-auto rounded-lg bg-muted px-3 py-2.5 font-mono text-xs whitespace-nowrap select-all"
      >
        {installCommand}
      </code>
    </div>
  );
}
