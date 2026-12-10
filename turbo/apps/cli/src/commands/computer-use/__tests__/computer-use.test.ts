import { describe, expect, it } from "vitest";
import { computerUseCommand } from "../index";

describe("computer-use CLI command", () => {
  it("registers shell and documents agent-desktop over okou remote", () => {
    const subNames = computerUseCommand.commands.map((command) => {
      return command.name();
    });
    expect(subNames).toEqual(["shell"]);

    let helpOutput = "";
    computerUseCommand.configureOutput({
      writeOut: (str) => {
        helpOutput += str;
      },
      writeErr: () => {},
    });
    computerUseCommand.outputHelp();

    expect(helpOutput).toContain("okou remote list --json");
    expect(helpOutput).toContain("agent-desktop");
    expect(helpOutput).toContain("okou remote exec");
    expect(helpOutput).toContain("okou remote download");
    expect(helpOutput).toContain("okou computer-use shell");
  });
});
