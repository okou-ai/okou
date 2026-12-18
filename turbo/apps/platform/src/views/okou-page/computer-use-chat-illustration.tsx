import {
  ArrowLeft,
  ArrowUp,
  ChevronDown,
  ChevronRight,
  Laptop,
  Mic,
  Plug,
  Plus,
  Search,
  Settings2,
} from "lucide-react";
import { useTranslation } from "react-i18next";

export function ComputerUseChatIllustration() {
  const { t } = useTranslation();
  return (
    <div
      role="img"
      aria-label={t(($) => {
        return $.chat.computerUse.setupSteps.chatDescription;
      })}
      className="flex w-full max-w-104 flex-col items-center text-sm text-foreground"
    >
      <div className="relative w-full max-w-80 rounded-xl border border-border bg-popover shadow-sm">
        <div className="flex items-center gap-3 px-3 py-1.5 font-semibold">
          <ArrowLeft size={16} className="text-muted-foreground" />
          {t(($) => {
            return $.remoteDevices.title;
          })}
        </div>
        <div className="mx-2.5 mb-2 flex items-center gap-2 rounded-lg border border-control-border px-2.5 py-1 text-muted-foreground">
          <Search size={16} />
          {t(($) => {
            return $.remoteDevices.find;
          })}
        </div>
        <div className="flex items-center gap-1.5 border-y border-divider px-2.5 py-1.5">
          <Laptop size={16} className="shrink-0 text-muted-foreground" />
          <div className="flex-1">
            {t(($) => {
              return $.chat.computerUse.setupSteps.thisMac;
            })}
            <div className="text-xs font-medium text-primary">
              {t(($) => {
                return $.remoteDesktop.title;
              })}
            </div>
          </div>
          <div className="flex min-h-8 max-w-[55%] items-center gap-1.5 rounded-lg border border-primary bg-background px-2 py-1 text-xs font-medium">
            {t(($) => {
              return $.remoteDevices.ask;
            })}
            <ChevronDown size={14} className="shrink-0" />
          </div>
        </div>
        <div className="flex items-center gap-2 px-3 py-2">
          <Settings2 size={16} className="text-muted-foreground" />
          {t(($) => {
            return $.remoteDevices.manage;
          })}
          <ChevronRight size={14} className="ml-auto text-muted-foreground" />
        </div>
      </div>
      <div className="-mt-12 flex w-full items-center gap-3 rounded-2xl border border-border bg-background px-3 pt-14 pb-2 text-muted-foreground">
        <Plus size={18} />
        <span className="grid size-8 place-items-center rounded-lg bg-state-hover text-foreground">
          <Plug size={18} />
        </span>
        <Mic size={18} className="ml-auto" />
        <span className="grid size-8 place-items-center rounded-lg bg-gray-200">
          <ArrowUp size={18} />
        </span>
      </div>
    </div>
  );
}
