# advisor-loop

A reference implementation of running [Tanzu Application Advisor](https://enterprise.spring.io/spring-application-advisor/)
at scale. It walks every repository in a set of GitHub organizations and GitLab groups **once**, runs
advisor 1.7.3 against each Maven or Gradle project, opens pull requests for what it finds, and stops.
Nothing daemonizes and nothing is scheduled — you run the pass again when you want another one.

The output is the whole user interface: `Org/Repo - activity - status`, one line per activity.

```
$ java -jar target/advisor-loop.jar --groups=dashaun-live

ORG/REPO                                             ACTIVITY             STATUS
---------------------------------------------------- -------------------- ------
dashaun-live/live.dashaun.service.config             upgrade-plan get     success
dashaun-live/live.dashaun.service.config             apply patch          success
dashaun-live/live.dashaun.service.config             patch MR             success
dashaun-live/live.dashaun.gateway.routing            upgrade-plan get     success
dashaun-live/live.dashaun.gateway.routing            apply patch          success
dashaun-live/live.dashaun.gateway.routing            patch MR             success
dashaun-live/live.dashaun.mvc.hello                  fresh MR             skip

11 success, 1 fail, 1 skip
```

A repository with no build file produces no lines at all. `fresh PR` / `fresh MR` means an existing
bot request of each kind is under 24 hours old, so the repository was skipped before Advisor ran.
When just one kind has a fresh request, that kind's `upgrade PR` or `patch PR` activity shows `skip`.
Statuses are `success`, `fail`, or `skip`.

## The loop

Advisor Loop processes up to two repositories concurrently within each namespace. Activity rows can
interleave across repositories.

```mermaid
flowchart TD
    START(["advisor-loop --orgs=... --groups=..."]) --> TGT["Resolve targets<br/>GitHub orgs + GitLab groups<br/>authenticate only the forges in this pass"]
    TGT --> LIST["List repositories<br/>gh repo list / glab api groups/:id/projects"]
    LIST --> MORE{"More repositories?"}

    MORE -->|no| SUM(["Print summary<br/>exit 0 clean / 1 had failures"])

    MORE -->|yes| PR{"Fresh upgrade AND patch requests?"}
    PR -->|yes| MORE
    PR -->|no| FRESH["Clone, or fetch + reset --hard + clean -fdx<br/>to the default branch"]
    FRESH --> GATE{"pom.xml or<br/>build.gradle[.kts]?"}
    GATE -->|no| MORE

    GATE -->|yes| STALE["Close stale requests and delete their branches<br/>for each kind without a fresh request"]
    STALE --> UPGRADE_CHECK{"Upgrade needed?"}
    UPGRADE_CHECK -->|yes| MAP[["Mapping loop<br/>see below"]]
    UPGRADE_CHECK -->|no| PATCH_CHECK
    MAP --> PLAN{"Upgrade plan?"}

    PLAN -->|yes| UP["branch advisorbot/upgrade-ts<br/>advisor upgrade-plan apply<br/>commit, push, open upgrade PR/MR"]
    PLAN -->|no| PATCH_CHECK
    UP --> PATCH_CHECK{"Patch needed?"}
    PATCH_CHECK -->|no| MORE
    PATCH_CHECK -->|yes| RESET["Reset to the default branch"]
    RESET --> PATCH["branch advisorbot/patch-ts<br/>advisor patch apply<br/>commit, push, open patch PR/MR"]
    PATCH --> MORE
```

A fresh upgrade request skips upgrade planning and application. A fresh patch request skips patching.
The staleness window applies separately to each kind. Both branches start at the default branch, so
an upgrade is never required to produce a patch.

## The mapping loop

Advisor reports missing mappings in `excludedProjects` in `upgrade-plan.json`. Advisor Loop runs
up to two `advisor mapping create` calls concurrently per repository, each in its own scratch
directory. It merges the results in report order and calls `upgrade-plan get` once to validate the
batch against a private snapshot. Other repositories keep using committed snapshots during validation.
If another batch publishes first, the pending batch is validated again against the new revision.

Empty upgrade plans and successful patch runs with an empty patch report and no Git changes are
cached for 30 minutes. The cache key includes the default-branch commit, Advisor version, and
mapping-store revision. Set `--advisor.no-op-cache-ttl=PT0S` to disable the cache.

Advisor generates build configuration during plan retrieval. When the same repository also needs
patching, Advisor Loop restores the configuration and input hashes after the reset if the checkout
commit and recorded inputs still match the default branch. Same-pass build-configuration
generations, reuses, rebuilds, and restores are counted in telemetry and logged to the workspace log.

```mermaid
flowchart TD
    GET["advisor upgrade-plan get"] --> OUT{"What came back?"}
    OUT -->|"No mappings left to attempt"| DONE["Use the plan if it has applicable upgrades"]
    OUT -->|"Untried coordinates"| CREATE["Generate and install mappings for the batch"]
    CREATE -->|"At least one installed"| GET
    CREATE -->|"None installed"| STOP["Continue to patching"]
    OUT -->|"Validation still names an installed coordinate<br/>or rejects the plan"| ROLL["Roll back the batch in reverse install order"]
    ROLL --> STOP
```

The first list sets the per-repository attempt budget. A failed creation does not stop the remaining
coordinates. If validation rejects the installed batch, rollback restores the previous mapping files.

Mappings live on the local filesystem at `.workspace/mappings` — there is no mappings git repo and no
mapping PRs. Advisor is pointed at that folder for every invocation, with `override` so these mappings
layer on top of the built-in ones rather than replacing them:

```
SPRING_ADVISOR_MAPPING_CUSTOM_0_FILEPATH=<abs>/.workspace/mappings
SPRING_ADVISOR_MAPPING_CUSTOM_0_MERGE_STRATEGY=override
```

Each file keeps a `slug`, the union of coordinates learned for it, and a deliberately **empty**
`rewrite` block, so advisor's own version graph and upgrade recipes survive:

```json
{ "slug": "spring-boot",
  "coordinates": [ "org.springframework.boot:spring-boot-grpc-server", "..." ],
  "rewrite": {} }
```

**The store is global.** Mappings apply to every repository on both forges, so one repository's turn
changes what every later repository sees — a GitLab project took its upgrade MR using mappings
generated entirely from GitHub repositories. That reach is the point, and the rollback path is the
guard on it.

`AGENTS.md` explains why the `rewrite` block must be empty, why a mapping is never keyed by anything
but its slug, and which projects this cannot help.

## Running

```sh
export JAVA_HOME=$(sdk home java 21.0.11-librca)
mvn package

java -jar target/advisor-loop.jar                     # namespaces from application.yml
java -jar target/advisor-loop.jar --orgs=foo,bar      # GitHub organizations
java -jar target/advisor-loop.jar --groups=x,y        # GitLab groups
java -jar target/advisor-loop.jar --orgs=a --groups=b # both forges in one pass
java -jar target/advisor-loop.jar --repos=one,two     # restrict to named repositories
java -jar target/advisor-loop.jar --staleness=1h      # recreate bot PRs older than 1h (default 24h)
java -jar target/advisor-loop.jar --dry-run           # clone and analyse, never push or open anything
```

`--repos` accepts either the bare repository name or the full `namespace/name` slug, case-insensitive,
and works on both forges. It is the way to inspect what the bot produces on one repository before
turning it loose on a whole namespace:

```sh
java -jar target/advisor-loop.jar --groups=my-group --repos=my-service --dry-run
```

Exit codes: `0` clean pass, `1` the pass completed with at least one failed activity, `2` the pass could not start (nothing configured to crawl, a forge CLI missing or unauthenticated, or another run holds the lock).

Prerequisites: `advisor` 1.7.3 and `git` on `PATH`, plus the CLI for each forge you target — `gh auth login` for GitHub, `glab auth login` for GitLab (verified against glab 1.114.0). Only the forges actually in the run are checked, so GitHub-only users never need `glab`.

## GitLab

GitLab support is symmetric with GitHub: same state machine, same `[AdvisorBot]` prefix, same 24-hour staleness rule. Merge requests are called MRs in the output, so you see `upgrade MR` and `patch MR` instead of `upgrade PR`.

```yaml
advisor:
  gitlab:
    groups: [my-group]        # or --groups=my-group
    host: gitlab.com          # set to your instance for self-hosted
    binary: glab
    include-subgroups: true   # descend into subgroups
```

Everything goes through `glab api` against GitLab's v4 REST API rather than the porcelain commands, because the porcelain output format varies between glab versions and some of it prompts interactively. Self-hosted instances work by setting `advisor.gitlab.host`; it is threaded through the clone URLs, the `glab --hostname` flag, and the git credential helper.

## Workspace layout

```
.workspace/
  .lock                  # single-instance guard
  .no-op-cache/          # short-lived cache for empty plans and no-op patch runs
  advisor-loop.log       # everything diagnostic, at DEBUG
  mappings/              # the local mapping store advisor reads
  .mapping-work/         # scratch dirs for mapping snapshots and `advisor mapping create`
  <org>/<repo>/          # one persistent clone per repository
```

Everything is relative to the working directory, so `.workspace` lands next to the jar you ran from.

Clones use HTTPS and delegate credentials to the forge's own CLI (`gh auth git-credential` or
`glab auth git-credential`), so a push works even on a machine set up only for SSH — set on the clone,
never in your global git config. Advisor's own droppings (`.advisor/`, `target/`, `build/`) are
registered in each clone's `.git/info/exclude` after every refresh, so they never reach a pull request.
That only covers *untracked* files: a repository that **commits** a generated file (seen in the wild
with `.git-versioned-pom.xml` from a git-versioning Maven extension) will see it rewritten by the build
and carried into the PR. The fix belongs in that repository's `.gitignore`.

## Configuration

All settings live under `advisor:` in `src/main/resources/application.yml` and can be overridden on the command line, e.g. `--advisor.staleness=PT6H`.

| Key | Default | Meaning |
| --- | --- | --- |
| `orgs` | `[dashaun-demo]` | GitHub organizations to crawl |
| `gitlab.groups` | `[]` | GitLab groups to crawl |
| `gitlab.host` | `gitlab.com` | GitLab instance, for self-hosted |
| `gitlab.include-subgroups` | `true` | Descend into GitLab subgroups |
| `gitlab.binary` | `glab` | GitLab CLI to shell out to |
| `github-host` | `github.com` | GitHub host used for clone URLs and credentials |
| `gh-binary` | `gh` | GitHub CLI to shell out to |
| `default-branch-fallback` | `main` | Used only when the forge does not report a default branch |
| `staleness` | `PT24H` | Age at which a bot PR is deleted and recreated. Override per run with `--staleness=1h` (plain or ISO-8601; `0s` forces every bot PR to be recreated) |
| `no-op-cache-ttl` | `PT30M` | Expiry window for cached empty upgrade plans and no-op patch runs (`PT0S` disables caching) |
| `workspace` | `${user.dir}/.workspace` | Root of all work |
| `bot-prefix` | `[AdvisorBot]` | Title prefix identifying this bot's PRs |
| `skip-archived` | `true` | Ignore archived repos |
| `skip-forks` | `false` | `dashaun-demo` is entirely forks, so forks are in scope |
| `mappings.merge-strategy` | `override` | Advisor merge strategy for the local store |
| `error-rules` | see yaml | Regexes mapping advisor error text to an action |

`error-rules` is the part most likely to need tuning: it turns advisor's error text into either `MISSING_MAPPING` (with the coordinate to generate) or `BAD_MAPPING` (roll back). New advisor phrasings can be handled by adding a regex, without touching code.

## Metrics and OpenTelemetry

Set `ADVISOR_OTEL_ENABLED=true` and point `OTEL_EXPORTER_OTLP_ENDPOINT` at an OTLP/HTTP
collector. Metrics and traces export on shutdown, including runs that finish between scheduled
exports.

```sh
ADVISOR_OTEL_ENABLED=true OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318 \
  java -jar target/advisor-loop.jar --dry-run --orgs=dashaun-demo
```

| Meter | Dimensions |
| --- | --- |
| `advisor.loop.pass` | Run duration by mode and outcome |
| `advisor.loop.repository` | Repository duration by forge and outcome |
| `advisor.loop.command` | Advisor command duration by command and classified outcome |
| `advisor.loop.activities` | Activity count by activity and outcome |
| `advisor.loop.no_op_cache` | No-op cache count by operation (`upgrade`, `patch`) and outcome (`hit`, `miss`, `store`) |
| `advisor.loop.build_config` | Build configuration count by command and status (`generated`, `rebuilt`, `reused`, `restored`, `restore_skipped`) |

Pass traces include repository and Advisor command spans, including mapping commands on worker
threads. Metrics and spans omit repository names, CLI arguments, and command output. Application
logs continue to go to the workspace log.

## Troubleshooting

The activity table owns the console, so there is no console logging at all. Everything diagnostic —
including the `git`/`gh`/`advisor` stderr behind any `fail` — goes to `.workspace/advisor-loop.log`
(override the path with `ADVISOR_LOOP_LOG`). When an activity reports `fail`, grep that file for the
repository name.

To retry, re-run the same namespace. The run skips the work covered by fresh bot requests and
retries either kind that still needs a request. Narrow the run with `--repos`.

**Pushes fail transiently.** Both forges have rejected a push once and then accepted the identical
push on the next pass with nothing changed in between — GitHub with a plain failure, GitLab with
`pre-receive hook declined`. There is no retry in the code today, so a transient failure costs that
repository its PR until the next pass. If you see a lone `patch PR fail` or `patch MR fail`, re-run
that repository before hunting for a cause:

```sh
java -jar target/advisor-loop.jar --groups=my-group --repos=the-one-that-failed
```

## Internals

`AGENTS.md` documents the architecture, the Advisor behaviour that this code is built
around, the design decisions that must not be undone, and which paths have actually been exercised
against real repositories.
