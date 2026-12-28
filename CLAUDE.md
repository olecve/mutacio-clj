# CLAUDE.md

## What This Tool Does

mutacio-clj is mutation testing for Clojure. It plants one small bug at a time in a target namespace, runs the
`clojure.test` tests that call the changed function, and reports each bug no test caught. It runs in one warm JVM: it
evaluates one changed top-level form over the loaded namespace, runs the selected tests until the first failure, and
evaluates the original back. [The guide](docs/mutation-testing.md) explains it for users, and
[the reference](docs/reference.md) lists every option, outcome and file.

## Project Structure

- `src/mutacio/main.clj`: the command line, test namespace discovery, and the run that ties the jobs together.
- `src/mutacio/forms.clj`: reads the target into mutants, skip markers and scope.
- `src/mutacio/run.clj`: loads each mutant and runs the tests, with test selection and timeouts.
- `src/mutacio/progress.clj`: prints how a run goes, a line for each definition, while it runs.
- `src/mutacio/report.clj`: summarizes, prints and gives the exit code. `html.clj` writes the page.
- `src/mutacio/cache.clj`: keeps outcomes between runs. `guard.clj`: stops a run when a test changes a file.
- `src/mutacio/git.clj`, `apply.clj`, `error.clj`, `parser.clj`: git calls, `--apply`/`--restore`, the setup error, and
  a few helpers over rewrite-clj.
- `resources/mutacio/report.css`: the page's stylesheet.
- `test/mutacio/`: one test namespace per job. `main_test.clj` and `html_test.clj` are end-to-end and exercise every
  job. `fixtures.clj` holds shared helpers, and `temp_dir.clj` gives temporary folders from the JDK.
- `test-projects/<scenario>/`: small projects that the tests load, with `src/` and `test/` whose namespaces match their
  paths. A test loads one with `fixtures/with-project`. A string literal such as `"{{root}}"` in a test file is a
  placeholder that the test fills. Short snippets that a test reads as input for operators or skip markers stay inline.

## Checks

The runner needs JDK 21 or later, and CI runs on Temurin 21. Run all of these before a commit:

```bash
clojure -M:test                                     # the tests
clojure -M:cljfmt check src test test-projects      # formatting; fix with: clojure -M:cljfmt fix src test test-projects
clojure -M:clj-kondo --lint src test test-projects  # lint
npm exec --yes prettier@3.9.9 -- --check "**/*.md"  # markdown, printWidth 120, proseWrap always
~/.cache/cljs-patrol/cljs-patrol-$(cat .cljs-patrol-version)-macos-aarch64 --only comments,docstrings,idioms,layout,tests src test  # cljs-patrol
```

The test projects follow the same formatting and lint as our own code. They share namespace names, such as
`mutacio.fixtures.target`, so one clj-kondo run mixes their vars and imports up. `.clj-kondo/config.edn` turns off
`:unresolved-var`, `:unused-import` and `:type-mismatch` for the `mutacio.fixtures.*` namespaces only.

[cljs-patrol](https://github.com/olecve/cljs-patrol) checks `src` and `test` with the rules that
`.cljs-patrol/config.edn` turns on. Keep its `--only` groups the same in CI and here. CI downloads the release in
`.cljs-patrol-version`; on the laptop, download the same release's binary into `~/.cache/cljs-patrol/`. It leaves
`test-projects` out, since that holds fixture code.

Each `deftest` is isolated: it sets up the state it needs, cleans it up, and does not rely on state that another
`deftest` changed. The runner assumes this of every suite it checks, our own too (ADR 0017). A run of the suite in a
random order finds a test that breaks it.

A test that waits for a thread, a queue, a process or a deadline passes short limits, a few seconds, not the defaults of
a real run. A mutant that breaks what the test waits on then fails it in seconds. With real-run limits, one such mutant
can cost ten minutes, and a pull request's mutation check can run out of time.

## Mutation testing new code

Every branch a change adds needs a test that fails when the branch breaks. The runner checks this in CI, not on the
laptop: the workflow "Mutation check of the changed lines" (`.github/workflows/pr-mutation.yml`) checks the lines each
pull request changes under `src/`, and the nightly workflow below checks all of `src/` on `main`. The job summary of
each lists the survivors and the mutants that only another namespace kills. A local run is slow and loads a machine that
other sessions share, so do not run it by default.

Run it on the laptop only to close a survivor that CI found, on the new code only, in two steps:

```bash
# 1. The changed definitions against the namespace's own test file.
nice clojure -M:test:mutate mutacio.main -d test-namespaces -t mutacio.main-test
# 2. All tests, only for the definitions with survivors from step 1.
nice clojure -M:test:mutate mutacio.main -d test-namespaces
```

With no `-t`, it loads every test namespace under `test/`, and its baseline alone takes about two minutes. All tests
select a superset of the tests the own file has, so a mutant that step 1 kills is almost always killed in step 2 too. A
survivor of step 1 that step 2 kills is one that only another namespace kills: give it a test in the own file, or a
reason. Kill every mutant of the new code, or skip it with a reason.

While you fix survivors, rerun the same command with `--iterate`. Any change to a file changes the cache key, so a plain
rerun runs every mutant again. `--iterate` reuses the killed outcomes and runs only the touched definitions and the
survivors. It also reuses a kill after the test that made it changed, so run step 1 once more without `--iterate` before
a commit.

Other sessions and agents share this machine. Run one mutation run at a time, under `nice`. A timeout counts as a kill,
and a busy machine makes timeouts more likely, so check each timed-out mutant by hand. Delete `.mutate-cache/` after a
check run if it is not wanted.

With no target, `clojure -M:test:mutate --fresh` runs it on all of our code under `src/`, one namespace after the other.
`run`, `cache`, `guard` and `git` have `:mutate/skip` in their `ns` forms, so it leaves them out.

The workflow "Nightly mutation check" (`.github/workflows/nightly.yml`) runs this full check each night on `main`, when
`main` changed since its last successful run, and on a manual start. It runs one job per target in parallel, each with a
2-hour limit. A summary job merges the reports and lists each target, the survivors and the slowest definitions. It also
lists targets that wrote no report. The artifact `nightly-reports` keeps the EDN and HTML reports for 30 days. A
target's job fails on a survivor or an early stop, so GitHub sends a mail. GitHub turns the schedule off after 60 days
with no activity in the repository; turn it on again on the Actions page.

A mutant counts as killed when any test fails. The report lists, under "Killed only by the tests of other namespaces",
each mutant that only an end-to-end test in `main_test` or `html_test` kills, not the namespace's own test file. Give
each one a test of its own, or a reason.

Running the runner on itself is safe for `apply`, `error`, `forms`, `html`, `main`, `parser`, `progress` and `report`: a
full run of each works. A mutant in `run`, `cache`, `guard` or `git` can break the runner that tests it (MC-0024). A
function value that a `def` captures at load time hides calls from test selection: call it through its var, such as
`#(f %)`.

## Backlog

Tasks are on a [Backlog.md](https://github.com/MrLesk/Backlog.md) board in `backlog/`, prefix `mc`, with the statuses
Idea, Next, Review and Done and a `priority` for bugs. Edit task files by hand: the CLI rewrites front matter. A
milestone is a file in `backlog/milestones/`, made with `backlog milestone add`; a task joins one with `milestone: m-N`
and lists the tasks it waits for in `dependencies`. A review finding becomes one task with the level, a failure
scenario, evidence, a fix, and how it was verified. A finding from a review after a PR opens becomes a task, unless the
change in that PR caused it.

The definition of done is in `backlog/config.yml`: new logic has tests, a bug fix has a regression test that fails
without the fix, the runner kills every mutant of the new code, the checks pass, and the docs say what changed. After
merge, mark the task Done with the PR link, delete the branch locally and on GitHub, and remove its worktree when the
work used one.

## Decision records

ADRs are in `docs/adr/`, in the format its README describes: no author, Simplified Technical English, Options with
Good/Bad lists, Confirmation and Revisit when. New records start at ADR 0009. Never edit an accepted record's reasoning.
A link outside the repository is pinned to a tag or a commit.

## Timings

A slow part of a run is found from its times, not by guessing. Each phase or repeated step of a run records its time in
whole milliseconds in the EDN report: each mutant's `:ms`, `:baseline-ms`, `:plan-ms` and `:plan-stages` for each
definition, and `:prepare-ms`, `:load-ms` and `:duration-ms` for each target. New logic that adds a phase or a repeated
step, such as a check, a retry or a new JVM, records its time the same way. When it can take long, add it to the table
"Where the time went" of `.github/scripts/mutation_summary.clj`. Times go in the report, not the console or the cache.

## Writing

- Plain words and short sentences, one idea each. American spelling. No em-dashes.
- Comments say why, not what. Prefer a better name to a docstring, and a docstring to a comment.
- The guide and the reference say what a user sees or must do. How the runner works inside goes in docstrings or ADRs.
  An edge case a user can meet gets one line in the reference, not a paragraph.
- A docstring's summary is alone on line 1, starts with a verb, and is followed by a blank line before any body.
- Use `[[var]]` to link a var in a docstring, and backticks for code and argument names.
- PR descriptions: a short plain summary with an example, then `<details>` folds for Details and Verification.
- Never write a full commit SHA from memory. Copy it from `git rev-parse`.

## Releases

A git tag is the release; there is no Clojars release yet (MC-0019). The README's install snippet pins the tag and its
commit. Tag the last code commit of a PR before merging, pin the README to it in a README-only commit after it, and
merge with `--merge`, so the pin is right when the PR lands.

Each release adds a section to `CHANGELOG.md`, newest first: the changes a user can see, each linked to its pull
request. Leave out changes to tests, CI, the backlog and ADRs.

A release does not wait for the nightly. The pull request's mutation check of the changed lines is the gate. The nightly
is the full safety net.
