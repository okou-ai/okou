import { Option } from "commander";

// Old run instructions can outlive the CLI that produced them. Bind this
// hidden spelling to the same option until captured runs and old instructions
// drain. The alias never selects a second target.
export class LegacyDeviceOption extends Option {
  constructor() {
    super("--connection-id <id>");
    this.hideHelp();
  }
  override attributeName() {
    return "deviceId";
  }
}
