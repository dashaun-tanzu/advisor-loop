package dev.dashaun.advisorloop.pipeline;

import dev.dashaun.advisorloop.config.AdvisorProperties;
import dev.dashaun.advisorloop.forge.ForgeClient;
import dev.dashaun.advisorloop.forge.Target;
import dev.dashaun.advisorloop.forge.model.RepoSummary;
import dev.dashaun.advisorloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisorloop.ui.Activity;
import dev.dashaun.advisorloop.ui.ActivityReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Iterates every repository in one namespace: a GitHub organization or a GitLab group.
 */
@Component
public class NamespaceProcessor {

	private static final Logger log = LoggerFactory.getLogger(NamespaceProcessor.class);

	private static final int REPOSITORY_WORKERS = 2;

	private final RepoProcessor repoProcessor;

	private final AdvisorProperties props;

	private final ActivityReporter reporter;

	private final AdvisorTelemetry telemetry;

	public NamespaceProcessor(RepoProcessor repoProcessor, AdvisorProperties props, ActivityReporter reporter,
			AdvisorTelemetry telemetry) {
		this.repoProcessor = repoProcessor;
		this.props = props;
		this.reporter = reporter;
		this.telemetry = telemetry;
	}

	/**
	 * @param repoFilter when non-empty, only repositories whose full slug or bare name
	 * appears here are processed. Everything else is passed over in silence.
	 */
	public void process(ForgeClient forge, Target target, boolean dryRun, Set<String> repoFilter) {
		List<RepoSummary> repos;
		try {
			repos = forge.listRepos(target.namespace());
		}
		catch (Exception e) {
			log.warn("could not list repositories for {}", target, e);
			reporter.fail(target.namespace(), "list repos");
			return;
		}
		Set<String> scheduled = new HashSet<>();
		try (var workers = Executors.newFixedThreadPool(REPOSITORY_WORKERS)) {
			for (RepoSummary repo : repos) {
				if (!matches(repoFilter, repo.nameWithOwner()))
					continue;
				if (props.skipArchived() && repo.isArchived())
					continue;
				if (props.skipForks() && repo.isFork())
					continue;
				if (scheduled.add(repo.nameWithOwner())) {
					workers.submit(telemetry.propagate(() -> processRepository(forge, repo, dryRun))::get);
				}
			}
		}
	}

	private Void processRepository(ForgeClient forge, RepoSummary repo, boolean dryRun) {
		try {
			telemetry.observe("advisor.loop.repository", "forge", forge.forge().name().toLowerCase(Locale.ROOT), () -> {
				repoProcessor.process(forge, repo.nameWithOwner(), repo.defaultBranch(), dryRun);
				return "completed";
			}, outcome -> outcome);
		}
		catch (Exception e) {
			log.warn("unhandled failure on {}", repo.nameWithOwner(), e);
			reporter.fail(repo.nameWithOwner(), Activity.CLONE);
		}
		return null;
	}

	/**
	 * Accepts either the full {@code namespace/name} slug or just the repository name.
	 */
	static boolean matches(Set<String> filter, String slug) {
		if (filter == null || filter.isEmpty())
			return true;
		String bare = slug.substring(slug.lastIndexOf('/') + 1);
		for (String wanted : filter) {
			if (wanted.equalsIgnoreCase(slug) || wanted.equalsIgnoreCase(bare))
				return true;
		}
		return false;
	}

}
