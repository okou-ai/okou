import { Option } from "commander";

// Old run instructions can outlive the CLI that produced them. Bind this
// hidden spelling to the same option so it never becomes a second target.
export class LegacyDeviceOption extends Option {
  constructor() {
    super("--connection-id <id>");
    this.hideHelp();
  }
  override attributeName() {
    return "deviceId";
  }
}
