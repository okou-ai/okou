import { ComputerCapacityDialog } from "../../../../queue-page/queue-panel.tsx";
import { CloudComputers } from "../../../cloud-computers.tsx";

export function ComputersSection() {
  return <CloudComputers surface="settings" action={ComputerCapacityDialog} />;
}
