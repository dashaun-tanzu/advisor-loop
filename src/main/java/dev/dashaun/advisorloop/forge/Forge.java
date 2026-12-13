package dev.dashaun.advisorloop.forge;

/** The code hosts advisor-loop knows how to drive. */
public enum Forge {

	GITHUB("PR"), GITLAB("MR");

	private final String changeRequestAbbrev;

	Forge(String changeRequestAbbrev) {
		this.changeRequestAbbrev = changeRequestAbbrev;
	}

	/** What this forge calls a proposed change: PR on GitHub, MR on GitLab. */
	public String changeRequestAbbrev() {
		return changeRequestAbbrev;
	}

}
