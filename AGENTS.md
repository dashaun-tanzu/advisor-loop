# AGENTS.md

Technical guidance for coding agents (and humans reading the internals) working in this repository.
`README.md` is the user-facing document: what the tool does, how to run it, and what to configure.
This guide records observed Advisor behaviour, quirks in its output, and the decisions behind the
implementation.

## Commands

Targets Java 21 (`<java.version>21</java.version>`, Spring Boot 4.2.0); the machine default is 17.
`.sdkmanrc` pins the JDK, and `sdk env` puts it on `PATH` for the current shell. Exporting
`JAVA_HOME` alone does **not** change which `java` runs the jar.

```sh
sdk env install            # once per shell; reads .sdkmanrc
./mvnw package
./mvnw test

# Sources follow spring-javaformat, but the plugin is deliberately not in the pom, so a build
# never rewrites your tree. Apply it on demand with the fully-qualified coordinates:
./mvnw io.spring.javaformat:spring-javaformat-maven-plugin:0.0.48:apply
./mvnw io.spring.javaformat:spring-javaformat-maven-plugin:0.0.48:validate
./mvnw -Dtest=RepoProcessorTest test
./mvnw -Dtest=RepoProcessorTest#a_missing_mapping_is_generated_and_then_validated_by_a_second_upgrade_plan_get test

java -jar target/advisor-loop.jar --dry-run --orgs=dashaun-demo
java -jar target/advisor-loop.jar --groups=dashaun-live --dry-run
# --repos narrows a pass to named repositories (bare name or full slug, either forge)
java -jar target/advisor-loop.jar --groups=dashaun-live --repos=live.dashaun.mvc.hello
```

Exit codes: `0` clean, `1` pass completed with at least one failed activity, `2` pass could not start
(nothing to crawl, forge CLI missing or unauthenticated, lock held, or an exception escaped
`Pipeline.run`). `ExitCodeHolder` carries the code out of the `ApplicationRunner` to `main`.

Prereqs at runtime: `advisor` 1.7.3 and `git` on `PATH`, plus the CLI for each forge in the run
(`gh auth login` for GitHub, `glab auth login` for GitLab). Only forges actually targeted are checked.

## Architecture

A single pass over GitHub organizations and GitLab groups, driven by shelled-out CLIs (`gh`, `glab`,
`git`, `advisor`) behind one `CommandRunner`. Layering, innermost first:

1. `process/`: `CommandRunner` and its only impl `ProcessBuilderCommandRunner` (virtual-thread
   stdout/stderr pumps, 1 MiB output cap, `destroyForcibly` on the process and its descendants on
   timeout, default timeout `advisor.process.timeout-per-command` = 15 minutes). **Unlike the
   predecessor project, `run` takes an `env` map**; that is how Advisor is pointed at a mapping
   directory. Tests mock this layer or the typed clients above it.
2. `git/`, `forge/`, `github/`, `gitlab/`, `advisor/`: typed wrappers. `ForgeClient` is the whole
   contract the pipeline sees; nothing above it mentions GitHub or GitLab. `GhClient` parses
   `gh --json` with Jackson 3 (`tools.jackson`); `GlabClient` uses `glab api` against GitLab's v4
   REST API (never the porcelain, whose output format drifts between versions and can prompt).
   **glab inverts gh's field flags**: `-f/--raw-field` is the string form, `-F/--field` infers
   types. Always pass `--raw-field` so a title is never reinterpreted as a number or JSON.
   `AdvisorClient` is the only thing that reads `.advisor/errors/*` and Advisor's JSON reports and
   decides `AdvisorOutcome` (`OK`, `NO_UPGRADE_AVAILABLE`, `BLOCKED`, `ERRORED`).
   `AdvisorErrorClassifier` is config-driven by `advisor.error-rules` and emits a sealed `ErrorKind`.
   `AdvisorEnv` builds the mapping environment, per thread (see Concurrency).
3. `mapping/`: `MappingStore` (generate, install, merge, roll back) and `MappingSnapshots`
   (private copies of the store, published back only if the store has not moved). Local
   filesystem only. No git, no PRs.
4. `pipeline/`: `RepoProcessor` is the heart and takes a `ForgeClient` per repository.
   `NoOpCache` remembers verified no-op results. `NamespaceProcessor` lists one org/group, applies
   the `--repos`, archived, and fork filters, and runs repositories on a two-worker pool.
   `Pipeline` resolves `Target`s (forge + namespace), checks authentication only for the forges the
   pass touches, holds the `LockService` file lock (`<workspace>/.lock`), runs namespaces in order,
   and prints the summary.
5. `ui/`: `ActivityReporter` is the entire user interface. Its methods are `synchronized` because
   repository workers report concurrently.
6. `telemetry/`: `AdvisorTelemetry` wraps Micrometer `Observation`s (pass, repository, Advisor
   command) and counters (`advisor.loop.no_op_cache`, `advisor.loop.build_config`). Export is off
   unless `ADVISOR_OTEL_ENABLED=true`. Tags are low-cardinality only: never put a repository name,
   argument, path, or command output on a meter or span.

### The per-repo state machine (`RepoProcessor.process`)

```
preflight   skip before clone or fetch if both kinds have fresh [AdvisorBot] requests ("fresh PR/MR")
(a) gate    git ensureFresh (an empty repo is skipped silently), then skip silently unless
            pom.xml / build.gradle[.kts]
(b) PRs     a fresh request skips its own kind; for each other kind, close stale requests and
            delete their branches
(c) plan    no-op cache hit, or upgrade-plan get in a private mapping snapshot plus the mapping loop
(d) upgrade on a fresh snapshot: branch advisorbot/upgrade-<ts>, upgrade-plan apply, commit/push/PR
(e) patch   no-op cache hit, or: reset to default branch, restore matching build-config,
            branch advisorbot/patch-<ts>, patch apply, commit/push/PR
```

Steps (d) and (e) are independent: each branches off the default branch, so the PRs never stack, and
"no upgrade available" still allows a patch PR. `<ts>` is `yyyyMMdd-HHmmss` in UTC from the injected
`Clock`.

The fresh-request check uses the configured upgrade and patch branch prefixes. A fresh request
preserves other requests of its kind and leaves the other kind eligible. A stale cleanup failure
skips the affected kind to avoid opening a duplicate.

**No-op cache.** `NoOpCache` stores, under `<workspace>/.no-op-cache/`, one file per
repository + operation (`upgrade`, `patch`) holding a SHA-256 key of the default-branch commit,
`advisor --version`, the mapping-store revision, and the branch. A hit inside
`advisor.no-op-cache-ttl` (30 minutes) reports `skip` and skips that Advisor call. Only verified
no-ops are stored: an upgrade plan that is `NO_UPGRADE_AVAILABLE` with no missing mappings and no
mapping attempts, or a patch run whose report is empty and that left no Git changes. A blank commit,
version, or revision, or a TTL of zero, disables the cache for that call.

**Build configuration.** `BuildConfigArtifacts` captures `build-config.json` and
`inputs-hashes.json` (from `target/.advisor` or `build/.advisor`) along with the default-branch
commit after the plan step, and restores them after `git.resetTo` only when both the commit and the
recorded input hashes still match. `AdvisorClient` detects generation vs reuse from
`build-config.json` content fingerprints before and after each run and from Advisor 1.7.3 console
output. `RepoProcessor.BuildConfigTracker` counts first generation, same-pass rebuilds, reuses, and
restores via `advisor.loop.build_config` and the workspace log. `AdvisorClient.buildConfigGet` exists
but the pipeline never calls it; a test asserts that.

### Concurrency

- `NamespaceProcessor` runs up to **two repositories at once** per namespace
  (`REPOSITORY_WORKERS`). Namespaces run one after another.
- `MappingStore.generateBatch` runs up to **two `advisor mapping create` calls at once** per
  repository, each in its own `coordinate-*` scratch directory under `.mapping-work`. Results come
  back in coordinate order.
- **`AdvisorEnv` is thread-scoped.** `withMappings(dir, action)` sets a `ThreadLocal` mapping
  directory, so each worker can point Advisor at its own snapshot. Any new Advisor invocation in
  the pipeline must run inside `env.withMappings(...)` or it reads the committed store directly.
- Work submitted to another thread must be wrapped in `telemetry.propagate(...)` so its spans keep
  the parent observation.
- `MappingSnapshots.open` and `publish` are `synchronized`; that monitor is the "short lock" around
  comparing and writing the committed store.

### How Advisor reports a missing mapping

**Advisor 1.7.3 (what the code handles first).** `upgrade-plan get` writes
`target/.advisor/upgrade-plan.json` (or `build/.advisor/...`); `patch apply` writes
`patch-upgrade.json`. `AdvisorClient` deletes stale reports before each run so a report always
belongs to the current invocation, then requires `executionMetadata.exitCode` to equal the process
exit and `executionMetadata.status` to be present. Missing mappings are the `project` values in
`excludedProjects` that look like `groupId:artifactId`. Exit codes seen in reports:

| Exit | `status` | Outcome |
| --- | --- | --- |
| `0` | `SUCCEEDED` | `OK`, or `NO_UPGRADE_AVAILABLE` when `steps` / `patchUpgrades` is empty |
| `10` | `BLOCKED` | missing mappings: `OK` if there are steps, else `BLOCKED` |
| `50`, `60` | `BLOCKED` | blocked upgrades / excluded artifacts: `BLOCKED` |

1.7.3 can also exit `10` with a usable plan and warnings ("There are no upgrade mappings configured
for these transitive dependencies:"), or after a successful apply with "Warnings:". With no report,
`completedWithWarnings` recognises those console shapes so they are not treated as errors. A
`BLOCKED` plan reports `upgrade-plan get` as `skip`.

**A plan with steps never enters the mapping loop.** Observed 2026-12-13 on every `dashaun-demo`
Spring Cloud Netflix repo: 1.7.3 exited `10` with a plan (step 1 "java from 8 to 11") and listed
`eureka-core`, `eureka-client`, `netflix-eventbus`, and `commons-configuration` as unmapped
transitive dependencies. The loop generated mappings for them, and the resulting
coordinate-only mappings (with "Incomplete ... mappings: version 1.10.x does not exist" warnings)
made Advisor insert a new step 1 that upgrades the transitive `apache-commons-lang` and
`apache-commons-math`. Nothing in the POM declares them, so `upgrade-plan apply` reported
success, left no diff, and no upgrade PR was opened on any repo while patch PRs kept working.
`resolveUpgradePlan` now returns a plan that is `ok()` immediately; only `BLOCKED`,
`NO_UPGRADE_AVAILABLE`, or errored plans generate mappings.

**Advisor 1.6.7, observed 2026-08-19 (the console fallback).** With an unmappable dependency,
`upgrade-plan get` exited **0**, wrote **no** `.advisor/errors/` file, and printed this on stdout:

```
Please request your administrator to configure the projects of the following dependencies:
	- io.pivotal.spring.cloud:cloudfoundry-certificate-truster
		uses:
			- spring-framework
		blocking upgrades for:
			- spring-boot
In order to learn more about publishing upgrade mappings, visit https://...
No upgrade plans available - your project seems to be up to date.
```

Two traps live in that output, and the code survives both:

1. It is the **success** path, so `AdvisorRunResult.errored()` is false and `AdvisorErrorClassifier`
   never sees it. When a run produced no JSON report, `UnmappedDependencyScanner` reads the success
   output instead (marker: `advisor.unmapped-marker`). The `MISSING_MAPPING` error-rules were
   inherited from the predecessor and match text neither version has been seen to emit; they are
   kept only in case an error-path variant exists.
2. It ends with **"No upgrade plans available"**, so a repository blocked by a missing mapping is
   otherwise indistinguishable from one that is up to date. Coordinates are extracted before that
   phrase is believed, and a no-op is only cached when the report confirmed an empty
   `excludedProjects`.

Only bullets carrying a `groupId:artifactId` are coordinates; the nested `uses:` and
`blocking upgrades for:` bullets are bare project names and are skipped by construction. The JSON
path wins whenever a report exists (`the_mapping_loop_uses_json_coordinates_instead_of_console_coordinates`).

Also verified on 1.6.7: pointing `SPRING_ADVISOR_MAPPING_CUSTOM_0_FILEPATH` at an **empty** folder is
a hard error (`The mapping source is empty`, exit 1), which is why `AdvisorEnv` omits both variables
until the directory holds at least one `.json`. A broken mapping surfaces as
`Failed to load an additional upgrade mapping from '<path>'`, which the `BAD_MAPPING` rules match.

### The mapping loop (the subtle part)

The committed store is `<workspace>/mappings`. Advisor reads whichever directory `AdvisorEnv` names
for the current thread, through the environment:

```
SPRING_ADVISOR_MAPPING_CUSTOM_0_FILEPATH=<abs path to the folder>
SPRING_ADVISOR_MAPPING_CUSTOM_0_MERGE_STRATEGY=override
```

`override` is deliberate and set from the start: it layers our mappings on top of Advisor's built-in
ones rather than replacing them, which is what prevents a generated mapping from colliding with a
shipped one.

One round of `RepoProcessor.resolveUpgradePlan`:

1. `upgrade-plan get` runs against a private snapshot. Its missing coordinates (report first,
   console scan second, a single coordinate from a legacy error third) minus those already
   attempted form the batch.
2. `generateBatch` runs `mapping create` for the batch against the committed store.
3. `validateAndPublish` opens a fresh snapshot, installs the results in report order (several
   coordinates can merge into one file), and runs `upgrade-plan get` once to validate.
4. The batch is accepted unless validation still names an installed coordinate, or errors without
   naming a new coordinate. A rejected batch is rolled back in reverse install order, so overlapping
   backups restore the original files, and the repository continues to patching.
5. An accepted snapshot is published only if the committed store's revision (SHA-256 over file
   names, bytes, and the merge strategy) still equals the snapshot's base. Otherwise the batch is
   reinstalled and revalidated against the newer store, up to three times; after that the
   repository reports `mapping create fail` and skips the upgrade.

A failed creation leaves the remaining coordinates in the batch eligible. If no file in the batch
installs, the loop stops.

**Budget.** The first non-error list sets the attempt budget for the repository. Coordinates
discovered beyond that budget are left for the next pass. A legacy error contributes one coordinate
per round.

**What is stored is only the coordinates.** `advisor mapping create -c X` does not return a mapping
for X; it returns the whole project X belongs to, *as seen through X*. Ask about
`spring-boot-grpc-server` and you get the spring-boot project with just the coordinates that
co-occur with grpc-server and only the two versions that artifact has; ask via `spring-boot` and you
get twenty-two versions. One project produced thirty such files, every one of them containing
`org.springframework.boot:spring-boot`.

Three measurements against that real 65-file store decide the storage form:

- the generated `rewrite` graphs contain **zero recipes**, across every file. Recipes are what
  actually rewrite a POM, and Advisor ships them for projects it knows.
- keeping our `rewrite` therefore **destroys** those built-in recipes, because `override` replaces
  the block for that slug. The symptom is silent: the plan still reads correctly while
  `upgrade-plan apply` produces no diff and no pull request.
- the graphs also contradict each other. Of the twenty-two version keys shared across those thirty
  files, **none** agreed on their `requirements`, so there is no sound way to blend them.

So `MappingStore.asDelta` stores `slug` + the union of coordinates + an **empty** `rewrite`. The
block must be present (omitting it fails validation with `Failed to load the mapping source`) but
empty, leaving Advisor's own graph and recipes intact. What Advisor lacks is the coordinate list
(the Boot 4.x module split it does not yet enumerate), and that is exactly what we supply.

**Two approaches that were tried and are worse.** Do not reintroduce either:

- *Suffixing colliding slugs* (`spring-boot-1.json`, `-2`, ...). Advisor treats `slug` as project
  identity, so this fragmented spring-boot into 37 phantom projects; plans came back naming
  `spring-boot-28` instead of `spring-boot`, and apply produced nothing. Verified by A/B against an
  unrelated repo whose upgrade PR disappeared and returned once the store was rebuilt.
- *Overwriting on collision.* Each new mapping evicted the previous coordinate's coverage and the
  loop oscillated between clusters without accumulating.

`MappingStore.install` records the prior bytes of any file an addition overwrote (`MappingAddition`),
so `rollback` restores exactly rather than guessing. That matters because merging is destructive to
the previous content: without the backup, rolling back a merge would lose the coordinates the
earlier generation added.

### Known limitation: projects Advisor has never heard of

Storing coordinates without a version graph works for a project Advisor **already ships** a mapping
for: spring-boot keeps its built-in graph and recipes, and the upgrade applies. It does *not* work
for a project Advisor has no knowledge of at all: the coordinate is recognised, Advisor stops asking,
and a plan appears, but there is nothing to apply, so `upgrade PR` reports `skip`.

Observed on `dashaun-demo/logback-logstash-elastic-demo`, blocked by
`net.logstash.logback:logstash-logback-encoder`: a mapping of 1 coordinate and 0 versions.

This is not a regression (the repo had no upgrade before either), but it bounds what the mapping loop
can achieve. The untested refinement is to keep the generated `rewrite` when the slug is one Advisor
does *not* already ship, and empty it when it does: a new slug cannot clobber a built-in, since
`override` has nothing to replace. The hard part is detecting "Advisor already knows this project".
A collision with our own store is not the same signal, and the first `spring-boot.json` written has
no collision yet would still wipe the built-in recipes.

## Conventions and gotchas

- **Authoritative rule:** after any `advisor` invocation the contents of `<repo>/.advisor/errors/`
  decide `ERRORED`, **not** the exit code. Next comes the JSON report, if one exists. Only then the
  exit code: non-zero with no error file and no report synthesizes an error from stderr (or stdout),
  except exit `50`/`60` on plan commands (`BLOCKED`) and the exit-`10` warning shapes above.
  Implemented in `AdvisorClient.classifyOutcome`. The errors directory is cleared before each run.
- **Real error-file shape** (observed on 1.6.7): `.advisor/errors/<yyyyMMdd-HHmmssSSS>.log`, whose
  first line is `Application Advisor CLI Version: 1.6.7` followed by a Java stack trace whose
  message line reads `com.vmware.tanzu.spring.advisor.exceptions.ControlledException: <message>`
  (e.g. `Could not process project dependencies` when a project's dependencies do not resolve).
  `advisor.error-rules` are matched case-insensitively with DOTALL against the whole text, so a
  pattern only has to match the message, not the position. `ErrorKind.Other`'s summary takes the
  *first* line, which for these files is the version banner. That is fine today because the summary
  is never displayed, but do not start relying on it.
- **Advisor CLI commands (checked on 1.7.3):** Use `mapping create -c <coordinate>` to generate
  mappings; it writes into `<workdir>/.advisor/mappings/`. `upgrade-plan apply` applies the first
  step by default (the old `--step` flag is gone). Verify new subcommands with
  `advisor <cmd> --help` before coding them.
- **`advisor patch apply --push` is deliberately unused.** It would open its own PR via
  `GIT_TOKEN_FOR_PRS` and bypass the `[AdvisorBot]` title convention, so we commit and open PRs
  ourselves.
- **`.advisor/` is untracked repo-root junk.** Advisor writes `.advisor/` into the repository root
  and drives Maven/Gradle into `target/`/`build/`. Left alone, `git status --porcelain` reports
  `?? .advisor/`, which both makes `hasChanges()` true when Advisor changed nothing (an empty PR)
  and sweeps scratch files into `git add -A`. `GitClient.excludeBuildArtifacts` writes these paths
  into the clone's `.git/info/exclude` after every `ensureFresh`. Excludes affect only *untracked*
  files, so a repo that tracks `target/` still reports edits to it (see `GitClientTest`).
- **Credentials are per clone.** `GitClient.useForgeCredentials` sets
  `credential.https://<host>.helper` to `!gh auth git-credential` or `!glab auth git-credential` in
  the clone's config, never globally. Without it, reads of public repos succeed and only the push
  fails, with `could not read Username for 'https://...'`.
- **The UI is the contract.** `ActivityReporter` prints `Org/Repo - activity - status` and nothing
  else; activity names live in `ui/Activity`. `logback-spring.xml` deliberately declares **no
  console appender**, so nothing can interleave with the table. All logging goes to
  `${ADVISOR_LOOP_LOG:-.workspace/advisor-loop.log}`, relative to the working directory
  (`dev.dashaun.advisorloop` at DEBUG, everything else at WARN). That path does **not** follow
  `advisor.workspace`. Never add `System.out` outside the reporter, and never reintroduce
  `logging.level.*` to application.yml: Boot applies those on top of logback and would silence the
  file log. `Pipeline` writes its could-not-start reasons to stderr.
- **`skip-forks` defaults to `false`.** Every repo in `dashaun-demo` is a fork, so `true` silently
  empties the run.
- **Bot identity** is an exact title prefix match on `[AdvisorBot]`; a human PR with that prefix would
  be treated as the bot's. Branch prefixes (`advisorbot/upgrade-`, `advisorbot/patch-`) distinguish
  the two kinds of PRs for per-kind staleness handling.
- **`@SpringBootTest` runs the `ApplicationRunner`.** A context test with the real `advisor.orgs`
  would start a genuine, non-dry-run pass and open pull requests. `ApplicationContextTest` pins
  `advisor.orgs=` (empty), `advisor.dry-run=true`, and a throwaway `advisor.workspace`; keep all
  three on any new context test.
- **Failures must stay explainable.** `RepoProcessor` catches broadly so one repo cannot end the
  pass, and `NamespaceProcessor` catches anything that still escapes a repository (reported as
  `clone fail`). Every catch logs at WARN with the exception. Without that the table shows `fail`
  with no recoverable cause, which is how a real push failure went undiagnosed once.
- **A missing CLI is not an exception.** `ProcessBuilderCommandRunner` returns exit 127 when a
  binary cannot start, the way a shell does. It used to throw, which escaped the `ApplicationRunner`
  and, because there is no console appender, exited silently with code 1 and no message at all.
  The runner now also catches anything escaping `pipeline.run`, prints it to stderr, and exits 2.
- **GitLab identifiers**: an MR is addressed by its `iid` (per-project), never the global `id`, and
  project and branch paths are URL-encoded, so `advisorbot/patch-x` becomes `advisorbot%2Fpatch-x`.
- **Pushes fail transiently on both forges.** GitHub rejected one push outright and GitLab rejected
  one with `pre-receive hook declined`; both accepted the byte-identical push on the next pass with
  nothing changed in between. There is no retry in the code, so a transient failure costs that repo
  its PR until the next pass. Re-run with `--repos=<name>` before investigating a lone PR/MR failure.
  Adding a single push retry is the obvious improvement if this keeps happening.
- **A repo that commits a generated file will pollute its own PR.** Excludes only suppress
  *untracked* files, so a tracked-but-generated file (seen in the wild: `.git-versioned-pom.xml`
  from a git-versioning Maven extension) gets rewritten when Advisor runs the build and rides along
  into the PR. The bot's MR carried an unrelated `<version>0.0.1-SNAPSHOT</version>` to
  `<version><commit-sha></version>` hunk beside the real dependency bumps. Do not "fix" this by
  filtering tracked paths: that would also hide legitimate upgrade edits. The fix belongs in the
  offending repository's `.gitignore`.
- **`--staleness` is an alias.** `AdvisorLoopApplication.applyStalenessAlias` parses `1h`, `30m`,
  or `PT1H` and sets the `advisor.staleness` system property before Spring starts, so
  `--advisor.staleness` keeps working and application.yml stays the single default. An unparseable
  value is reported on stderr and ignored.
- **`Clock` is injected** so staleness, branch timestamps, and no-op cache ages are testable; pass
  `Clock.fixed(...)`.
- **Never hardcode `main`**: resolve via `ForgeClient.getDefaultBranch` with
  `advisor.default-branch-fallback` as last resort.
- **Everything is relative to the working directory**: `advisor.workspace` is `${user.dir}/.workspace`.

## What has actually been exercised

Worth knowing before trusting any path here, because the unit tests cover more than production has.
Last measured 2026-08-20 across `dashaun-demo` (GitHub) and `dashaun-live` (GitLab), on Advisor
1.6.7: 139 activities, 0 failures, 0 rollbacks, store grown to 83 mappings.

| Path | GitHub | GitLab |
| --- | --- | --- |
| list / clone / advisor / `patch apply` | proven | proven |
| push + open PR/MR | proven | proven |
| stale-PR delete and recreate | proven | proven |
| `upgrade-plan apply` → upgrade PR/MR | proven | proven |
| `mapping create` + validation | proven | proven |
| `mapping rollback` | **never triggered** | **never triggered** |
| Advisor 1.7.3 JSON reports, concurrent workers, snapshot publish/retry, no-op cache, build-config restore, OpenTelemetry export | not recorded | not recorded |

`mapping rollback` is the last untested path on either forge: no generated mapping has yet failed
validation, so neither the "Advisor asks for the coordinate again" branch nor the `BadMapping` branch
has run outside unit tests. The last row was added after the 2026-08-20 measurement (commit
`d2ba597` and the 1.7.3 migration before it) and is covered by unit tests only until a production
run is recorded here.

**The store is shared across forges, and everything depends on that.**
`dashaun-live/live.dashaun.service.config` took its upgrade MR with zero `mapping create` calls,
because 68 mappings generated from GitHub repos already covered it. Mappings are global state: one
repository's turn changes what every later repository sees, on either forge.

**The mapping loop unblocks upgrades that were previously invisible.** Three `dashaun-demo`
repositories had reported patch-only for every prior run; with mappings they produced upgrade PRs
(`xyz.gofastforever.account` needed 24 of them). Those upgrades always existed: Advisor was
reporting the blockage as "No upgrade plans available", which older code read as "nothing to do".

The one real Advisor error observed is `ControlledException: Could not process project dependencies`,
correctly classified as `Other`. The `MISSING_MAPPING` error-rules have still never matched anything,
because 1.6.7 reported missing mappings on the success path and 1.7.3 reports them in
`excludedProjects` (see above).

## Related

- `~/fun/dashaun-tanzu/spring-shell-advisor/`: the predecessor. Same domain, but a Spring Shell REPL
  that opened mapping *PRs* against a git repo and had no patch support. Useful for history only.
- `~/fun/dashaun-tanzu/advisor-mappings/`: the mapping git repo the predecessor used. This project
  deliberately does not touch it; mappings are local filesystem state.
- Patch/custom-upgrade docs (Advisor 1.6):
  https://techdocs.broadcom.com/us/en/vmware-tanzu/spring/application-advisor/1-6/app-advisor/custom-upgrades.html
