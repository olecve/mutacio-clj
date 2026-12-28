# Mutation testing

[← back to the README](../README.md)

The runner checks whether your tests would notice a bug. It plants one small bug at a time in the code under test, such
as `when` to `when-not`, `<` to `<=`, `0` to `1` or a function body to `nil`, and runs the tests. A planted bug that
every test lets through usually marks a line no test really checks. Some are harmless: see
[Skip a harmless planted bug](#skip-a-harmless-planted-bug).

```bash
clojure -M:test:mutate my.app.core -s main             # the lines your branch changed; -s HEAD before a commit
clojure -M:test:mutate my.app.core -s main --iterate   # after each change, while you close gaps
```

Start with the changed lines. `-s` counts changes in the working tree, committed or not, so `-s HEAD` mutates only the
lines not yet committed. Then rerun with `--iterate`: it keeps the caught outcomes of unchanged definitions and runs
only the touched definitions and the gaps. [The reference](reference.md) lists every option, outcome, key and exit code.

## Why

Every branch a change adds needs a test that fails when the branch breaks. A test that stays green when its code is
wrong gives false confidence, and a review cannot see it. Breaking each branch by hand took about 25 minutes for 38
changes and still missed three branches in
[cljs-patrol pull request 163](https://github.com/olecve/cljs-patrol/pull/163). The runner does it in seconds.
[ADR 0001](adr/0001-mutation-testing-in-one-jvm.md) says why it works as it does and why no existing tool fit.

## Run it

First add the `:mutate` alias, as [the README](../README.md#use-it) shows. Run it with the alias that puts your tests on
the classpath, such as `-M:test:mutate`. The examples come from [cljs-patrol](https://github.com/olecve/cljs-patrol).

```bash
# the lines your branch changed, with a page to read
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test -s main --html reagent.html
# one definition; my.app.core/parse-line is the same as my.app.core -d parse-line
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test -d 'holds-focus?'
# the whole namespace
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test
```

Without `-t`, the run loads every namespace under `test/` whose name ends in `-test`. With `-t`, only the named test
namespaces run, and the console says how many it leaves out: a gap may be one that a left-out test closes.

Add `.mutate-cache/` and `.mutate-applied.edn` to `.gitignore`. Only one mutacio command can use a project folder at a
time, `--apply` and `--restore` included. A second one stops with exit 2. Wait for the first, or run in another
worktree. See [Folder lock](reference.md#folder-lock).

### What you see

First the baseline runs the tests once with no planted bug and records which tests call each function. Then each
function gets a line with a mark per planted bug and its counts. `[13/13]` shows progress through the mutants left to
run for this target and JVM. A planted bug the cache holds gets no mark.

```text
Baseline: 41 tests in 1 namespace, to record which tests call each function …
Baseline passed in 4.4 s.
13 mutants of cljs-patrol.groups.reagent in 1 definition against 1 test namespace, timeout 8614 ms for every test, less for selected tests
holds-focus?  ..S.S.S..S...  9/13 killed, 4 survived  [13/13]

. killed  S survived  N no coverage  T timed out  U did not compile
```

At the end it lists survivors, usually with before (`-`) and after (`+`) lines, an apply command, and totals. Body
survivors normally show only the original line.

```text
Survived:
  491:38  last -> first  in holds-focus?
    - (holds-focus? (last bodies) ns-info)
    + (holds-focus? (first bodies) ns-info)

To watch a new test fail on a survivor, apply it to the file, such as:
  clojure -M:test:mutate cljs-patrol.groups.reagent --apply '491:38:last'

13 mutants: 9 killed, 4 survived, 0 no coverage, 0 unviable, 0 timed out.
Score 69%, covered score 69%.
```

These positions are examples. Copy the `--apply` command from your own report.

The exit code is 0 with no gap, 1 with a gap, and 2 when the run could not start or stopped early
([Exit codes](reference.md#exit-codes), [Stop reasons](reference.md#stop-reasons)). When the tests also fail without
recording, the run stops with exit 2 and shows their output: make the suite pass first
([Recording retry](reference.md#recording-retry)). `-r FILE` writes an EDN report and `--html FILE` a page
([Reports](reference.md#reports)). Test output stays hidden; `--show-test-output` shows it.

### Keep the tests isolated

The runner runs only the tests that call the mutated function, fastest first, and stops at the first failure. So it
assumes each `deftest` sets up what it needs and does not rely on state another one changed. A test that passes only
after another test can fail with no planted bug, which then counts as caught. A random test order finds such tests.
Until the suite is isolated, add `-a` to run every test in the usual order.

### When test selection misses a call

A function value that a `def` captures at load time hides calls from test selection:

```clojure
(def handlers {:parse parse-line}) ; keeps a copy of the function
```

To record calls, the runner replaces the var's function with a wrapper. The copy still calls the original, so the call
is not seen, and an identity comparison of the two can differ. The run warns:
`Warning: 1 captured function copy hides calls from test selection: ...`.

Fix it by reading the var each time. For a call, `#(parse-line %)` does it. Where code compares functions, read the var
where it collects them, since a wrapper such as `#(f %)` is a new function too.

When recording makes the tests fail twice, such as a test that compares a stored function with its var, the tests run
without recording. Then every planted bug runs every test, which can take much longer
([Recording retry](reference.md#recording-retry)).

### Timeouts and stuck tests

A planted bug's tests may take 1.5 times their time with no planted bug, plus 2 s. A run past that limit retries if its
threads end within half a second, unless `--timeout` was given. The retry gets three times the last checked stage's
limit. The baseline may take 10 minutes. `--baseline-timeout MS` gives it more. A loop in a planted bug is a timeout:
not a gap and not scored. The run goes on in a new JVM when work remains, up to 5 per target. When a timeout's tests
ended, the console suggests a value: "Its tests ran past 2400 ms. --timeout 7200 gives them more time." Raise
`--timeout` only for slow tests. Rerun with that value, `--baseline-timeout 600000` and `--fresh` to tell a slow test
from a loop. See [Timeouts](reference.md#timeouts) and [Stuck mutants](reference.md#stuck-mutants).

### When a test changes a file

After each planted bug, the run checks the files under its folder, except `.git/`, the cache, what git ignores and
editor files. A new, changed or deleted file stops the run with exit 2 and names the planted bug and up to 10 paths. It
does not undo them. Restore or delete them, and make the test create temporary folders with `Files/createTempDirectory`.
A file your editor saved also stops the run: run again. When the check itself fails, look at the working folder first.
See [File guard](reference.md#file-guard).

### Record the baseline in parallel

For a baseline that takes minutes, `--jobs N` records it in up to N worker JVMs. Planted bugs still run one at a time.

- The tests must prepare their own state, use private temporary folders and ports, end their background work, and not
  write in the project folder. Each worker gets its slot in `MUTACIO_WORKER` (or the property `mutacio.worker`); use it
  to pick a port or folder.
- Starting workers takes time, so `--jobs` can slow down a short baseline. `-a` or `--timeout` keeps it serial.
- To compare times, give `--fresh` to both runs, or the second can reuse outcomes, skip the baseline and look faster.

See [Baseline jobs](reference.md#baseline-jobs).

### When a worker fails

A failed worker stops the setup with exit 2, and no planted bug runs.

1. Read `.mutate-cache/workers/N.log` for the slot `N` the error names. Lines with `[mutacio worker N]` show startup,
   loading, jobs and tests; other lines are test output. A failed test shows its output, and a timeout names the first
   stack frame of your code, when available.
2. Look for shared state, fixed ports or paths, and tests that depend on order. For a worker that does not exit, look
   for a shutdown hook or background work left running.
3. Run the same command with `--jobs 1` to run those tests in one worker, or without `--jobs`.

Logs stay until the next run starts workers. The EDN report gets `:baseline-worker-failure`. A suspended worker keeps
the folder taken after its parent dies, until it ends.

## Read the report

The `--html` page leads with functions that have test gaps. Survivor cards show the original and changed lines, a likely
reason, tests that ran, and `--apply` commands. A closest test appears when one caught another bug in the function.
No-coverage cards show an explanation and line range, with no `--apply` command.

A gap means the tests cannot tell the planted bug from your code. Decide by what the code is for:

- **The behavior matters, and no test checks it.** Add or sharpen a test that fails with the planted bug.
- **The behavior does not matter.** Make the code simpler, or remove it.
- **The two can never differ.** Write the code so they cannot, but keep a check that is the reason, such as the size
  check in `(when (= 1 (count xs)) (first xs))`. Use a [skip marker](#skip-a-harmless-planted-bug) only when the code
  must stay.

Test the behavior, not the planted bug: a test written only to catch one swap breaks on every refactor. Several gaps in
one function usually point to one missing case. The reason is a guess from the two operators, so it starts with
"Likely". `first` to `last` unnoticed usually means each test has one item there. The page tags every such swap "May be
harmless". It is harmless, for example, when the collection can never hold more than one item.

Each arity also gets a planted bug that replaces its whole body with `nil`. It finds a function with nothing to swap, or
one whose result or side effects no test checks: "Likely: no test checks what this function returns or does."

Below the gaps are counts by function and test, mutant times by function, a separate list of test namespace times, and
the marked source.

A planted bug caught only by another namespace's test, such as an end-to-end test, counts as caught. The console lists
it under "Killed only by the tests of other namespaces", and the page under "Caught only by the tests of other
namespaces". Give it a test in the namespace's own test file.

## Watch a new test fail

A test that closes a gap must fail with the planted bug in place. `--apply` writes one planted bug into the file and
runs nothing. Copy the command from your own report. The positions below are examples. Run your test, watch it fail,
then run `--restore`:

```bash
clojure -M:test:mutate cljs-patrol.groups.reagent --apply '87:4:and'
# Applied 87:4  and -> or  in key-meta-map? to src/cljs_patrol/groups/reagent.clj.
# Run the tests and watch the new test fail, then put the code back with:
#   clojure -M:test:mutate --restore
```

`--apply` rejects a missing position or changed operator. Regenerate the report after editing the target: an old
position can still match a different planted bug. It keeps the file's text in `.mutate-applied.edn`, so it works on
uncommitted code. `--restore` writes it back, but leaves alone a file that changed after the apply. See
[Apply and restore](reference.md#apply-and-restore).

## Run again

Each run caches its outcomes in `.mutate-cache/<target-ns>.edn` after each planted bug:

- **Resume.** A stopped or killed run goes on where it ended. A function whose tests loop with no planted bug stops
  every run at the same place, until you fix those tests.
- **No change, no tests.** When every planted bug in scope is cached, no test runs.
- **`--iterate`.** An edit to a [hashed file](reference.md#cache-key) changes the cache key, so a plain rerun runs every
  planted bug again. With the same test namespaces in the same order, `--iterate` keeps the caught, timed-out and
  unviable outcomes of unchanged functions, says how many, and runs the rest. It trusts those are still caught, so run
  once without it before a merge.
- **`--fresh`.** Runs everything again, such as to retry a cached timeout. It still keeps the last run for the
  comparison.

See [Cache key](reference.md#cache-key) for what must match. Each target compares with its last run when both used the
same test namespaces and `-a`:

```text
Since the last run: 1 gap closed, 0 new, 3 still open, 7 open now were not run last time.
  Closed: holds-focus?/490:43/remove->filter
```

"New" was not a gap last time, "still open" was, and "not run last time" has no earlier outcome. Each name, such as
`holds-focus?/490:43/remove->filter`, is the `:id`: function, line:column and swap. See
[Compare with the last run](reference.md#compare-with-the-last-run).

## Run the whole project

Give no target to check every namespace under `src/`, or name several:

```bash
clojure -M:test:mutate                               # every namespace under src/
clojure -M:test:mutate --src-dir lib --html pages     # every namespace under lib/, a page for each
clojure -M:test:mutate my.a/f my.a/g my.b/h -s HEAD   # my.a with -d f -d g, then my.b with -d h
```

Folders passed to `--src-dir` or `--test-dir` must already be on the classpath.

The targets run one after the other in one JVM with one baseline, each with its own cache file and report. The run ends
with totals, and its exit code is the worst target's:

```text
Totals of 2 targets:
  my.app.core: 2 mutants: 2 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.
  my.app.util: 2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.
4 mutants: 3 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.
```

- **Reports.** With at least two distinct target namespaces after discovery and skips, `-r run.edn` writes one file.
  Other `-r` paths and `--html` name folders with a file per target. With one target namespace, each path names a file,
  so `--html pages` writes a file named `pages`. Keep reports in their own folder, such as `mutation/`. See
  [Reports of several targets](reference.md#reports-of-several-targets).
- **Keep targets apart.** `--jvm-per-target` runs each in its own JVM, slower. Run the same command with `--fresh` in
  both modes: an outcome that differs shows a target that changes a later one.
- **Leave a namespace out.** Put `:mutate/skip` with a reason in its `ns` form, such as for one that starts a server. A
  named target still runs.

```clojure
(ns my.app.server
  {:mutate/skip "starts a real server on a port"}
  (:require [my.app.core :as core]))
```

A run with no target then prints `Skipped my.app.server: starts a real server on a port`.
[ADR 0010](adr/0010-run-several-targets-in-one-command.md) says why targets share one JVM.

## Run it each night

A whole-project run can take from minutes to an hour, too long for each pull request. Run it each night in CI, and a
survivor, a timeout or a slower run shows the next morning. Save as `.github/workflows/mutation.yml`:

```yaml
name: Nightly mutation check

on:
  schedule:
    - cron: "17 3 * * *" # each night at 03:17 UTC
  workflow_dispatch: # and from the Actions page

concurrency:
  group: mutation
  cancel-in-progress: false

permissions:
  contents: read

jobs:
  mutate:
    runs-on: ubuntu-latest
    timeout-minutes: 240
    steps:
      - uses: actions/checkout@v7

      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: 21

      - uses: DeLaGuardo/setup-clojure@13.7.0
        with:
          cli: 1.12.8.1686 # a fixed version, so the cache below stays complete

      - uses: actions/cache@v6
        with:
          path: |
            ~/.m2/repository
            ~/.gitlibs
          key: deps-${{ hashFiles('deps.edn', '.github/workflows/*.yml') }}
          restore-keys: deps-

      # Fetch the dependencies once, so the cache holds them. Try again after a 429 from Maven Central.
      - name: Fetch the dependencies
        run: for i in 1 2 3; do clojure -P -M:test:mutate && exit 0; sleep 30; done; exit 1

      - name: Run the mutation check
        id: mutate
        run: |
          set +e
          clojure -M:test:mutate -r mutation/run.edn --html mutation/pages
          echo "exit=$?" >> "$GITHUB_OUTPUT"

      - uses: actions/upload-artifact@v7
        if: always()
        with:
          name: mutation-reports
          path: mutation/
          retention-days: 30

      - name: Fail on a test gap or an early stop
        if: steps.mutate.outputs.exit != '0'
        run: |
          echo "The run ended with exit code ${{ steps.mutate.outputs.exit }}: 1 for a test gap, 2 for an early stop."
          exit 1
```

- **What it checks:** every namespace under `src/` without `:mutate/skip`. CI keeps no cache, so all runs again.
- **Where to look:** a failed run sends GitHub's mail. The log lists the survivors. The artifact `mutation-reports`
  holds `run.edn`, with the times of each step ([Trace keys](reference.md#trace-keys)), and `pages/` with a page per
  target. With one target namespace, `pages` is a file.
- **A long run:** raise `timeout-minutes`.
- **A quiet repository:** GitHub turns a schedule off after 60 days with no activity. Turn it on again on the Actions
  page.

## Skip a harmless planted bug

When a planted bug behaves the same as the original in every case, no test can catch it. First try to write the code so
the two cannot differ. When it must stay, mark the planted bug with its operator and a reason. It is then left out of
runs and the score, and listed as ignored.

```clojure
(defn pick [xs] (first xs)) ; mutate: skip first: xs holds one item

(defn both [x]
  ; mutate: skip and: both operands are the same local value
  (and x x))

(defn ^{:mutate/skip "wraps a JDK call"} wrapped [x] (if x 1 2))
```

A comment after code skips every matching operator on its line. One on its own line applies to the next code line in the
same form. Other operators still run. Name a number by its text (`; mutate: skip 0: ...`) and a body mutant by `body`.
`:mutate/skip` on a definition skips all of it. A comment that looks like a marker but is not one stops the run, and a
marker that matches nothing gets a warning. Skip only what you have read and judged harmless. See
[Skip markers](reference.md#skip-markers).

## Why it works this way

Each choice has a record in [`docs/adr/`](adr/README.md). Test the behavior, not the planted bug, as
[cargo-mutants](https://mutants.rs/using-results.html) puts it.

## Words

The page uses plain words for a reader new to mutation testing. The console and the EDN report use the usual words.

| Page            | Console and EDN              | Meaning                                                                                 |
| --------------- | ---------------------------- | --------------------------------------------------------------------------------------- |
| planted bug     | mutant                       | One small change to the code under test. The tests never change.                        |
| body to nil     | body mutant (`:swap :body`)  | A function's body becomes `nil`, once per arity. `--apply` and skip markers say `body`. |
| caught          | killed (`:killed`)           | A test failed, or the changed code threw while it loaded.                               |
| not caught      | survived (`:survived`)       | Every test that ran passed.                                                             |
| never run       | no coverage (`:no-coverage`) | No test called the function, or `--trust-coverage` skipped its tests.                   |
| test gap        | survivor or no coverage      | Not caught or never run: a real bug of that shape could hide there.                     |
| may be harmless | (none)                       | An equivalent mutant: it may behave the same as the original in every case.             |
| timed out       | timed out (`:timeout`)       | The tests ran past the limit. Not scored, unlike Stryker, which counts it as detected.  |
| did not compile | unviable (`:unviable`)       | The changed code could not be read or compiled. Not scored.                             |
| ignored         | ignored (`:ignored`)         | Left out by a skip marker. Not run, not scored.                                         |
| score           | score                        | Caught / (caught + not caught + never run).                                             |
| covered score   | covered score                | Caught / (caught + not caught).                                                         |
| reaches         | (none)                       | The tests its function ran, or only the one that caught it, since the run stops there.  |
| caught by       | killed by (`:killed-by`)     | The first test that failed. A fixture failure names no test.                            |
| closest test    | (none)                       | Of the tests a function ran, the one that caught most of its other planted bugs.        |

The "By test" table counts the planted bugs and gaps a test reaches, not the planted bugs it caught.

A definition's EDN `:tests` is its planned test list or `:every`. Execution can stop earlier. A mutant with
`:tests-run? false` skipped tests.
