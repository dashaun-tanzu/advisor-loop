package dev.dashaun.advisorloop.process;

import java.util.List;

public class CommandFailedException extends RuntimeException {

	public CommandFailedException(List<String> argv, CommandResult result) {
		super("Command failed (exit " + result.exitCode() + "): " + String.join(" ", argv) + "\nstderr: "
				+ result.shortStderr());
	}

}
