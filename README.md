<!--
SPDX-FileCopyrightText: The krei Authors
SPDX-License-Identifier: CC0-1.0
-->

# krei

krei keeps files that many repositories share, such as a `LICENSE` or the absence of a retired config file, in line with rules written once. It reads the repositories from the inventory [aro](https://github.com/metio/aro) writes, compares each default branch with the rules, and proposes the difference as a pull request. It runs on [babashka](https://babashka.org) and calls `git` and, for pull requests on GitHub, `gh`.

## Commands

```shell
krei rules              # list the configured rules
krei list [REPO...]     # list the managed repositories
krei plan [REPO...]     # show what each repository needs to follow its rules
krei check [REPO...]    # like plan, exiting non-zero when a repository differs from a rule that is no warning
krei sync [REPO...]     # commit the changes onto a branch, push it and open a pull request
krei apply DIR REPO     # write the changes of one repository into the working tree DIR
```

`REPO` is a glob over repository names or `host/path` ids, such as `aro` or `github.com/metio/*`. Without one, every managed repository is used, and a `REPO` that matches none is an error. The config is read from `$XDG_CONFIG_HOME/krei/config.edn` unless `--config` names another file. `--jobs N` lets `plan`, `check` and `sync` work on up to N repositories at once, one by default; each line of output still names its repository, and the exit code covers all of them. Options may stand before or after the command and its arguments, an option given twice is refused, and `--` ends the options. `krei --help` lists the commands and options.

Each command works on a clone below `$XDG_CACHE_HOME/krei/<host>/<path>`, fetched and reset to the default branch on every run, so local clones elsewhere are never touched. `krei sync` commits onto the branch `krei/sync`, started from the default branch, and force-pushes it. When the branch on the remote already holds the same files, nothing is pushed. A repository whose remote holds no branch at all, as one just created on a forge, has no default branch for a pull request or merge queue to start from: `plan` and `check` report the files its rules create, and `sync` pushes them as the first commit of the default branch the inventory names, without `--force`, so a branch someone pushed in the meantime is never replaced. A remote that holds branches but not the default one is an error. On `github.com` it then opens a pull request from that branch into the default branch unless one is open already, where a pull request from a fork whose branch has the same name does not count; on other hosts, or when `gh` fails, for example because it is not logged in, it pushes the branch and leaves the pull request to you, naming the reason `gh` gave. A `gh` call that takes longer than two minutes is stopped and counts as such a failure. `git` runs without a deadline, since a first clone of a large repository can take as long as it takes, with stdin closed and without prompts, so it never waits for input: no terminal or askpass prompt, no editor or pager, and ssh in batch mode unless `GIT_SSH`, `GIT_SSH_COMMAND` or `core.sshCommand` chooses how git runs ssh. A repository is cloned from its `url` in the inventory, else from `host:path` over ssh; a local path, a `file://`, `http://` or `git://` URL and a URL naming a remote helper such as `ext::` are refused, and so is a branch name starting with `-`. Commits are signed off and follow your git config, including commit signing.

`krei apply` writes into a working tree of your own instead, reading the facts from it, and leaves everything else in it as it is. Every file it writes, there and in the cache, is written to a temporary file beside it and renamed into place, so the path holds either the old or the new file at any moment; a symbolic link at the path is replaced, never written through, and a regular file keeps its mode. krei neither reads nor writes a file through a symbolically linked directory, even one pointing inside the repository, and creates missing directories without passing through one. Output that names a file or repeats an error is printed on one line, with escape sequences removed and invisible characters written as `\uXXXX`. Use it when a change needs edits of its own beside the rule output, such as a `pom.xml` moving to a new parent in the same commit that replaces the workflows depending on the old one.

## Configuration

```clojure
{:inventory "~/.local/state/aro/inventory.edn"
 :include ["github.com/metio/*"]
 :exclude ["github.com/metio/scratchpad"]
 :archived false
 :forks false
 :rules [:license :citation :authors :mailmap :security :code-of-conduct :contributing
         :no-health-files :editorconfig :ci-commands]
 :levels {:ci-commands :warning}
 :rule-dirs ["~/.config/krei/rules"]
 :facts {"*" {:authors [{:given-names "Ada" :family-names "Lovelace" :email "ada@example.org"
                         :old-emails ["ada@old.example.org"]}]
              :security-email "security@example.org"
              :conduct-email "conduct@example.org"}
         "github.com/metio/*" {:health-files-from "github.com/metio/.github"}
         "github.com/metio/.github" {:health-files-from nil :copyright "The metio Authors"
                                     :skip [:citation :authors :mailmap]}
         "github.com/metio/legacy" {:skip [:editorconfig]}
         "github.com/metio/aro" {:license "0BSD" :keywords ["git" "tmux"]}}
 :branch "krei/sync"
 :message "chore: align repository files with krei rules"
 :signoff true}
```

Every key is optional. Without them krei manages every repository of the inventory at `$XDG_STATE_HOME/aro/inventory.edn` with the `license` rule, reads rules from `$XDG_CONFIG_HOME/krei/rules`, and uses the branch, message and sign-off shown above. `:include` and `:exclude` take the same globs as `REPO`. Archived repositories and forks are left alone unless `:archived` or `:forks` is true.

`:levels` says how a breach of a rule counts: `:error`, the default, or `:warning`. It takes only rules `:rules` names, and a rule that writes files is always an error, since a file change is either proposed or not. A `:level` in a rule file has no effect.

| Output | Meaning | Exit code of `check` |
|---|---|---|
| `[DRIFT]` | a file to change, or a breach of a rule at `:error` | 1 |
| `[WARN]` | a breach of a rule at `:warning` | 0 |
| `[SKIP]` | the rules a repository is exempt from | 0 |

`plan` prints the same lines and exits with 0. `sync` prints `[DRIFT]` and `[WARN]` for the breaches it leaves to be fixed by hand. A repository that krei fails on is an `[ERROR]`, which makes every command exit with 1.

The XDG variables follow the XDG Base Directory Specification: one that is unset, empty or a relative path is ignored, and its default below the home directory applies. The home directory is `$HOME` when that is an absolute path, else the one the password database names; `~` and `~/…` at the start of `:inventory`, `:cache` and each of `:rule-dirs` expand to it.

The config file holds one EDN map of at most 1 MiB, nesting at most 64 levels, without tagged literals such as `#inst`; anything else is an error. A missing file, a symbolic link to nothing and a file holding no form (empty, blank or only comments) all mean the defaults. A rule file holds one map of at most 64 KiB, and a repository's `.krei.edn` at most one map of at most 64 KiB, or only comments. krei reads `.krei.edn` only as a regular file of the checkout: a symbolic link at that path is an error, even one pointing inside the repository. krei reads the inventory through [briko](https://github.com/metio/briko), which shares its format with aro: at most 8 MiB, and a record that lacks a key aro writes or holds a value of the wrong type is an error that names it rather than a repository silently left out.

## Facts

A rule reads what krei knows about a repository from its facts. Later sources override earlier ones:

1. the inventory record: `:host`, `:path`, `:name`, `:namespace`, `:default-branch`, `:archived`, `:fork`, `:topics`, and `:properties`, the custom properties of a GitHub repository, plus `:bootstrap`, true while the remote holds no branch;
2. facts read from the checkout: `:licenses` lists the identifiers of the files in `LICENSES/`, and `:license` is the only one, unset when there are several or none; while `:bootstrap` holds and no source names `:licenses`, it is the `:license` the config or `.krei.edn` states, so `license-texts` writes that text and `license` copies it from there; the facts in the table below are true when one of their files is present;
3. `:facts` under `"*"`;
4. `:facts` under custom properties, from those naming the fewest to those naming the most;
5. `:facts` under glob patterns, from the least to the most specific;
6. `:facts` under the exact repository id;
7. the repository's own `.krei.edn`, a map of facts kept next to the files they shape.

A key of `:facts` that is a map selects repositories by their custom properties: `{:lifecycle "maintenance"} {:release {:cadence :quarterly}}` applies to every repository whose `lifecycle` is `maintenance`, and a multi-select property holds when one of its values is the one named. A rule or template reads the properties themselves as `{{properties.lifecycle}}`.

Maps merge key by key, so `{:typos {:words ["edn"]}}` under `"*"` and `{:typos {:exclude ["vendor/"]}}` for one repository give that repository both; any other value replaces the one before it.

| Fact | Files |
|---|---|
| `:go` | `go.mod` |
| `:maven` | `pom.xml` |
| `:cargo` | `Cargo.toml` |
| `:npm` | `package.json` |
| `:babashka` | `bb.edn` |
| `:clojure` | `deps.edn` |
| `:breto` | `.breto.edn` |
| `:container` | `Dockerfile`, `Containerfile` |
| `:helm` | `Chart.yaml`, `charts/*/Chart.yaml` |
| `:hugo` | `docs/hugo.toml`, `docs/hugo.yaml`, `docs/config.toml`, `docs/config.yaml` |
| `:nix` | `flake.nix`, `shell.nix` |
| `:terraform` | a `.tf` file anywhere in the repository |
| `:terraform-provider` | `terraform-registry-manifest.json` |
| `:reuse-toml` | `REUSE.toml` |
| `:reuse-workflow` | `.github/workflows/reuse.yml` |
| `:vale` | `.vale.ini` |

Derived facts fill in whatever none of these set: `:title` is the `:name`, `:copyright` is `The <name> Authors`, `:homepage` is `https://<host>/<path>/`, or `https://registry.terraform.io/providers/<namespace>/<type>/` for a `:terraform-provider` named `terraform-provider-<type>`, and `:keywords` are the `:topics`. Each of `:authors` is a map of `:given-names`, `:family-names`, an optional `:email`, `:old-emails` and a `:role` of `:owner`, `:maintainer`, `:contributor` or `:translator`, `:owner` when unset; `:owners`, `:maintainers`, `:contributors` and `:translators` list the authors of each role.

`:skip` names rules that do not apply to a repository, and `plan` and `check` print the rules each repository skips. A rule with `:skip-from :config` takes its exemptions from the config alone: it reads the fact `:configured-skip`, the `:skip` the config states before `.krei.edn` is merged, so a repository can neither exempt itself from such a rule nor lift an exemption the config grants. `:configured-skip` is unset when the config skips nothing, and no source can set it.

`:ci` pins the metio/ci reusable workflows the generated workflows call, as `{:ref "<commit>" :version "<tag>"}`.

`:pins` reads facts from the pins a repository's own workflows hold, so a file krei writes can call an action at the release the repository already uses while Renovate, or whoever maintains those pins, keeps moving them. Each key names a fact and maps to a spec: `:uses` is the `owner/repository` of the action or reusable workflow, `:files` the globs to read (`.github/workflows/*.yml` and `*.yaml` by default) and `:exclude` the globs to leave out, such as the file the fact is written into, which must not pin itself. The fact is `{:ref "<commit>" :version "<release>"}` of the newest pin among `uses:` lines naming the repository or a path below it, the release read from the first word of the comment after the pin and compared number by number. Only a full 40-digit commit whose comment names a release such as `2026.12.2205642` or `v4.2.0` counts: a branch, a tag, a short commit or a commit with another comment is never copied. `:at-least`, a `{:ref :version}` of the same shape, is the oldest release the fact may name, for a workflow that older releases do not have, and the fact when the files pin none. Two commits under the newest release are an error, since nothing tells which one the release is. A fact whose spec finds no pin and has no `:at-least` keeps the value the other sources set, so leaving it unset there makes a rule with the fact in `:when` stay away from a repository that calls no such action. The workflows are read as the other rules of the run leave them: when a rule writes a pin, krei works out the facts once more, so the copy agrees with it in the same run.

```clojure
"*" {:pins {:ci-pin {:uses "metio/ci"
                     :exclude [".github/workflows/warm-cache.yml"]
                     :at-least {:ref "4c9199e7b8e721e5d3e519c48debc382e5c75cce" :version "2026.12.1220427"}}}}
```

A template then calls `metio/ci/.github/workflows/warm-cache.yml@{{ci-pin.ref}} # {{ci-pin.version}}`, and `plan` reports the file as drift whenever the other workflows move to another release. `:maven-central` marks a repository that releases to Maven Central: `:paths` are the paths whose changes warrant a release, and `:deploy-args` optional extra arguments for the deploy. `:maven-verify` opts a Maven repository into the generated `verify.yml`; its optional `:goals` and `:maven-args` are passed to the pipeline. `:babashka-release` opts a babashka tool into the generated `release.yml`: `:paths` replaces the default `src bb.edn <name>` as the paths whose changes warrant a release, and `:build` the default `bb uberjar target/<name>.jar -m <name>.main`. `:rust-release` opts a Rust tool into the generated `release.yml`: `:targets` replaces the default nine targets as `{:target … :os … :cross …}` maps (`:cross true` builds with cross), `:paths` the default `src Cargo.toml Cargo.lock`, `:crates-io true` publishes the crate, and `:notify true` adds the mail and Matrix announcements. `:controller-release` opts a controller into the generated `release.yml`: `:upgrading` and `:verifying` are the documentation links in the release notes, `:paths` replaces the default `go.mod main.go internal api config Dockerfile`, `:binaries` the default single binary built from `.` as `{:name … :package …}` maps, and `:usage` adds a paragraph to the notes. `:terraform-provider-release` opts a Terraform provider into the generated `release.yml`: `:platforms` replaces the default list of every `{:goos … :goarch …}` pair Go supports for freebsd, windows, linux and darwin, `:build-timeout-minutes` the default 30, and `:notify true` adds the mail and Matrix announcements. `:breto-pins` lists the packages whose version a repository's `.breto.edn` may pin itself, for the rare case the registry groups cannot serve.

`:release` says how often a repository releases, and krei plans when. Its `:cadence` is `:weekly`, `:monthly`, `:quarterly` or `:push`, for a release on every push to the default branch. krei gives every repository of a scheduled cadence a slot, a day of the week, of the month or of the quarter, and adds it to the fact as a `:cron` expression; months count 28 days, so every slot comes around in every month. The slot comes from a SHA-256 of the repository id. A repository that hashes to a slot no other repository of the cadence hashes to keeps it while others come and go. Of several that hash to the same slot, a second hash of the id picks the one that keeps it; the others pass on to the next free slot, in the order of that second hash, and when every slot is taken, to the next one the fewest repositories share. Their slots can move when a repository of the cadence joins or leaves, and so can the slot of the one that kept it, when a repository that joins hashes to the same slot and comes first in the second hash. `:after` lists repositories of the same cadence whose releases come first, such as the parent POM the others build on; the repository takes the first free slot after the latest of theirs. krei plans the calendar over every managed repository at once, so `:release` belongs in the config: one in `.krei.edn` is an error.

```clojure
"github.com/metio/maven-parent" {:release {:cadence :monthly}}
"github.com/metio/reguloj" {:release {:cadence :monthly :after ["github.com/metio/maven-parent"]}}
```

GitHub shows the `SECURITY.md`, `CODE_OF_CONDUCT.md` and `CONTRIBUTING.md` of an organization's public `.github` repository for every repository of the organization that has none of its own. `:health-files-from` names that repository: where it is set, `no-health-files` deletes the three files and `security`, `code-of-conduct` and `contributing` do not apply. The example sets it for every repository of `metio` and unsets it for `metio/.github`, so that one repository carries the files everyone else falls back to. The defaults appear only on GitHub, not in a clone or a source archive.

## Rules

A rule is an EDN file named after the rule. krei looks for it in `:rule-dirs` first, then among the rules it ships:

| Rule | File | Needs |
|---|---|---|
| `license` | `LICENSE`, the text of the only license in `LICENSES/` | `:license` |
| `no-golangci` | no `.golangci.yml`, `.golangci.yaml`, `.golangci.toml` or `.golangci.json` | |
| `citation` | `CITATION.cff` with title, authors, homepage, license and keywords | `:license`, `:authors` |
| `authors` | `AUTHORS.md`, the authors by role | `:license`, `:authors` |
| `mailmap` | `.mailmap`, each of `:old-emails` mapped to the current address | `:license`, `:authors` with `:email` |
| `security` | `SECURITY.md`, where to report a vulnerability | `:license`, `:security-email` |
| `code-of-conduct` | `CODE_OF_CONDUCT.md`, the Contributor Covenant 2.0 | `:license`, `:conduct-email` |
| `contributing` | `CONTRIBUTING.md`, asking for a DCO sign-off | `:license` |
| `no-health-files` | no `SECURITY.md`, `CODE_OF_CONDUCT.md` or `CONTRIBUTING.md` | `:health-files-from` |
| `editorconfig` | `.editorconfig` with UTF-8, four spaces and a final newline | `:license` |
| `gitattributes` | `.gitattributes` normalizing the line endings of text files | `:license` |
| `go-sum-license` | `go.sum.license` declaring the license of `go.sum` | `:license`, `:go` |
| `license-texts` | each file in `LICENSES/` holds the SPDX reference text, for the licenses of license-list-data v3.29.0 krei ships | `:licenses` |
| `renovate` | `renovate.json5` printing `:renovate` as JSON, and no `renovate.json` | `:license`, `:renovate` |
| `no-dependabot` | no `.github/dependabot.yml` or Dependabot auto-merge workflow | `:renovate` |
| `markdownlint` | `.markdownlint.yaml`, plus the rules in `:markdownlint :disable` turned off | `:license` |
| `yamllint` | `.yamllint.yaml`, ignoring `docs/public/` for Hugo, `node_modules/` for npm and the paths in `:yamllint :ignore` | `:license` |
| `typos` | `.typos.toml` with the words in `:typos :words` and `:identifiers`, the patterns in `:ignore-re` and the paths in `:exclude` | `:license` |
| `vale` | `.vale.ini` reading the released metio/vale-config package | `:license`, `:vale` |
| `gitignore` | `.gitignore` with a section per detected tool and the lines in `:gitignore` | `:license` |
| `no-intellij` | no file below `.idea/` | |
| `no-codeql` | no CodeQL workflow | |
| `no-dep5` | no `.reuse/dep5` | `:reuse-toml` |
| `reuse-workflow` | `.github/workflows/reuse.yml` running the pinned reuse-action, which reads `REUSE.toml`, unless `:maven-verify` runs REUSE in `verify.yml` | `:license`, `:reuse-workflow` |
| `shared-toolchains` | checks that `.breto.edn` takes its versions from the registry groups and pins only the packages in `:breto-pins` | `:breto` |
| `pinned-reuse-action` | checks that every workflow runs reuse-action at a commit | |
| `maven-central-release` | `.github/workflows/release.yml`, a gated release to Maven Central on the slot of `:release` | `:license`, `:maven`, `:breto`, `:maven-central`, `:release`, `:ci` |
| `babashka-release` | `.github/workflows/release.yml`, a gated release of the signed babashka executable named after the repository, on every push or on the slot of `:release` | `:license`, `:babashka`, `:breto`, `:babashka-release`, `:ci` |
| `rust-release` | `.github/workflows/release.yml`, cosign-signed archives of a Rust tool for every target, on the slot of `:release` when `:paths` changed since the last release | `:license`, `:cargo`, `:rust-release`, `:release`, `:ci` |
| `controller-release` | `.github/workflows/release.yml`, the signed container image and binaries of a Kubernetes controller, on every push or on the slot of `:release` | `:license`, `:go`, `:breto`, `:container`, `:controller-release`, `:ci` |
| `terraform-provider-release` | `.github/workflows/release.yml`, the registry archives of a Terraform provider with GPG-signed checksums, on the slot of `:release` when commits landed since the last release | `:license`, `:go`, `:breto`, `:terraform-provider`, `:terraform-provider-release`, `:release`, `:ci` |
| `maven-verify` | `.github/workflows/verify.yml`, the Maven pipeline, REUSE and actionlint behind one `Verify` check | `:license`, `:maven`, `:breto`, `:maven-verify`, `:ci` |
| `verify-gate` | checks that the `Verify` job of `.github/workflows/verify.yml` runs with `if: always()` and needs every other job of the workflow, so that one required check covers them all | |
| `ci-commands` | checks that `.breto.edn` itself defines the breto commands `ci-local` and `ci-full`, and that `ci-full` depends on `ci-local`, directly or through other commands of the file; a repository without the file is reported, and only the config can exempt one | |
| `main-branch` | checks that the default branch is `main` and that no workflow branch filter, `refs/heads/` ref or link to the repository's own files names `master` | |
| `no-legacy-java-ci` | no `java.properties`, `managed-java`/`managed-maven` actions, `update-parent.yml` or `reuse.yml` | `:maven-verify` |
| `readme-mirrors` | a `Mirrors` section in `README.md` linking each mirror the `mirrors` custom property names as whitespace-separated `<host>:<path>` ids, before the `License` section, and none when the property is blank or missing | |

```clojure
{:doc "Every repository carries the shared editorconfig."
 :when [:copyright]
 :unless [:custom-editorconfig]
 :files {".editorconfig" {:template "editorconfig"}
         "LICENSE" {:copy "LICENSES/{{license}}.txt"}
         "NOTICE" {:text "Copyright {{copyright}}\n"}
         ".travis.yml" :absent}}
```

A rule applies when every fact in `:when` is set and none in `:unless` is. A fact set to `false` counts as unset, so `{:maven-verify false}` opts a repository out. Each entry of `:files` maps a path to its content:

- `{:copy path}` copies a file of the repository itself;
- `{:template path}` reads a file next to the rule; `:preserve` lists regexes whose matches keep the text the existing file has for the same first group, so `["uses: ([^@\\s]+)@[0-9a-f]{40}(?: # \\S+)?"]` leaves every pinned action as Renovate last bumped it while the rest follows the template, and only a new file takes the template's pins;
- `{:verbatim path}` reads a file next to the rule and writes it unrendered; with `:optional true`, a path the rule holds no file for is left alone;
- `{:text string}` is the content itself;
- `:absent` deletes the file; a path holding `*`, `?`, `[` or `{` deletes every file the glob matches.
- `{:replace [[pattern replacement] …]}` edits the file in place: each regex `pattern` is replaced by its `replacement`, a template that refers to the groups of the pattern as `$1`, `$2` and so on, while the facts it renders are written as they are, whatever `$` or `\` they hold. A path holding a glob edits every file it matches, and a file that does not exist is left alone. A replacement edits the file as the other rules of the run leave it, so it composes with a template, and a pattern matching only the old form of a line hands the new form to whoever maintains it, such as Renovate for a pinned action.
- `{:markdown {:header template :sections [{:heading h :body template :place p} …]}}` edits a Markdown file by its parts: the preamble before the first second-level heading, and one section per second-level heading up to the next, ignoring lines inside fenced code blocks. `:header` takes the place of the preamble's leading HTML comment, first-level heading and `<img>` line. Each section's `:body` becomes the text under its heading, or `:absent`, like a body that renders blank, removes the section; `:place` puts it at `:start`, at `:end`, or `{:before h}` or `{:after h}` another section, and without one the section stays where it is. A section krei writes is set off from its neighbours by one blank line, and every other part keeps its bytes. Like `:replace`, it edits the file as the other rules leave it and leaves a missing file alone; a spec holding both applies the replacements first.

A rule can also check what it cannot fix. `:expect` maps facts to the values they must have, and `:forbid` maps a glob to regexes no file it selects may match. `plan` and `check` report each breach as drift, or as a warning when `:levels` says so, naming the file and line, and `sync` reports it without changing anything, since a default branch or a hand-written workflow needs a decision of its own. `:allow` names a fact listing exceptions: a match whose first group is in that list is no breach, so `shared-toolchains` accepts a version in `.breto.edn` for exactly the packages in `:breto-pins`. `:gates` maps a glob of workflows to the name of a gate job, which must run with `if: always()` and need every other job of its workflow directly. GitHub counts a skipped job as passing a required check, so a gate that a failure skips, or that a failure reaches only through a job it skips, would let the failure merge. `:commands` maps the path of a breto project file to the commands it must define, each with the commands its `:depends` must lead to, so `{".breto.edn" {"ci-local" [] "ci-full" ["ci-local"]}}` asks for two commands and an order. The file is read as data, so a command in a comment does not count; a file that is missing, a symbolic link or no EDN map is a breach. krei does not read breto's registry groups: a command one of them defines may stand in `:depends`, but it neither counts as defined nor leads to another command.

`:each` names a fact holding a list, and the rule's files are then rendered once per element, which templates read as `{{each}}`. A copy reads what the other rules write in the same run, so `LICENSE` follows a `LICENSES/` file another rule rewrites.

Paths, copy sources, templates, verbatim paths and text are [Selmer](https://github.com/yogthos/Selmer) templates over the facts, so `{{license}}` is a fact, `{{a.email}}` a key of one, and `{% if %}` and `{% for %}` work as in Django. A `{{value}}` naming a fact that is not set is an error, so a rule never writes a half-filled file; `{% if %}` and `{% for %}` treat it as empty, and `{% if keywords|not-empty %}` tells an empty list from a full one. The `json` filter prints a fact as JSON with sorted keys and refuses a map whose keys print to the same name, such as `:ns/a` and `"ns/a"`; `words` splits a string on whitespace into a list, and `url` turns an id such as `gitlab.com:metio.wtf/yosql` into its page `https://gitlab.com/metio.wtf/yosql`. Nothing is escaped. Two rules that want different contents for one path are an error as well, and no path may leave the repository.

## Development

The `.breto.edn` names the `metio/toolchains` groups that pin babashka and the lint tools CI runs. With that registry under the `:registries` of the [breto](https://github.com/metio/breto) config, `breto env` links them into the project:

```shell
eval "$(breto env)"
bb test
```

## License

[CC0-1.0](LICENSES/CC0-1.0.txt).
