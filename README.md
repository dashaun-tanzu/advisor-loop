# advisor-loop

Run [Tanzu Application Advisor](https://enterprise.spring.io/spring-application-advisor/) across
every repository in your GitHub organizations and GitLab groups, in one pass.

For each Maven or Gradle project, advisor-loop runs Advisor 1.7.3, opens an upgrade pull request and
a patch pull request when there is work to do, prints one line per activity, and exits. It does not
run as a daemon and does not schedule itself. Run it again when you want another pass.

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

6 success, 0 fail, 1 skip
```

That table is the whole user interface. Diagnostics go to a log file (see
[Troubleshooting](#troubleshooting)).

## Quick start

You need:

- Java 21 (the version is pinned in `.sdkmanrc`)
- `advisor` 1.7.3 and `git` on `PATH`
- `gh`, authenticated with `gh auth login`, if you target GitHub
- `glab`, authenticated with `glab auth login`, if you target GitLab (verified with glab 1.114.0)

Only the forges in the current run are checked, so a GitHub-only setup never needs `glab`.

```sh
sdk env install
./mvnw package

# Try one repository without pushing anything
java -jar target/advisor-loop.jar --orgs=my-org --repos=my-service --dry-run
```

## Running

```sh
java -jar target/advisor-loop.jar                     # namespaces from application.yml
java -jar target/advisor-loop.jar --orgs=foo,bar      # GitHub organizations
java -jar target/advisor-loop.jar --groups=x,y        # GitLab groups
java -jar target/advisor-loop.jar --orgs=a --groups=b # both forges in one pass
java -jar target/advisor-loop.jar --repos=one,two     # only these repositories
java -jar target/advisor-loop.jar --staleness=1h      # recreate bot requests older than 1h (default 24h)
java -jar target/advisor-loop.jar --dry-run           # clone and analyse; never push or open anything
```

`--repos` takes a bare repository name or a full `namespace/name` slug, ignores case, and works on
both forges. Combine it with `--dry-run` to see what the bot would do to one repository before you
point it at a whole namespace.

| Exit code | Meaning |
| --- | --- |
| `0` | The pass finished with no failures |
| `1` | The pass finished, and at least one activity failed |
| `2` | The pass could not start: nothing configured to crawl, a forge CLI missing or unauthenticated, or another run holds the lock |

## Reading the output

Each row is `org/repo`, an activity, and a status of `success`, `fail`, or `skip`.

- A repository with no `pom.xml` or `build.gradle[.kts]` prints nothing.
- `fresh PR` or `fresh MR` with `skip` means the repository already has both an upgrade request and a
  patch request from the bot, each younger than the staleness window (24 hours by default). Advisor
  does not run.
- When only one kind of request is fresh, that kind's row (`upgrade PR` or `patch PR`) shows `skip`
  and the other kind runs as normal.

Up to two repositories in a namespace are processed at once, so rows from different repositories can
interleave.

GitLab merge requests are labelled `MR` and GitHub pull requests `PR`. The rest of this document says
"request" when it means either.

## How a pass works

A pass checks its prerequisites once, then works through each namespace in turn.

```mermaid
flowchart TD
    START(["advisor-loop"]) --> TGT["Resolve targets<br/>GitHub orgs + GitLab groups"]
    TGT --> AUTH{"Any targets, and every forge CLI<br/>in this pass authenticated?"}
    AUTH -->|no| EXIT2(["exit 2"])
    AUTH -->|yes| LOCK{"Workspace lock acquired?"}
    LOCK -->|no| EXIT2
    LOCK -->|yes| NS["Next namespace: list repositories,<br/>apply --repos, archived and fork filters"]
    NS --> REPOS[["Process each repository,<br/>two at a time"]]
    REPOS --> MORE{"More namespaces?"}
    MORE -->|yes| NS
    MORE -->|no| SUM(["Release the lock and print the summary<br/>exit 0 clean / 1 had failures"])
```

### One repository

Each repository has two independent tracks, upgrade and patch. A track is eligible when its kind
has no fresh bot request and any stale ones were closed successfully. New branches are named
`advisorbot/upgrade-<timestamp>` and `advisorbot/patch-<timestamp>`, and each starts from the default
branch.

```mermaid
flowchart TD
    R(["Repository"]) --> BOTH{"Fresh upgrade AND<br/>fresh patch request?"}
    BOTH -->|yes| SKIPALL(["fresh PR/MR skip<br/>Advisor never runs"])
    BOTH -->|no| CLONE["Clone, or fetch and reset<br/>to the default branch"]
    CLONE --> BUILD{"pom.xml or<br/>build.gradle[.kts]?"}
    BUILD -->|no| QUIET(["No output"])
    BUILD -->|yes| STALE["Close stale requests<br/>and delete their branches"]
    STALE --> U1

    subgraph UPGRADE ["Upgrade track"]
        U1{"Eligible, and not<br/>a cached no-op?"} -->|yes| MAP[["upgrade-plan get<br/>+ mapping loop"]]
        MAP --> UP{"Applicable plan?"}
        UP -->|yes| UA["upgrade-plan apply<br/>on a new branch,<br/>open upgrade PR/MR"]
    end

    subgraph PATCH ["Patch track"]
        P1{"Eligible, and not<br/>a cached no-op?"} -->|yes| PR["Reset to the default branch,<br/>restore build configuration"]
        PR --> PA["patch apply<br/>on a new branch,<br/>open patch PR/MR"]
    end

    U1 -->|no| P1
    UP -->|no| P1
    UA --> P1
    P1 -->|no| DONE(["Done"])
    PA --> DONE
```

Because both branches start from the default branch, the requests never stack and a repository can
get a patch without an upgrade. A repository that fails to clone reports `clone fail`; an empty repository
is skipped without output.

### The mapping loop

Advisor lists the dependencies it has no mapping for in `excludedProjects` in `upgrade-plan.json`.
advisor-loop generates mappings for them, then asks Advisor for the plan again to check that they
helped.

```mermaid
flowchart TD
    GET["advisor upgrade-plan get<br/>in a private snapshot"] --> OUT{"Untried missing coordinates<br/>within the budget?"}
    OUT -->|no| DONE(["Use the plan if it has applicable upgrades"])
    OUT -->|yes| CREATE["advisor mapping create<br/>two at a time"]
    CREATE --> INSTALL{"Any mapping installed<br/>in a fresh snapshot?"}
    INSTALL -->|no| STOP(["No upgrade; continue to patching"])
    INSTALL -->|yes| VAL["advisor upgrade-plan get<br/>to validate the batch"]
    VAL --> OK{"Plan no longer names<br/>the installed coordinates?"}
    OK -->|no| ROLL["Roll back the batch<br/>in reverse install order"]
    ROLL --> STOP
    OK -->|yes| PUB{"Store unchanged<br/>since the snapshot?"}
    PUB -->|yes| COMMIT["Publish to .workspace/mappings"]
    COMMIT --> OUT
    PUB -->|"no: revalidate, up to 3 times"| INSTALL
    PUB -->|"still changing"| FAIL(["mapping create fail<br/>no upgrade"])
```

- The first `excludedProjects` list sets how many mappings a repository may attempt.
- Up to two `advisor mapping create` calls run at once per repository, each in its own scratch
  directory. Results are merged in report order.
- One `upgrade-plan get` validates the whole batch against a private snapshot of the store. Other
  repositories keep reading the committed store in the meantime. If another batch is published first,
  the pending batch is validated again against the new revision.
- A failed creation does not stop the remaining coordinates. If validation rejects the batch, the
  previous mapping files are restored.

### The mapping store

Mappings live on the local filesystem in `.workspace/mappings`. There is no mappings Git repository
and there are no mapping pull requests. Every Advisor invocation reads the folder with the `override`
merge strategy, so these mappings layer on top of Advisor's built-in ones instead of replacing them:

```
SPRING_ADVISOR_MAPPING_CUSTOM_0_FILEPATH=<abs>/.workspace/mappings
SPRING_ADVISOR_MAPPING_CUSTOM_0_MERGE_STRATEGY=override
```

Each file holds a `slug`, every coordinate learned for it, and a deliberately **empty** `rewrite`
block, which keeps Advisor's own version graph and upgrade recipes in charge:

```json
{ "slug": "spring-boot",
  "coordinates": [ "org.springframework.boot:spring-boot-grpc-server", "..." ],
  "rewrite": {} }
```

**The store is global.** A mapping learned on one repository applies to every later repository on
both forges. In practice, a GitLab project got its upgrade MR from mappings generated entirely on
GitHub repositories. That reach is the point; rollback is what keeps a bad mapping from spreading.

`AGENTS.md` explains why `rewrite` must stay empty, why mappings are keyed only by slug, and which
projects this approach cannot help.

### Caching and reuse

- **No-op cache.** Empty upgrade plans, and patch runs that produce an empty report and no Git
  changes, are cached for 30 minutes. The key includes the default-branch commit, the Advisor
  version, and the mapping-store revision. Disable it with `--advisor.no-op-cache-ttl=PT0S`.
- **Build configuration.** Advisor generates build configuration while it retrieves the upgrade plan.
  When the same repository also needs a patch, advisor-loop restores that configuration and its input
  hashes after the reset, provided the commit and recorded inputs still match the default branch.
  Generations, reuses, rebuilds, and restores are counted in telemetry and written to the workspace
  log.

## GitLab

GitLab works the same way as GitHub: same flow, same `[AdvisorBot]` title prefix, same staleness
rule.

```yaml
advisor:
  gitlab:
    groups: [my-group]        # or --groups=my-group
    host: gitlab.com          # your instance, for self-hosted GitLab
    binary: glab
    include-subgroups: true   # descend into subgroups
```

All GitLab calls go through `glab api` against the v4 REST API. The porcelain commands are avoided
because their output changes between glab versions and some of them prompt interactively. For a
self-hosted instance, set `advisor.gitlab.host`; it is used for clone URLs, `glab --hostname`, and
the Git credential helper.

## Configuration

Settings live under `advisor:` in `src/main/resources/application.yml`. Override any of them on the
command line, for example `--advisor.staleness=PT6H`.

| Key | Default | Meaning |
| --- | --- | --- |
| **What to crawl** | | |
| `orgs` | `[dashaun-demo]` | GitHub organizations to crawl |
| `gitlab.groups` | `[]` | GitLab groups to crawl |
| `gitlab.include-subgroups` | `true` | Descend into GitLab subgroups |
| `skip-archived` | `true` | Ignore archived repositories |
| `skip-forks` | `false` | Ignore forked repositories. Off by default because `dashaun-demo` is entirely forks |
| `dry-run` | `false` | Clone and analyse, never push or open anything. Same as `--dry-run` |
| **Forges and tools** | | |
| `github-host` | `github.com` | GitHub host for clone URLs and credentials |
| `gh-binary` | `gh` | GitHub CLI to run |
| `gitlab.host` | `gitlab.com` | GitLab instance, for self-hosted |
| `gitlab.binary` | `glab` | GitLab CLI to run |
| `advisor-binary` | `advisor` | Advisor CLI to run |
| `git-binary` | `git` | Git executable to run |
| `process.timeout-per-command` | `PT15M` | Time limit for any single CLI call; the process and its children are killed when it runs out |
| `default-branch-fallback` | `main` | Used only when the forge reports no default branch |
| **Bot requests** | | |
| `staleness` | `PT24H` | Age at which a bot request is closed and recreated. `--staleness=1h` overrides it for one run (plain or ISO-8601; `0s` recreates every bot request) |
| `bot-prefix` | `[AdvisorBot]` | Title prefix that marks this bot's requests |
| `branches.upgrade-prefix` | `advisorbot/upgrade-` | Branch prefix for upgrade requests; a UTC timestamp is appended |
| `branches.patch-prefix` | `advisorbot/patch-` | Branch prefix for patch requests; a UTC timestamp is appended |
| `git.user-name` | `AdvisorBot` | Commit author name, set on each clone |
| `git.user-email` | `advisorbot@dashaun.dev` | Commit author email, set on each clone |
| **Workspace and mappings** | | |
| `workspace` | `${user.dir}/.workspace` | Root of all work |
| `mappings.dir-name` | `mappings` | Mapping store folder, inside `workspace` |
| `mappings.work-dir-name` | `.mapping-work` | Scratch folder for snapshots and `advisor mapping create`, inside `workspace` |
| `mappings.merge-strategy` | `override` | Advisor merge strategy for the local store |
| `no-op-cache-ttl` | `PT30M` | How long empty upgrade plans and no-op patch runs stay cached (`PT0S` disables) |
| **Reading Advisor output** | | |
| `unmapped-marker` | `configure the projects of the following dependencies` | Console phrase that introduces Advisor's list of unmapped dependencies, used when a run writes no JSON report |
| `error-rules` | see yaml | Regexes that map Advisor error text to an action |

`error-rules` is the setting most likely to need tuning. Each rule turns Advisor error text into
either `MISSING_MAPPING` (with the coordinate to generate) or `BAD_MAPPING` (roll back). When Advisor
words an error a new way, add a regex; no code change is needed.

## Workspace layout

```
.workspace/
  .lock                  # single-instance guard
  .no-op-cache/          # short-lived cache for empty plans and no-op patch runs
  advisor-loop.log       # all diagnostics, at DEBUG
  mappings/              # the local mapping store Advisor reads
  .mapping-work/         # scratch dirs for mapping snapshots and `advisor mapping create`
  <org>/<repo>/          # one persistent clone per repository
```

Paths are relative to the working directory, so `.workspace` is created wherever you run the jar.

Clones use HTTPS and get credentials from the forge CLI (`gh auth git-credential` or
`glab auth git-credential`), so pushes work even on a machine set up only for SSH. The helper is set
on each clone, never in your global Git config.

After every refresh, Advisor's generated files (`.advisor/`, `target/`, `build/`) are added to the
clone's `.git/info/exclude` so they never reach a pull request. That covers untracked files only. If
a repository **commits** a generated file, the build rewrites it and the change lands in the request.
This has happened with `.git-versioned-pom.xml` from a git-versioning Maven extension. The fix
belongs in that repository's `.gitignore`.

## Metrics and OpenTelemetry

Set `ADVISOR_OTEL_ENABLED=true` and point `OTEL_EXPORTER_OTLP_ENDPOINT` at an OTLP/HTTP collector.
Metrics and traces are flushed on shutdown, so short runs still export.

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

Traces contain a span per pass, per repository, and per Advisor command, including mapping commands
on worker threads. Metrics and spans never include repository names, CLI arguments, or command
output. Application logs still go to the workspace log.

## Troubleshooting

**Find out why something failed.** The activity table owns the console, so nothing else is printed.
Everything diagnostic, including the `git`, `gh`, and `advisor` stderr behind each `fail`, goes to
`.workspace/advisor-loop.log` (set `ADVISOR_LOOP_LOG` to move it). Search that file for the
repository name.

**Retry.** Run the same namespace again. Work covered by fresh bot requests is skipped, and any kind
that still needs a request is retried. Add `--repos` to narrow the run.

**A push failed once.** Both forges have rejected a push and then accepted the identical push on the
next pass: GitHub with a plain failure, GitLab with `pre-receive hook declined`. advisor-loop does
not retry pushes yet, so that repository waits for the next pass. Before you dig into a lone
`patch PR fail` or `patch MR fail`, re-run just that repository:

```sh
java -jar target/advisor-loop.jar --groups=my-group --repos=the-one-that-failed
```

## Internals

`AGENTS.md` covers the architecture, the Advisor behaviour this code is built around, design
decisions that must not be undone, and which paths have been exercised against real repositories.
