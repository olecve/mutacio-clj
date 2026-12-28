# Reference

[← back to the README](../README.md)

Every option, outcome and file of the runner. [The guide](mutation-testing.md) explains why and how to read the report.

## Command

```bash
clojure -M:test:mutate [TARGET …] [options]
clojure -M:test:mutate TARGET-NS --apply 'ROW:COL:OPERATOR'
clojure -M:test:mutate --restore
```

| Option                       | What it does                                                                                    |
| ---------------------------- | ----------------------------------------------------------------------------------------------- |
| `-h`, `--help`               | Print the usage and options, then exit 0. Wins over every other argument.                       |
| `-t`, `--test NS`            | A test namespace to run, once per namespace. Only the named tests run.                          |
| `--test-dir DIR`             | With no `-t`, a folder of test namespaces, once per folder. Default `test`.                     |
| `--test-regex REGEX`         | With no `-t`, load only the test namespaces whose names match. Default `-test$`.                |
| `--src-dir DIR`              | With no target, a folder of target namespaces, once per folder. Default `src`.                  |
| `-d`, `--def NAME`           | Mutate only this definition. Only with one target namespace; else use `ns/name` targets.        |
| `-s`, `--since REF`          | Mutate only the lines the branch changed since it left this git ref, such as `main`.            |
| `--timeout MS`               | Exact mutant and plan-check limit; baseline too unless `--baseline-timeout` is given.           |
| `--baseline-timeout MS`      | The baseline limit only. Default `--timeout`, or 10 minutes.                                    |
| `--jobs N`                   | Record the baseline in N worker JVMs. Mutants stay serial. See [Baseline jobs](#baseline-jobs). |
| `-r PATH`, `--report PATH`   | Write the [EDN report](#edn-report). Several targets: see [below](#reports-of-several-targets). |
| `--html FILE`                | Write an [HTML page](#the-page). Several targets: a folder of `<target>.html`.                  |
| `-a`, `--all-tests`          | Run every test in the usual order, without stages. Does not override `--trust-coverage`.        |
| `--trust-coverage`           | Report a mutant with an `:uncovered` plan as no coverage without running tests.                 |
| `--show-test-output`         | Print what the tests write as they run.                                                         |
| `--jvm-per-target`           | Run each target in a JVM of its own, one after the other.                                       |
| `--fresh`                    | Run every mutant again, replace the cached outcomes, and reuse only this command's baselines.   |
| `--iterate`                  | Reuse killed, timed-out and unviable outcomes after a change. See [Iterate](#iterate).          |
| `--apply 'ROW:COL:OPERATOR'` | Write one mutant into the file, and run nothing. Needs no `-t`.                                 |
| `--restore`                  | Put back the code that `--apply` replaced. Needs no target.                                     |

- `--timeout`, `--baseline-timeout` and `--jobs` take a whole number of at least 1. `--jobs` has no `auto`.
- An explicit `--timeout` turns off the [retry](#timeouts), keeps `--jobs` serial, and is part of the
  [cache key](#cache-key), so a new value reruns everything.
- These cannot go together: `--fresh` and `--iterate`; `--apply` and `--restore`; `-t` and `--test-dir` or
  `--test-regex`; named targets and `--src-dir`.
- A usage error prints the error and the usage, then exits 2.
- `--apply` and `--restore` refuse every run option, such as `--jobs` and `--show-test-output`.

### Targets

- A target is a namespace or a qualified name, such as `my.app.core/parse-line`. A qualified name selects only that
  definition, as `my.app.core -d parse-line` does.
- Names of one namespace make one target. Each namespace runs in the order it first appears, with only its own names:
  `my.a/f my.a/g my.b/h` runs `my.a` with `-d f -d g`, then `my.b` with `-d h`.
- A plain namespace selects the whole namespace, even beside a qualified name of it.
- An unknown name stops the run when used to select definitions.
- `--apply` takes one namespace and rejects qualified names.
- Each target keeps its own scope, cache file and reports, in both JVM modes. Reports name the namespace.

### No target

With no target, the run finds every namespace under `--src-dir` (default `src/`), as it finds test namespaces. It leaves
out each one whose `ns` form has `:mutate/skip` (see [Skip markers](#skip-markers)).

- Several targets run one after the other in one JVM, with one baseline, and end with the totals of each and of all.
- A [stuck mutant](#stuck-mutants) hands the rest to new JVMs. Other early stops stop the run.

[ADR 0010](adr/0010-run-several-targets-in-one-command.md) explains the run of several targets, and
[ADR 0015](adr/0015-write-the-reports-of-a-run-of-several-targets.md) its report files.

### One JVM per target

`--jvm-per-target` gives each target a fresh child JVM for mutation, one after the other. Each JVM still loads all
baseline targets and tests. It is slower.

- Each child gets the command's classpath and JVM options, such as `-J-Dapp.env=test` or an alias's `:jvm-opts`, but no
  debugger (`-agentlib:jdwp`, `-Xrunjdwp`, `-Xdebug`) or JMX (`-Dcom.sun.management.…`) options.
- Children inherit JVM options through arguments, with `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS`
  removed from their environment. Child output uses UTF-8.
- A child gets `--trust-coverage`, `--baseline-timeout`, `--jobs` and `--show-test-output` when given, but not `--html`.
  The command's JVM writes the reports and pages from the children's reports.
- A child with no report, an exit code that disagrees with its report, or a hang after its report stops only its target,
  with exit 2 and `:stopped`. The next target runs. A child still running 30 s after its report is terminated. Output
  still held open 30 s after the child exits is cut off.
- During mutation, a file change or failed file check stops the whole run (see [File guard](#file-guard)). A stuck
  mutant gets a new child, up to 5 per target.

[ADR 0010](adr/0010-run-several-targets-in-one-command.md) has the rest.

### Test namespaces

The run knows only the test namespaces it loads.

- With no `-t`, it loads every namespace under `--test-dir` whose name matches `--test-regex`: by default every
  namespace under `test/` whose name ends in `-test`.
- The name comes from the path, as `require` finds it: `test/my/app_test.clj` holds `my.app-test`.
- Hidden files and folders are skipped. A link to a folder outside the test folder is followed.
- A test folder that cannot be read stops the run with exit 2.
- With `-t`, the console says how many namespaces the default search would add. A gap may be one that a left-out test
  closes.

### Folder lock

Every command first takes the lock of its canonical project folder, also `--apply`, `--restore` and `--help`. A second
command in that folder stops at once with exit 2:

```text
Another mutacio run uses this folder: /path/to/project. Wait for it, or run in another worktree.
```

- Locks live in `~/.cache/mutacio/locks/<host>/`. `--jobs` needs a writable [cache folder](#cache).
- The system property `mutacio.lock-dir`, or else the variable `MUTACIO_LOCK_DIR`, sets an absolute lock folder, for
  example one that containers on a host share. Its file system needs shared and exclusive `FileChannel` locks.
- Child JVMs keep the folder taken after their parent is killed, until the last child ends.
- Lock files stay on disk. Their presence alone does not mean a run is active. Never delete them while any command or
  child JVM is active.

Runs on one machine share CPU cores through files in the lock folder.

- When no core is free within 10 s, the run prints `No core lock became available; continuing without a core lock.` and
  goes on.
- `Shared machine access timed out before setup.` (exit 2) means another process holds `machine.lock` in the lock folder
  as exclusive for over 10 s.
- Locks come before the arguments are read, so a lock failure writes no report.

## What it mutates

It changes the code under test, never the tests. It swaps one operator at a time in a `def`, `defn`, `defn-` or
`defmethod` of the target namespace. Each pair swaps both ways:

`when`/`when-not`, `if`/`if-not`, `and`/`or`, `=`/`not=`, `<`/`<=`, `>`/`>=`, `seq`/`empty?`, `filter`/`remove`,
`some?`/`nil?`, `true?`/`false?`, `inc`/`dec`, `first`/`last`, `every?`/`some`, `true`/`false`.

- **Numbers.** A decimal integer literal changes in function code: a `defn`, `defn-` or `defmethod` body, or a `def`
  whose value is a `fn` or `#(…)`. `0` and `1` swap. Any other goes up by one, such as `-1` to `0`.
- **Body mutants.** Each arity of function code, except a `#(…)`, gets a body mutant (`:swap :body`, operator `body`, at
  the body's first form) whose body becomes `nil`, as in cargo-mutants. It shows a function with no operator, or whose
  result no test checks. A leading `{:pre … :post …}` map with forms after it stays; only those forms become `nil`. An
  empty body or a lone `nil` gets none.
- **No mutant.** A definition's name, a `defmethod` dispatch value, and a `^:const` def, whose value callers copy. The
  report lists `^:const` defs apart.
- **Read like any other.** A definition under metadata, or in the `#?` branch Clojure reads.
- **Not mutated.** Metadata, attribute maps, `comment` blocks, `#_`, quoted code, and `#?` branches Clojure does not
  read. `defmacro`, `defmulti`, `defonce`, `defprotocol`, `defrecord` and `deftype`, which Clojure keeps from the first
  load. Top-level forms that are not definitions, whose effects would run again.
- **Load-time values.** A value that a `def` computes at load stays unchanged. A function called only then normally
  reports no coverage.

**Scope.** `-d` limits the run to the named top-level definitions. `-s REF` limits it to the lines the branch changed
since it left `REF`, committed or not, so `-s HEAD` mutates only the lines not yet committed. A body mutant counts when
any of its lines changed.

## How it runs the tests

The runner assumes the tests are isolated and deterministic.

1. **Baseline.** A first run of the tests records which tests call each function of every target, and each test's time.
   All targets in one JVM share it. A later run can [reuse](#baseline-reuse) the record.
2. **Plan check.** A definition's selected tests run without a mutation before any kill counts (see [Stages](#stages)).
3. **Mutants.** For each mutant, the runner evaluates the mutated form over the namespace, runs the tests that call that
   function until the first failure, and evaluates the original back.

A mutant whose outcome the cache holds does not run and gets no progress mark.

### Test order

- Selected tests run from fastest to slowest by baseline time. `clojure.test/test-vars` runs once-fixtures around each
  namespace, so namespaces go by the sum of their selected tests' times, then tests by time within each.
- `-a`, and a plan that runs every test, run each namespace as `clojure.test/run-tests` does, in the order of the test
  namespaces, without stages, and still stop at the first failure.
- A test that passes only after another test can fail in this order, and the mutant counts as killed. A random-order
  test runner finds such tests. Until a suite is isolated, use `-a`.

### Stages

- A selected plan splits into stages at 1, 10, 60 and 180 seconds of baseline time, then the rest. Any missing test time
  keeps one stage. `:plan-stages` lists each check.
- Each check runs all tests through that stage without a mutation before a kill in it counts. A later stage is checked
  only when a mutant passed all earlier ones. A survivor passes every stage.
- A failed check falls back to every test for the definition's remaining mutants.
- A check that loops stops the target with `:plan-stuck` (see [Stop reasons](#stop-reasons)).

[ADR 0017](adr/0017-check-a-definitions-tests-in-stages.md) and
[ADR 0020](adr/0020-check-a-definitions-tests-in-more-stages.md) explain the stages.

### When every test runs

- The function cannot be recorded: a `defmethod`, a `def` that holds data, or a function with a primitive type hint.
- A fixture calls the function.
- A test namespace has a `test-ns-hook`.
- The selected tests fail on their own.
- `-a` is given.

### Limits of test selection

- A test that only reads what another test wrote is not selected for the function that wrote it.
- A call that a background thread makes after its test ended counts for the test running then. Use `-a` there.
- A call through a [captured function](#captured-functions) is not seen.

**`--trust-coverage`.** A mutant whose plan is `:uncovered` gets `:no-coverage` with no load and no test. Omit this
option to check uncovered mutants with every test, even with `-a`. A plan of `:every` still runs every test. Since
selection can miss a call, this can be a false alarm, never a false kill. New JVMs get the option. The console and each
page give the count of such mutants.

### Captured functions

A full baseline looks for function copies: a var that holds another var's function, directly or one level deep in a map
key or value, a set or a vector. A copy hides calls from test selection and can change identity comparisons while calls
are recorded.

- A passing recording prints a warning with up to three `holder holds wrapped` pairs and points to the guide, which
  explains how to avoid copies. `:captured-functions` lists all. A reused baseline skips the scan.

### Spec instrumentation

- A function instrumented with `clojure.spec.test.alpha/instrument` is instrumented again after the mutant loads and
  after the original is back, with the options it got during the run. Spec checks run on the mutant.
- Instrumentation done outside a run, such as in a REPL, comes back without its options.

### Recording retry

- When recording makes the tests fail, or run past a `--baseline-timeout` or `--timeout` limit, the recording runs once
  more. A passing second recording is kept.
- When both fail, the tests run without recording (a plain run). When that passes, test selection is off: every mutant
  runs every test, none gets no coverage, and the run can take much longer. The console, EDN `:note` and page say why:
  the test and the first 20 lines of its output, or the limit.
- The run stops instead after a stuck recording, a recording past the default 10-minute limit, or a plain run that fails
  or times out.
- Worker recordings with `--jobs` follow the same retry rules, including after test failures.
- When a test fails and its fixture cleanup then reaches the limit, the note keeps the output from before the interrupt.

### Baseline jobs

`--jobs N` records the baseline in N worker JVMs. Mutants still run one at a time. Without it, or after an exact
baseline reuse, no worker starts.

- N is capped by units: a namespace with once fixtures or a `test-ns-hook` is one unit, even with no test vars. With no
  units, no worker starts.
- `-a` and an explicit `--timeout` keep the serial baseline and print why. `--baseline-timeout` does not.
- Worker startup and loading share a 300000 ms deadline.
- Accepted test work must sum below the baseline limit (default 600000 ms, or `--baseline-timeout`). Mutant limits use
  that sum, never parallel time. No limit is divided by N. Test-time shares describe work, so they never pass 100%.
- The baseline key holds the mode (`:serial` or `:jobs`) but not N. A jobs record can be reused at another N, never by a
  serial run.
- Children of `--jvm-per-target` and replacement JVMs get `--jobs`.
- A changed file, or a worker that does not confirm its shutdown, stops setup with exit 2.
- A worker gets its slot in the system property `mutacio.worker` and the variable `MUTACIO_WORKER`.
- Each worker writes stdout and stderr to `workers/<slot>.log` in the [cache folder](#cache). Passing tests' output is
  discarded unless `--show-test-output` is set. Worker lines have a timestamp and `[mutacio worker N]`. The next pool
  removes old logs.

**Worker failure.** A failure in launch, authentication, loading, a job or shutdown stops every worker. The run writes
no baseline record, runs no mutant and exits 2. A failed baseline never counts as a kill.

- The message names the phase and slot, with the exit code when available, a hint and the last ten log lines. Assertion
  failures show test output instead of the log tail. A timeout names the first stack frame outside `java.*`, `jdk.*` and
  `clojure.*`, when available.
- The EDN report gets [`:baseline-worker-failure`](#jobs-keys).

### Timeouts

| Limit             | Default                                         | Option                                       |
| ----------------- | ----------------------------------------------- | -------------------------------------------- |
| Baseline, per try | 10 minutes, also for the plain run              | `--baseline-timeout MS`, else `--timeout MS` |
| Plan check        | 1.5 × the full baseline's test time, plus 2 s   | `--timeout MS`, exactly MS                   |
| Mutant            | 1.5 × the same tests' unmutated time, plus 2 s  | `--timeout MS`, exactly MS                   |
| Retry             | 3 × the last checked stage's limit              | Disabled by `--timeout`                      |
| Stuck             | Threads still run half a second after the limit | None                                         |

- When all tests run, the unmutated time is the baseline's. For a stage, use the larger of its check time and the sum of
  baseline times through it. So a middle stage can time out a mutant that only slows a test.
- `--baseline-timeout` does not change mutant limits and is not in a cache key.
- A baseline timeout message names `--baseline-timeout` to raise the limit, or `--timeout` when that option alone set
  it.

**Retry.** A mutant past its default limit whose threads end within the half second runs again over all checked tests,
using three times the last checked stage's limit, even if an earlier stage timed out. A failure kills it. Another
timeout stays a timeout. A pass goes on to the next stage, so retries can repeat. The report and the cache keep
`:retried?` and `:timeout-ms`: a later timeout's limit, or else the latest retry's. An explicit `--timeout` or a stuck
run gets no retry.

The console and the page's source view say which mutants ran again.

**Hint.** For a timeout whose threads ended, the console's "Timed out" section and the page's source view show the limit
and a `--timeout` three times as large: "Its tests ran past 2400 ms. --timeout 7200 gives them more time." That helps a
slow test, not a loop. Run again with that value, `--baseline-timeout 600000` and `--fresh` to tell them apart.

### Stuck mutants

A mutant whose tests still run after the half second gets `:stuck? true`. Its outcome is `:timeout` unless a failure was
recorded first, which keeps it killed and scored. A timeout is not a gap, is not scored, and does not raise the exit
code, except for the stops below. Raise `--timeout` only when the tests are slow.

- **Handoff.** When mutants are left, the command's JVM runs the rest in new JVMs, one per target. The cache keeps the
  finished outcomes, also with `--fresh`, so each JVM runs only what is left. The console names the stuck mutant and how
  many are left.
- **Limits.** A target may start 5 new JVMs. After that, or when two JVMs in a row stop on the same mutant (no progress,
  such as a cache that cannot be written), it stops with exit 2, `:stop-reason :stuck` and the mutant id.
- **Stuck plan.** A check that loops with no mutation starts no new JVM and stops the target with exit 2.
- **Last mutant.** With no mutant left, no handoff is needed.
- **Files.** The [file guard](#file-guard) checks files around each new JVM.
- **Not reached.** `:unreached` names the definitions not reached and how many mutants. Run those with `-d`.
- **Threads.** The check finds a thread, such as a `future`, by the code on its stack. It misses one that runs only
  other code, one already running test or target code when the tests started, and a virtual thread.

[ADR 0016](adr/0016-keep-a-run-going-after-a-stuck-mutant.md) explains why the run goes on.

**Restore failure.** When the original cannot be put back, the target stops with `:stop-reason :restore-error`.
`:restore-error` holds the exception message or class. A stuck mutant starts no new JVM. It keeps `:stop-reason :stuck`
when mutants remain. A mutant that passed only some stages has no outcome: it stays unreached when no file changed, is
not cached, and runs next time. A mutant that passed every stage stays a survivor.

## Outcomes

| Outcome     | EDN            | Mark | Scored | Meaning                                                                                        |
| ----------- | -------------- | ---- | ------ | ---------------------------------------------------------------------------------------------- |
| killed      | `:killed`      | `.`  | yes    | A test failed, or the mutated form threw while it loaded.                                      |
| survived    | `:survived`    | `S`  | yes    | Every test passed. It may be an equivalent mutant, such as `first` for `last` on one item.     |
| no coverage | `:no-coverage` | `N`  | yes    | No test or fixture called the function in the baseline, and every test passes with the mutant. |
| unviable    | `:unviable`    | `U`  | no     | The mutated form could not be read or compiled.                                                |
| timed out   | `:timeout`     | `T`  | no     | The tests ran past the [limit](#timeouts).                                                     |

Skipped mutants go in the separate `:ignored` collection, with reasons and no `:outcome`. They do not run or count in
`:totals`.

- A failure is recorded before the run is cut short, so `thrown?` cannot hide it.
- With `--trust-coverage`, an `:uncovered` plan is enough for no coverage.
- No-coverage functions show once, under "No coverage", also one called only through a value stored at load.
- When a test fails or times out on a function's mutant, its other no-coverage mutants whose tests ran report
  `:outcome :survived`. Load-time failures do not establish coverage. Progress marks stay `N`.
- A test gap is a survivor or a no-coverage mutant.

**Score** = killed / (killed + survived + no coverage). The **covered score** leaves no coverage out.

## Reports

### Console

Console output is plain text, so a CI log reads the same as a terminal.

- **Baseline.** Tests, namespaces and time. A reuse prints `Baseline: reused the record of 559 tests.` A full baseline
  lists up to five test namespaces that take at least 20% of the time each.
- **Progress.** One line per definition: its name, a [mark](#outcomes) per mutant, its counts when it ends, and
  `[done/total]`. A definition whose mutants do not run in a row gets a new line each time.
- **Report.** Counts per definition and scores per target. What was not mutated or has no coverage, and why. Each
  survivor, unviable and timed-out mutant with its line. The count of mutants no test ran for.
- **Survivors.** Grouped by line. On the first 10 lines, matching source text shows as `- ` and each swap as `+ `, cut
  to 100 characters from 40 before the swap; the `- ` line shows again when a swap needs another part of it. Later
  survivors show only place and swap, then a line points to `--html` and `-r`, or to the files the run wrote. An example
  `--apply` command follows. Body survivors normally show only the original line.
- **Stops.** A line per restarted target with the mutant ids, and "Stopped early" with the reason.

**Killed only by other namespaces.** The console lists, under "Killed only by the tests of other namespaces", each
mutant that the target's own test namespace does not kill, with the test that did. The page says "Caught only by the
tests of other namespaces". It still counts as killed.

- The own test namespace is the target's name plus `-test`, such as `app.core-test`, when it is loaded. Without it, the
  list is empty.
- The selected own tests run again, or the whole own namespace for an all-tests plan. A pass, including an empty
  selection, sets `:own-tests-passed? true`.
- A mutant still running after its limit gets no second run, so it is in neither list.

### Test output

- Each test run keeps what tests write to `*out*`, `*err*`, `System.out` and `System.err`, also from threads they start,
  in one UTF-8 buffer.
- The console shows it only when the baseline fails.
- `--show-test-output` prints it as the tests run, to the console or to worker logs for worker tests. `clojure.test`
  reports, such as `FAIL` lines, stay hidden.
- A logging library that stored `System.out` or `System.err` before the first run still writes to the console.

### EDN report

`-r PATH` writes every mutant and its outcome. All times are whole milliseconds. The coverage record stays in the cache.

**Target keys.**

- `:target`, `:tests` (test namespaces), `:since` (the `-s` ref).
- `:definitions`: per definition, `:def`, `:mutants`, outcome counts, and `:tests`, its planned test list or `:every`.
  Execution can stop earlier. A mutant with `:tests-run? false` skipped tests. `:tests-run`: each definition's plan
  kind.
- `:mutants`: [mutant keys](#mutant-keys). `:ignored`: skipped mutants with their `:reason`.
- `:not-mutated`, `:const-defs`, `:not-covered`: definitions with no mutant, `^:const` defs, and definitions with no
  coverage. `:loaded-once` and `:other-forms`: forms not mutated, as the console's "Not mutated, loaded once" and "Not
  mutated, not a definition".
- `:unreached`: `{:def … :mutants n}` per definition not reached after a stop.
- `:totals`: `:mutants`, `:killed`, `:survived`, `:no-coverage`, `:unviable`, `:timeout` counts. `:score` and
  `:covered-score`: fractions, or nil.
- `:note`: why test selection is off. `:progress`: see [Compare](#compare-with-the-last-run).
- `:exit`: this target's [exit code](#exit-codes).
- `:duration-ms`: wall time across every JVM of the target. Shared setup counts in each target, so do not sum them.
- `:jvms`: one map per target JVM, in order: `:ms` (sums to `:duration-ms`), `:baseline-ms` (0 when none),
  `:baseline-reused?`, and `:start` (`:first`, `:stuck-mutant` or `:jvm-per-target`). Empty when the file guard stopped
  the target first. See `:baseline-worker-times` for workers. Top-level phase keys describe the last JVM, except
  `:plan-ms`, `:plan-stages` and `:unfinished-ms`:

  ```clojure
  {:target app.core :duration-ms 15300 :baseline-ms 100 :baseline-reused? true
   :jvms [{:ms 12000 :baseline-ms 8000 :baseline-reused? false :start :first}
          {:ms 3300 :baseline-ms 100 :baseline-reused? true :start :stuck-mutant}]
   :restarts ["parse/4:16/body->nil"]}
  ```

- `:restarts`: ids of mutants that started a new JVM.
- `:stopped`: why it stopped, in words. `:stop-reason`: see [Stop reasons](#stop-reasons). `:stuck-mutant`: the mutant
  id with `:stuck`, or with `:plan-stuck` the mutant whose check looped. `:restore-error`: the restore failure.
- `:lock-ms`: time to take the folder lock. Top level for one target, run level in a combined file, repeated in each
  `<target>.edn` of a folder.
- `:resource-locks`: `:machine-wait-ms`, `:core-wait-ms`, `:core-count` and `:core-fallback?` (no core lock).
- `:prepare-ms`: read the source and build scope. `:load-ms`: load the target. `:test-load-ms`: load the test
  namespaces.
- `:test-namespace-ms`: each test namespace's summed test time. Empty when no baseline was needed.
- `:plan-ms`: each definition's plan check time. `:plan-stages`: each definition's checks, with `:stage`, cumulative
  `:tests`, `:ms` and `:kind` (`:subset`, `:every` or `:stuck`). Stage numbers restart in each JVM. Both are absent when
  no check ran.
- `:unfinished-ms`: time of mutant runs that got no outcome. Absent when zero.
- `:report-prepare-ms` and `:report-write-ms`: report planning and earlier report writes.
- `:trace`, `:trace-origin-ms`: see [Trace keys](#trace-keys).

#### Mutant keys

- `:id`: definition, line, column and swap, such as `holds-focus?/490:43/remove->filter`. The cache uses it too.
- `:def`, `:row`, `:col`, `:end-row`, `:end-col`, `:from`, `:to`, `:swap`: where and what. `:from` and `:to` are
  strings.
- `:outcome`: an [outcome](#outcomes).
- `:killed-by`: the first test that failed. A fixture failure names none.
- `:own-tests-passed?`, `:stuck?`, `:retried?`, `:timeout-ms`, `:restore-error`: see above.
- `:at-load?`: failure while reading, compiling or evaluating the mutant. `:outcome` distinguishes `:unviable` from
  `:killed`.
- `:ms`: from load through restore, only for a mutant that ran in this command.
- `:tests-run? false`: `--trust-coverage` reported it with no test, with `:ms` near 0.
- `:since-last-run`: `:new` or `:still-open` on comparable gaps with an earlier outcome. See
  [Compare](#compare-with-the-last-run).

The cache also finds a mutant by its place: the hash of its top-level definition's text, its line and column inside it,
and its swap.

#### Baseline keys

Successful baseline and reuse steps have `:baseline-ms` and `:baseline-reused?`. Other keys appear when measured.

- `:baseline-ms`: the step's wall time, key, guard and cache work included, stored test time not.
- `:baseline-reused?`: true when the whole record was reused.
- `:baseline-write-check-ms`: time to check a matching record's files, folders and guard status, included in
  `:baseline-ms`.
- `:baseline-failure`: failure message, with `:exit 2`, `:stop-reason :baseline-failed`, empty `:mutants` and zero
  totals. Target `:duration-ms` and `:jvms` may be absent. Failed setup may include `:baseline-stages`,
  `:baseline-failed-work-ms`, worker/job times, resource locks and `:trace`, without the success keys or a complete
  stage sum.
- `:captured-functions`: a full baseline's sorted `[holder wrapped]` pairs, such as
  `[[app.handlers/saved app.core/handle]]`.
- `:baseline-stages`: measured wall phases. On success, they sum to `:baseline-ms`. Jobs add worker phases.
- `:baseline-recording-stages`: parts of `:recording-ms`, summed across attempts. Keep them separate from wall phases.

| Baseline stage                                    | Meaning                                                   |
| ------------------------------------------------- | --------------------------------------------------------- |
| `:cache-key-ms`, `:write-check-ms`                | Build key and read record; check allowed writes.          |
| `:guard-snapshot-ms`, `:guard-start-ms`           | File snapshots and checks before and after tests.         |
| `:record-targets-ms`, `:var-snapshot-ms`          | List recorded vars; save their state.                     |
| `:capture-scan-ms`                                | Find captured function copies.                            |
| `:recording-ms`, `:retry-restore-ms`, `:plain-ms` | Recording attempts; restore before retry; plain fallback. |
| `:git-ignored-ms`, `:cache-write-ms`              | Find ignored paths; save record.                          |
| `:worker-start-ms`, `:jobs-ms`, `:merge-ms`       | Start workers; run jobs; merge records.                   |
| `:other-ms`                                       | Remaining wall time.                                      |

| Recording stage                  | Meaning                                                |
| -------------------------------- | ------------------------------------------------------ |
| `:wrap-ms`, `:unwrap-ms`         | Install wrappers; restore functions and test metadata. |
| `:tests-ms`                      | Summed test times across recording attempts.           |
| `:fixtures-and-test-overhead-ms` | Fixtures, hooks and test-run overhead.                 |
| `:other-ms`                      | Remaining recording time.                              |

Nested tests can overlap in `:tests-ms`, making recording `:other-ms` negative.

#### Jobs keys

- `:baseline-worker-count`, and `:baseline-worker-times` and `:baseline-job-times`: per worker and per job. These
  overlap and stay out of the `:baseline-stages` sum.
- Job times: `:work-ms` includes job setup and all attempts; `:accepted-ms` is the successful attempt, fixtures
  included, used for mutant limits; `:failed-work-ms` counts failed attempts.
- Worker times: `:start-ms`, `:load-ms`, `:work-ms`, `:idle-ms`, `:stop-ms`, `:duration-ms`: startup, loading, job work,
  waiting, shutdown and total time. `:resource-waits`: `:machine-wait-ms` and `:core-wait-ms`.
- `:baseline-failed-work-ms`: failed attempts' work, or job wall time discarded when setup fails. Excluded from mutant
  limits and the cache.
- `:baseline-resource-locks`: worker reservation waits, with the same fields as `:resource-locks`.
- `:baseline-timing-hints?`: whether earlier test times were available to group jobs.
- `:baseline-worker-failure`: `:worker`, `:phase` (`:start`, `:load`, `:job`, `:stop` or `:exit`), `:job-id`, `:kind`
  (`:test` or `:timeout`), `:failed-test`, `:last-test` (the last test that started), `:timeout-frame`, `:waited-ms`,
  `:limit-ms`, `:exit-code` and `:log`. Unknown fields are left out. With no `:failed-test`, a fixture may have failed.
- Worker bookkeeping keys, such as `:generation`, `:run-id`, `:input-fingerprint`, `:capture-provenance` and
  `:baseline-transport-times`, are for debugging the runner.

#### Trace keys

`:trace-origin-ms` is the command's start in epoch ms, to put child times on one clock. `:trace` has:

- `:steps`: in start order, baseline and JVM start steps, and definition steps over 1000 ms.
- `:small-steps`: shorter definition steps, grouped by `[jvm kind definition]`, with `:count`, `:ms`, `:test-count` and
  `:slowest-test`.

A step has `:kind` (`:baseline`, `:plan-check`, `:mutant` or `:jvm-start`), `:jvm` (the command JVM is 1), `:start-ms`
(since the command began), `:ms` and `:test-count`. Plan checks add `:def` and `:stage`. Mutant steps add `:def` and
`:mutant`. Results add outcome keys or a check's `:decision` when available. `:slowest-test` (`{:test sym :ms n}`) is
optional.

Worker steps have `:work? true` and `:worker`, and overlap the main baseline step. Only worker baseline steps have
`:job`. A shared baseline's steps repeat in each target. A killed process leaves no record of its current step.

### Reports of several targets

With several distinct target namespaces, a `-r` path that ends in `.edn` names one file for the run:

```clojure
{:targets [{:target app.core :exit 0 :duration-ms 120 :totals {:mutants 2 :killed 2}}
           {:target app.util :exit 1 :duration-ms 80 :totals {:mutants 1 :survived 1}}]
 :totals {:mutants 3 :killed 2 :survived 1 :no-coverage 0 :unviable 0 :timeout 0}
 :exit 1
 :duration-ms 250}
```

- `:targets` holds the target reports in run order. `:totals` sums them. `:exit` and `:duration-ms` are the run's.
- After each target, the file is replaced with `:partial? true`, `:targets-pending` (the namespaces left, in order) and
  `:exit 2`. The final write removes these.
- A run that stops early still writes it. A child with no report shows zero counts and `:stopped`.
- Any other `-r` path names a folder of `<target>.edn` files. `--html` names a folder of `<target>.html` pages. These
  are written after their own target, with no partial markers.
- A folder at a path ending in `.edn` stops the run before it starts.
- One distinct target namespace writes each report at its given path, once, even with repeated CLI targets.

### Report files

- Only the command's JVM writes your reports and pages, at target boundaries, including after a handoff. The deferred
  paths below wait until the whole run ends.
- Before loading namespaces, the run follows symlinks and removes each report destination and its reserved
  `.mutacio.tmp` sibling, even outside the project. A path it cannot remove stops setup. In the default JVM mode, a
  missing target source leaves earlier reports in place. `--jvm-per-target` clears these paths before its children check
  for missing sources.
- Each report goes to `<report-path>.mutacio.tmp`, then moves over its path. The file guard skips both.
- A report or page under a path the [cache key](#cache-key) hashes, or under a classpath folder in the working folder,
  is written only when the whole run ends. Use a path outside them, such as `mutation/`.

### The page

`--html FILE` writes a page that needs no network.

- It leads with the test gaps. Survivor cards show the original and changed lines, a likely reason, tests and `--apply`
  commands. No-coverage cards show an explanation and line range, with no `--apply` command.
- The reason is a guess that starts with "Likely". Every surviving `first`/`last` swap gets the tag "May be harmless".
  It is harmless, for example, when the collection can never hold more than one item.
- Then come tables by function and by test, and the source. The function table's Time (ms) column sums its mutants'
  `:ms`, blank when none ran. A small list shows `:test-namespace-ms`. The page counts the mutants no test ran for.
- Its plain words, such as "planted bug" for a mutant, map to the usual ones in the guide's
  [Words](mutation-testing.md#words).

## Skip markers

- `; mutate: skip OPERATOR: REASON` after a line, or on the line above it in the same form, leaves out every mutant for
  that operator on the line. Other operators still run. OPERATOR is the code as it is now, the mutant's `:from`: `last`
  in `491:38  last -> first`, a number's digits (`; mutate: skip 0: REASON`), or `body`.
- A `body` marker goes on the line where the body's first form starts.
- Only real comments count, not the same words in a string or docstring.
- `:mutate/skip "REASON"` on a definition's name, or in a `defn`'s attribute map, leaves out all its mutants. Reasons
  merge as `defn` merges metadata: the attribute map wins over the name, a map after the last arity over one before the
  parameters.
- `:mutate/skip "REASON"` on an `ns` name or in its attribute map leaves out the namespace when no target is named. The
  run prints the namespace and reason. A named target runs anyway.

```clojure
(ns app.server
  "Start and stop the HTTP server."
  {:mutate/skip "starts a real server on a port"}
  (:require …))
```

- Skipped mutants do not run, are not scored, and are listed as ignored with the reason.
- The run stops on a comment that looks like a marker but is not one, a `:mutate/skip` with no reason string, and one on
  a form the runner does not mutate.
- A marker that matches no mutant, or has no code after it in its form, prints a warning.

## Apply and restore

- `--apply 'ROW:COL:OPERATOR'` writes one mutant into the file and runs nothing. OPERATOR is the mutant's `:from`, as
  for [skip markers](#skip-markers). It keeps the old text in `.mutate-applied.edn`. `--restore` puts it back.
- Both exit 0 when done, or 2 when they cannot finish.
- While a mutant is applied, a second `--apply` or a run stops at once with exit 2 and asks for `--restore`. If
  `--restore` cannot finish, delete `.mutate-applied.edn` once you have what you need from it.
- Both replace the whole file and keep its permissions.
- `--restore` leaves alone a file that changed after the apply. When you put it back by hand, it only clears the kept
  text.
- The operator picks between two mutants at one place: in `(defn width [] 80)`, `'2:16:body'` and `'2:16:80'`.
- [ADR 0003](adr/0003-mutation-test-undo-apply-with-a-kept-copy.md) explains the kept copy.

## Cache

A run writes `<target-ns>.edn` in the cache folder after each outcome, with a safe write, so a killed run keeps what it
finished. The cache folder is `.mutate-cache/` in the working folder, or the path in the system property
`mutacio.cache-dir` (`-J-Dmutacio.cache-dir=DIR`). It holds:

- `<target-ns>.edn`: outcomes, and the last run for the comparison.
- `.baseline-<hash>.edn`: [baseline records](#baseline-reuse).
- `reports/<target>.edn`: reports of `--jvm-per-target` children and new JVMs.
- `workers/<slot>.log`: [worker logs](#baseline-jobs).

Add `.mutate-cache/` and `.mutate-applied.edn` to `.gitignore`.

- A run with no outcome, such as a failed baseline, leaves the cache as it was.
- A cache that cannot be read prints a warning, is not used, and is replaced by the first outcome.
- A key that cannot be made, or a cache write that fails, prints a warning and disables caching. `--jobs` still needs a
  writable cache folder for logs; set `-J-Dmutacio.cache-dir=DIR` if needed.
- Two worktrees that share one cache folder must not run the same target at once: the last write wins.

### Cache key

The key hashes:

- every file under `src/`, `test/`, `dev/`, `resources/`, `test-projects/` and `docs/`, `deps.edn`, `README.md`, and
  classpath folders under the working folder, by path, length and bytes. In git, only files git sees. Outside git, or
  when git lists none, all but `.git/` and `.mutate-cache/`;
- the run's test namespaces (named with `-t`, or found by `--test-dir` and `--test-regex`) in order, since a test can
  change state that a later one reads;
- the runner's sources, `mutacio/*.clj` except `html.clj`;
- `-a` and `--timeout`.

With the same key:

- each cached outcome is reused, stuck timeouts included, and only the other mutants run. `-d` and `-s` runs share one
  cache;
- when every mutant in scope of every target is cached, no test runs, not even the baseline. Otherwise one baseline
  serves all targets;
- an outcome with `:tests-run? false` is not reused, so a run without `--trust-coverage` runs it. The last run's gaps
  can still include it;
- a timeout cached by an older runner cannot skip the retry, also with `--iterate`.

### Baseline reuse

The cache keeps up to eight `.baseline-<hash>.edn` records: the current one and the seven newest others.

- **Key.** Runner version, classpath, target and test namespaces in order, `-a`, `--timeout`, mode (`:serial` or
  `:jobs`), and the files the cache key hashes. One changed byte changes it.
- **Reuse.** Only when every file the baseline was allowed to write still has its hash, and every folder it made still
  exists. There is no partial baseline. The record gives test times and the writes the file guard allows.
- **Fallback.** A plain baseline after two failed recordings is stored too, with test selection off.
- **Problems.** An unreadable record or a failed write prints a warning. When every outcome is cached, no record is
  read.
- **`--fresh` and new JVMs.** The first JVM records a new baseline. Replacement JVMs and `--jvm-per-target` children
  reuse it.

[ADR 0018](adr/0018-reuse-the-baseline-when-no-file-changed.md) explains baseline reuse.

### Iterate

`--iterate` needs only the same test namespaces, runner and options. It reuses killed, timed-out and unviable outcomes
by place.

- After a change, it runs the full baseline, the mutants of changed definitions, and the survivors and no-coverage
  mutants of the rest.
- A definition with only reused outcomes shows the tests the baseline saw call it, kept in the cache.
- It prints how many outcomes it kept.
- On unchanged sources, it resumes, with no baseline when nothing is left. The cache marks reused outcomes as trusted,
  and in the EDN report they have no `:killed-by` and no `:own-tests-passed?`. A run without `--iterate` runs them
  again.

### Compare with the last run

In every mode, a run that prints its report keeps it in the cache by place, with its sorted test namespaces and `-a`. A
target compares with its last run when both used the same test namespaces, in any order, and the same `-a`.

```text
Since the last run: 1 gap closed, 2 new, 3 still open, 7 open now were not run last time.
```

- **New**: run last time, not open then. **Still open**: open last time too. **Closed**: open last time, caught now.
  **Not run last time**: no earlier outcome.
- `--fresh` replaces the outcomes but keeps the last run, so the comparison still works.
- Comparable gaps with an earlier outcome get console and page tags and an EDN `:since-last-run`. `:progress` is
  `{:closed [ids] :new n :still-open n :not-run-before n}`.
- Other tests or `-a`: "Not compared with the last run: it ran other tests." and
  `:progress {:not-compared :other-tests}`. A cache from an older runner prints this line once.
- With no last run there is no comparison.

## File guard

A mutant can make a test write into the project. The runner restores only the code, so it stops the run instead.
[ADR 0007](adr/0007-mutation-test-stop-when-a-test-changes-a-file.md) and
[ADR 0008](adr/0008-mutation-test-guard-skips-what-git-ignores.md) explain why.

**Checks.** Before and after the baseline, after each mutant that loaded, and around each new JVM, it compares every
path, and each file's size and time of change, with the last unchanged snapshot.

- Each target starts from a new snapshot, so earlier reports do not count.
- A file the baseline wrote counts as changed only when its bytes change. An unreadable file counts as changed.
- An unviable mutant gets no snapshot, so what a macro writes there is blamed on the next mutant that loads.

**Skips.**

- `.git/` at the root, the cache folder, and the [report paths](#report-files).
- Editor files: folders `.lsp/`, `.clj-kondo/.cache/`, `.clj-kondo/imports/`, `.clj-kondo/inline-configs/`, `.idea/`,
  `.calva/`; names `*.swp`, `*.swo`, `4913`, `.#*`, `#*#`, `*~`, `.DS_Store`, `.nrepl-port` at any depth.
- After the baseline, what git ignores.
- Outside a git work tree, or when git fails: `.cpcache/` and `.shadow-cljs/`, with a note.

**Stops.** During mutation or a JVM handoff, a new, changed or deleted path stops the run with exit 2 and
`:files-changed`. When the check itself throws, it stops with `:file-check-failed`. No later mutant or target runs, in
any JVM mode.

- The message names the mutant's `:id` and up to 10 paths, files first.
- The run does not undo the files. The cache drops the mutant's outcome, so it runs next time.
- When the cache cannot be written, the message says to delete the cache file or run with `--fresh` before you trust the
  next run.

A file change during a parallel baseline gives `:baseline-failed`. With `--jvm-per-target`, later targets can still run
against the changed files.

**Recover.** Restore or delete the changed files, and make tests create temporary folders with
`Files/createTempDirectory`. When your editor saved a file during the run, run again.

## Exit codes

| Code | When                                                                                                    |
| ---- | ------------------------------------------------------------------------------------------------------- |
| 0    | Finished, and no mutant survived or had no coverage. Also `--help`, and `--apply` or `--restore` done.  |
| 1    | Finished, and at least one mutant survived or had no coverage.                                          |
| 2    | Could not start, or stopped early. Also a usage error, and `--apply` or `--restore` that cannot finish. |

A timeout, stuck or not, and an unviable mutant do not raise the code. A run of several targets exits with the worst
target code.

### Stop reasons

Read why a run gave 2 in the console line "Stopped early: …" or the setup message, or in `:stopped` and `:stop-reason`
of the EDN report.

| `:stop-reason`        | What happened                                                                                           | What to do                                                                                                  |
| --------------------- | ------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| `:baseline-failed`    | Tests failed or timed out with no mutant, a worker failed, or files changed during a parallel baseline. | See [Recording retry](#recording-retry), [jobs](#baseline-jobs) or [File guard](#file-guard).               |
| `:stuck`              | 5 new JVMs, no progress, or a stuck mutant whose restore failed with mutants remaining.                 | Read `:stuck-mutant`. After no progress, check cache warnings and make the cache writable before rerunning. |
| `:plan-stuck`         | A definition's tests loop with no mutant.                                                               | Fix those tests, or raise `--timeout`. Each run stops here until then.                                      |
| `:restore-error`      | The original could not be put back.                                                                     | Run again. Finished outcomes are cached.                                                                    |
| `:files-changed`      | A file changed during mutation or a JVM handoff.                                                        | See [File guard](#file-guard). The mutant runs again next time.                                             |
| `:file-check-failed`  | The file check threw.                                                                                   | Check the working folder. The mutant runs again next time.                                                  |
| none, with `:stopped` | A `--jvm-per-target` child crashed, wrote no report, or hung.                                           | Read the child's output in the console.                                                                     |

Setup stops with exit 2 and a message, before any report: a usage error, a held [folder lock](#folder-lock), a test
folder that cannot be read, a report path the run cannot remove, or a mutant still applied.
