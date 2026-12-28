# Reference

[← back to the README](../README.md)

Every option, outcome and file of the runner. [The guide](mutation-testing.md) explains why and how to read the report.
The examples come from [cljs-patrol](https://github.com/olecve/cljs-patrol), the project the runner started in.

## Command

```bash
clojure -M:test:mutate [TARGET …] [options]
clojure -M:test:mutate TARGET-NS --apply 'ROW:COL:OPERATOR'
clojure -M:test:mutate --restore
```

Every command first takes the lock for its canonical project folder, including `--apply`, `--restore` and `--help`. A
second command in that folder stops immediately with exit code 2 and this message, with the folder's path:

```text
Another mutacio run uses this folder: /path/to/project. Wait for it, or run in another worktree.
```

Locks live outside the project in `~/.cache/mutacio/locks/<host>/`, so separate hosts with a shared home folder stay
apart and a read-only project works. The system property `mutacio.lock-dir` takes priority over the environment variable
`MUTACIO_LOCK_DIR`. Either override must be an absolute path and names the complete lock folder, for example a local
folder shared by containers on one host. Use a file system that supports shared and exclusive `FileChannel` locks
between processes.

Each canonical project path is hashed with SHA-256 to name `<hash>.lock` and `<hash>.live`. The command holds the first
file exclusively. Every process in its run holds the second file shared. A new command must take both files exclusively,
so children keep the folder taken after a parent is killed, until the last child ends. Children get the file paths and a
run token through `mutacio.folder-lock`, read only by the command entry point. Per-target and replacement children also
receive the parent's core paths through `mutacio.core-paths`. They take no second exclusive owner lock. A command
releases its locks when it ends or throws; shutdown and the operating system also release them. The files stay on disk
and must not be deleted while a run is active. Their presence alone does not mean a run is active.

A target is a namespace or a qualified name, such as `my.app.core/parse-line`. The qualified name selects only that
definition, as `my.app.core -d parse-line` does. Names of one namespace make one target. Each namespace runs in the
order it first appears, with only its own names:

```bash
clojure -M:test:mutate my.a/f my.a/g my.b/h -s HEAD
# my.a with -d f -d g, then my.b with -d h
```

A plain namespace selects the whole namespace, even beside a qualified name of that namespace. `-d` adds names when
there is exactly one target namespace. With several namespaces, use qualified names instead of `-d`. An unknown name
stops the run, as an unknown `-d` name does. `--apply` takes one namespace and rejects qualified names. Reports name the
namespace, and each target keeps its own scope, cache and reports in both JVM modes.

With no target, the run finds every namespace under `--src-dir`, by default `src/`, as it finds test namespaces, and
leaves out each one whose `ns` form has `:mutate/skip` (see [Skip markers](#skip-markers)). The targets run one after
the other in one JVM, with one baseline for all targets. Each target keeps its own cache file and report. A run of more
than one target ends with the totals of each and of all. A stuck mutant hands the remaining work to child JVMs, one per
target, so the looping thread cannot disturb it. Other early stops stop the run. The exit code is the worst of the final
target reports. With more than one target, `-r run.edn` writes one file for the whole run. It holds `:targets`,
`:totals`, `:exit` and `:duration-ms`. A path without `.edn` at the end names a folder with one `<target>.edn` per
target. `--html` names a folder with one `<target>.html` per target.
[ADR 0010](adr/0010-run-several-targets-in-one-command.md) explains the run of several targets, and
[ADR 0015](adr/0015-write-the-reports-of-a-run-of-several-targets.md) its report files.

`--jvm-per-target` runs each target in a JVM of its own, one after the other, so a target cannot change the outcomes of
the next one. Each child JVM gets the classpath and the JVM options of the command, such as `-J-Dapp.env=test` or the
`:jvm-opts` of an alias, but not the options that start a debugger (`-agentlib:jdwp`, an `-agentpath` to the JDWP
library, `-Xrunjdwp` and `-Xdebug`) or JMX (`-Dcom.sun.management.…`, such as `jmxremote.port` or a `config.file` that
sets it), since the parent JVM holds their port. The options of `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and
`_JAVA_OPTIONS` are among them, so the child does not get these variables, and gets each option once. Each child prints
its output as it runs, in UTF-8, so a process that a child starts, and a message that the JVM writes itself, such as
`-Xlog` output, must be UTF-8 too or show wrong characters. Each child writes its EDN report to `reports/<target>.edn`
in the cache folder and gets no `--html`. The parent writes the user reports and pages from the final summaries. The run
ends with the totals. With several targets and `-r run.edn`, the parent builds the one file from the final child
reports. When a child stops at a stuck mutant, the parent starts a new child for that target, up to 5 times per target.
The cache reuses saved outcomes when the key matches, including the stuck timeout. With `--fresh`, a replacement reuses
only the outcomes this command saved. After the limit, the target stops with exit 2. Other early stops end only that
target, and the next target runs, but the exit code is 2. A child counts as stopped early when it ends without a report,
such as when it crashes, when its exit code does not match its report, or when it still runs 30 s after it wrote its
report, and the run ends it. When a process that a child started still holds the child's output 30 s after the child
ended, the run goes on without the rest of that output. A target that stops because a test changed a file or the file
check failed stops the whole run, since every child works in the same folder. Each child starts the JVM and loads the
namespaces. The first child that needs a baseline records it for all targets; later children reuse that record when its
key matches, including with `--fresh`. JVM startup and loading still make this mode take longer. The same command with
`--fresh` in the two modes gives the same outcomes, unless one target changes the state of a later one.

The run knows only the test namespaces it loads. With no `-t`, it loads every namespace under `--test-dir` whose name
matches `--test-regex`: by default every namespace under `test/` whose name ends in `-test`. The name comes from the
file's path, as `require` finds it, so `test/my/app_test.clj` holds `my.app-test`. Hidden files and folders are skipped.
A link to a folder outside the test folder is followed, but not one to a folder inside it, and a loop of links ends. A
folder that cannot be read or entered stops the run with exit 2, so it does not run part of the tests. Give `-t` to name
the test namespaces instead, for example to make the baseline shorter. When `-t` leaves out namespaces the default
search finds, the console says how many. A gap may be one that a left-out test closes. Only the named tests run.

| Option                       | What it does                                                                                                    |
| ---------------------------- | --------------------------------------------------------------------------------------------------------------- |
| `-h`, `--help`               | Print the usage and options, then exit 0. Takes priority over every other argument.                             |
| `-t`, `--test NS`            | A test namespace to run. Give it once per namespace.                                                            |
| `--test-dir DIR`             | With no `-t`, a folder that holds test namespaces. Give it once per folder. Default `test`.                     |
| `--test-regex REGEX`         | With no `-t`, run only the test namespaces whose names match. Default `-test$`.                                 |
| `--src-dir DIR`              | With no target, a folder that holds the target namespaces. Give it once per folder. Default `src`.              |
| `-d`, `--def NAME`           | Mutate only this definition of the one target namespace. With several, use `ns/name` targets.                   |
| `-s`, `--since REF`          | Mutate only the lines the branch changed since it left this git ref, such as `main`.                            |
| `--timeout MS`               | The time limit of one test run. See [Timeouts](#timeouts) for the defaults.                                     |
| `--baseline-timeout MS`      | The baseline limit only, in positive whole milliseconds. Default `--timeout` or 10 minutes.                     |
| `--jobs N`                   | Record the baseline in N worker JVMs, at most the available jobs. Whole number at least 1; mutants stay serial. |
| `-r PATH`, `--report PATH`   | Write EDN. With several targets: one file if the path ends in `.edn`, else a folder of reports.                 |
| `--html FILE`                | Write the report as an HTML page that leads with the test gaps.                                                 |
| `-a`, `--all-tests`          | Run every test for each mutant in the usual order, without stages. Use when namespaces share setup or cleanup.  |
| `--trust-coverage`           | Report mutants with an `:uncovered` plan as no coverage without running tests. Test selection can miss calls.   |
| `--show-test-output`         | Print what the tests write as they run.                                                                         |
| `--jvm-per-target`           | Run each target in a JVM of its own, one after the other.                                                       |
| `--fresh`                    | Run every mutant again and replace the cached outcomes.                                                         |
| `--iterate`                  | Reuse the caught and unviable outcomes after a change. See [Iterate](#iterate).                                 |
| `--apply 'ROW:COL:OPERATOR'` | Write the mutant at this place into the file, and run nothing. Needs no `-t`.                                   |
| `--restore`                  | Put back the code that `--apply` replaced. Needs no target.                                                     |

`--fresh` and `--iterate` cannot be given together, and neither can `--apply` and `--restore`, or `-t` and the two test
search options.

## What it mutates

It changes the code under test, never the tests. It swaps one operator at a time in a `def`, `defn`, `defn-` or
`defmethod` of the target namespace, such as `when` for `when-not`, `<` for `<=`, `some` for `every?` or `true` for
`false`.

- **Numbers.** An integer literal written in decimal changes too, in function code: a `defn`, `defn-` or `defmethod`
  body, or a `def` whose value is a `fn` or `#(…)`. `0` and `1` swap, and any other goes up by one, such as `-1` to `0`.
- **Body mutants.** Each arity of function code also gets a body mutant (`:swap :body`), except a `#(…)`. Its whole body
  becomes `nil`, as cargo-mutants does for Rust, so a function with no operator, or one whose result no test checks,
  still shows up. Its operator is `body`, and it sits at the body's first form. A leading `{:pre … :post …}` map with
  forms after it stays, and only the forms after it become `nil`. An empty body or a lone `nil` gets none, since it
  already gives nil.
- **No mutant.** A definition's name, a `defmethod` dispatch value and a `^:const` def, whose value callers copy, get no
  mutant. The report lists `^:const` defs apart.
- **Where it reads.** A definition under metadata or in the `#?` branch Clojure reads counts like any other. Metadata,
  attribute maps, `comment` blocks, `#_`, quoted code and `#?` branches Clojure does not read are not mutated.
- **Forms it leaves alone.** `defmacro`, `defmulti`, `defonce`, `defprotocol`, `defrecord` and `deftype` are not
  mutated: Clojure keeps them from the first load, or other code captures them then. Top-level forms that are no
  definition are not mutated either, since their effects would run again with every mutant.
- **Load-time values.** A value a `def` computes when the namespace loads keeps the original, so a mutant only it
  reaches survives.

`-d` limits the run to named top-level definitions. `-s REF` limits it to the lines the branch changed since it left a
git ref. A body mutant counts when any of its lines changed.

`-s` counts the changes in the working tree, committed or not; `-s HEAD` mutates only the lines not yet committed.

## How it runs the tests

A first run of the tests, the baseline, records which tests call each function of every target and the time of each
test. All targets in one JVM share this baseline. Later runs reuse the whole record when its full key matches and
`--fresh` is absent. With `--fresh`, the first JVM that needs a baseline records a new one; later JVMs of the same
command reuse only records made by that command, with a matching key. A changed key can need another full baseline.
Otherwise every baseline test runs. Tests are assumed isolated and deterministic. Stage checks still run selected tests
without a mutation before any kill counts. Then, for each mutant, the runner evaluates the mutated form over the
namespace, runs the tests that call that function until the first failure, and evaluates the original back.

The selected tests run from fastest to slowest by their baseline times. `clojure.test/test-vars` groups tests by
namespace, with once-fixtures around each group. So the runner orders namespaces by the sum of their selected tests'
times, then tests within each namespace by time. Ties use namespace or test names. A test with no recorded time runs
last in its namespace, by name, and adds nothing to its namespace's total. A fast failure avoids running slower tests.
The checks of a selected plan without a mutation use this same order. `-a`, and a plan that runs every test, run each
test namespace as `clojure.test/run-tests` does, in the order of the test namespaces, without stages. It still stops at
the first failure.

The runner assumes that each `deftest` is isolated: it sets up the state it needs and does not rely on state that
another `deftest` changed, such as an atom, a system property or a file. Selected tests run in an order of their own, so
a test that passes only after another test can fail without the mutant, and the mutant counts as killed. A test runner
that runs tests in a random order finds such tests. Until a suite is isolated, `-a` runs every test for each mutant in
the usual order, without stages.

A selected plan keeps the order of its tests and splits at 1, 10, 60 and 180 seconds of baseline time, counted from the
start of the list, then the rest. A unit is one test, or a namespace group with `:once` fixtures. Namespaces with only
`:each` fixtures can split. A stage ends before the unit that would pass its budget, but holds at least one unit. A
large unit skips the budgets it passes. A short plan has fewer stages. A plan with missing test times keeps one stage.

The runner checks the first stage once without a mutation. It checks a later stage only when a mutant passed all the
earlier stages. Each check runs every test from the start of the list through that stage, in order. A failed check falls
back to every test for this and the rest of the definition's mutants in that JVM. A replacement JVM after a stuck mutant
checks the plan again. A check whose threads stay stuck stops the target with `:plan-stuck`. If the mutant already ran a
stage, the runner first looks for changed files. A file change stops the run with `:files-changed` instead, and a
failure of the file check stops it with `:file-check-failed`. A stuck first check gets no file check, since the mutant
has not run. A restore error stops the target before another check. The first mutant that needs a new check replays all
checked tests afterward, since the check may have changed test state. Later mutants run the checked stages in order
while the mutant stays loaded, each test once. A survivor passes every stage.

Each definition checks its own stages. Checks are not shared across definitions: a mutant can leave shared test state
dirty between them, even when their ordered test lists are equal.

Evaluating a form replaces the function that `clojure.spec.test.alpha/instrument` wrapped. So when the function was
instrumented before the mutant, the runner instruments it again after the mutant loads, and again after the original is
back. Its spec checks then run on the mutant, and stay on after the run. The baseline does the same when a test or
fixture instruments a function while its calls are recorded. Spec does not keep the options of `instrument`, such as
`:spec`, `:stub` and `:replace`, so the runner records the options each function gets, from before the test namespaces
load to the end of the run, fixtures included, and gives them again. It keeps only the entries that spec used: those
under the symbol the call gave. A function that has an `fdef` but is not instrumented stays as it is. Instrumentation
done outside a run, such as in a REPL that loaded the tests first or instrumented a function again, has no recorded
options, so the runner instruments it again without them.

Each recording wraps the function the var holds, including an existing spec wrapper or replacement. Before the first
recording, the baseline saves each wrapped var's root, spec entry and recorded options. Before a retry, it restores all
three, including removing entries that were absent. The retry starts with the same target state as the first recording.
It keeps options set while the tests loaded, and `unstrument` still removes the checks. A plain fallback starts after
the second recording's usual cleanup.

Every test runs instead in these cases:

- the function cannot be recorded: a `defmethod`, a `def` that holds data, or a function with a primitive type hint;
- the function is called from a fixture;
- a test namespace has a `test-ns-hook`;
- the selected tests fail on their own;
- `-a` is given. It still stops at the first failure.

With `--trust-coverage`, a mutant whose plan is `:uncovered` gets `:no-coverage` at once. The runner does not load it or
run a test. Without the option, it runs every test as before. A plan of `:every` still runs every test with the option,
including when recording could not track the definition or a fixture called it. Child JVMs and replacements after a
stuck mutant get the option too.

Test selection can miss a call, such as through a function value that a `def` captures at load time. With this option,
the runner can report no coverage for a mutant that a test would kill. That is a false alarm, never a false kill. Omit
`--trust-coverage` to check such mutants with every test.

A test that only reads what another test wrote is not selected for the function that wrote it. A call that a background
thread makes after its test ended counts for the test running then. Use `-a` for such a namespace.

If recording the calls makes the tests fail, or run past a limit given with `--baseline-timeout` or `--timeout`, the
recording runs once more. A second pass keeps its record and test times. The console says that the first recording
failed and the second passed. It names the first failure's test and shows its output, or gives the time limit. If both
recordings fail, the tests run without the record. A plain pass lets mutation testing go on. Each target's console
report, EDN report and page say why both recordings failed: the test symbol and output, or the limit in milliseconds.
The note says that the recording failed twice, every mutant now runs all N tests, and none is reported as having no
coverage. The plain run's time sets the default mutant timeout. This fallback can take much longer because test
selection is off.

If a test fails before its fixture cleanup reaches the limit, the note keeps its output from before the interrupt.

A stuck recording stops the run before another attempt. A recording past the default 10-minute baseline limit, with
neither `--baseline-timeout` nor `--timeout`, also stops it. A plain run that fails or times out stops it with the usual
baseline error.

### Timeouts

A mutant's tests may run 1.5 times as long as the same tests ran without a mutation, plus 2 s. For every test, that time
comes from the baseline. For each stage of selected tests, it is the larger of that stage's unmutated check time and the
sum of the baseline times of all tests through that stage. A mutant run uses its stage's limit. A replay uses the new
check's limit. A middle stage can time out a mutant that only slows a test, even if the full plan's longer limit would
let it pass. This outcome is reported as a timeout. A test with no recorded time adds nothing to that sum, so the plan
check still sets a lower bound. The baseline itself may take up to 10 minutes. `--timeout MS` replaces both limits with
exactly MS. `--baseline-timeout MS` sets only the baseline's limit, for each recording attempt and the plain fallback.
With both options, `--baseline-timeout` sets the baseline's limit and `--timeout` sets mutant and plan limits. Both
options take a positive whole number of milliseconds.

`--baseline-timeout` leaves mutant limits, their second run and plan checks unchanged. The default mutant timeout still
comes from the accepted baseline's measured time. A baseline timeout message names `--baseline-timeout` to raise the
limit, or `--timeout` when that option alone set it. Child JVMs, including replacements after a stuck mutant, get
`--baseline-timeout`. It stays out of both the outcome and baseline cache keys.

When a mutant run passes its default limit and its threads end within the half-second grace, it retries once. The retry
runs all checked tests, from the start through the last checked stage, with three times that check's limit. It never
runs an unchecked test. A test failure kills the mutant, another timeout stays a timeout, and a pass continues with the
next stage or survives when every stage passed. A successful retry can lead to more checks and retries. The report and
cache keep the final outcome, whether any run retried, and the limit that applies: a later timeout's limit, or otherwise
the latest retry's limit. An explicit `--timeout` or a stuck run gets no retry. After a failed check falls back to every
test, a retry runs every test. Its limit is three times the all-tests mutant limit calculated from the measured
baseline.

The check for a kill by only another namespace's tests runs all own tests in the full selected list. Until the last
stage is checked, its limit is the larger of the mutant run's limit and the all-tests mutant limit. The runner
calculates the all-tests mutant limit from the measured baseline, including fixtures. After the last check, it is the
larger of the mutant run's limit and that check's limit. An explicit timeout stays fixed.

For a timeout whose threads ended, the console's "Timed out" section and the page's source view show the limit the tests
passed and a `--timeout` value three times as large. For example: "Its tests ran past 2400 ms. --timeout 7200 gives them
more time." This gives a slow test more time; it does not promise a loop will end. Run again with that value and
`--fresh` to tell them apart.

If a mutant's tests still run half a second after the timeout, it is marked `:stuck? true`. An endless loop in a mutant
is expected and counts as caught. Raise `--timeout` only if the tests are slow. When another mutant is left in the
batch, target or a later target, the run continues in a new JVM. In a plain run, the command's JVM loads and mutates no
more code. It runs the rest in new JVMs, one per target, and waits for them. A target may start at most 5 new JVMs after
stuck mutants. After that it stops with exit 2. The cache keeps the caught timeout and the other finished outcomes, so
each new JVM runs only what is left. A stuck plan, whose tests loop with no mutation, starts no new JVM: the tests would
loop there too. It stops the target with exit 2, as before.

A failed restore also stops the target, even when the mutant is stuck. The summary keeps the failure in
`:restore-error`, a string with the exception message, or the exception class when no message is set. A mutant that
passed only some stages before its restore failed has no outcome. It stays unreached when no file changed, is not
counted as a survivor or cached, and runs again on the next run. A mutant that passed every stage keeps its survivor
outcome even if its restore failed. If two JVMs in a row stop on the same stuck mutant, the target stops with exit 2 and
names the mutant. The run made no progress, such as when the cache could not be written.

In a plain run, the command keeps its file guard from its own baseline. It checks before the first new JVM, after each
new JVM ends, and before the next target starts. A changed file or a failed file check stops the whole run with exit 2
and drops the handoff mutant's cached outcome. A failed check gives `:file-check-failed`, a safe description of the
failure, and a warning to check the working directory before running again. The run still writes its reports. Failure
inspection is bounded, and interrupts and cancellations propagate. If the child already stopped for changed files or a
failed file check, the run keeps the child's stop reason and message and adds the command's findings or failure on a new
line. [ADR 0016](adr/0016-keep-a-run-going-after-a-stuck-mutant.md) explains why.

When no mutant is left, no new JVM is needed. A stuck final mutant is a timeout, with no stop reason. The exit code
follows the final reports: 0 with no gaps and 1 with gaps. The original thread stays alive until it ends or the JVM
exits. With `--jvm-per-target`, each child is its own run, so its stuck final mutant does not stop it.

The check counts a thread the tests or the target started during the run, such as a `future`, while it still runs their
code when the half second ends. The runner finds such a thread by the code on its stack, so it misses a thread that runs
only code of another namespace, a thread that ran the tests' or the target's code before the tests started, and a
virtual thread, since the JVM does not list those. The report names the definitions whose mutants it did not reach, with
how many. Run those with `-d` to get past it.

## Outcomes

Each mutant ends as one of:

- **killed**: a test failed, or the mutated form threw while it loaded. A failure is recorded before the run is cut
  short, so an assertion that catches exceptions, such as `thrown?`, cannot hide it.
- **no coverage**: the baseline recorded no call of the function, in a test or in a fixture, and every test passes with
  the mutant. With `--trust-coverage`, an `:uncovered` plan is enough, and no test runs. The report names these
  functions once, under "No coverage", instead of a survivor for each operator. A function the tests call only through a
  value stored when the namespace loaded, such as a `partial`, shows here too. When another mutant of the same function
  is killed or times out, the tests do reach it, so its passing mutants count as survivors.
- **survived**: every test passed, so no test pins that branch. It may also be an equivalent mutant, such as `first` for
  `last` on a one-element list.
- **unviable**: the mutated form could not be read or compiled. Not scored.
- **timed out**: the tests ran past the [timeout](#timeouts). Not scored.
- **ignored**: a skip marker left it out. Not run and not scored.

The score is the killed mutants divided by the killed, survived and no-coverage mutants. The covered score leaves the
no-coverage mutants out.

## Reports

Each test run keeps what the tests write to `*out*`, `*err*`, `System.out` and `System.err` in one UTF-8 buffer. This
includes writes to the process streams from threads the tests start. The console shows the kept output when the baseline
fails. A failed recording's note shows only its first 20 lines. Passing tests and tests that kill a mutant print no
output. The runner's progress lines and reports still print as usual.

`--show-test-output` keeps the current destinations of `*out*`, `*err*` and both process streams, so their output prints
as the tests run. In a nested run, process output still goes to an outer run that is keeping it. The reports of
`clojure.test`, such as `FAIL` lines, stay kept, since each killed mutant would print them. The option also goes to each
child of `--jvm-per-target`. `--apply` and `--restore` refuse it, as they refuse other run options.

On the first capture, the runner points the process streams through itself. It keeps test output and passes other output
to the console, also after a timeout. A logging library that stored the original `System.err` or `System.out` before the
first run still writes straight to the console. If other code later replaces a process stream, the runner leaves that
replacement in place.

While a run goes, the console prints the number of tests and namespaces of the baseline and how long it took. With
several targets, it also names the targets that share a full baseline. Reuse prints a line such as
`Baseline: reused the record of 559 tests.` and runs no baseline tests. After a full baseline, it lists only test
namespaces that each take at least 20% of the successful baseline attempt's time. It shows at most five, slowest first,
with their summed test times and shares. If none reaches 20%, it prints no list. These sums exclude fixture time and
setup outside tests, so the shares need not add up to 100%. Each target's EDN report has all recorded namespace times in
milliseconds under `:test-namespace-ms`, a map from namespace symbols to times. Reuse preserves these stored test times.
This map is empty when no baseline record was needed. Then it prints one line for each definition: its name, a mark for
each mutant that runs (`.` killed, `S` survived, `N` no coverage, `T` timed out, `U` did not compile), its counts when
it ends, and `[done/total]` for the run. A legend follows the last line. A definition whose mutants do not run one after
the other, such as a stuck mutant that runs last, gets a new line each time, and the counts of its later line cover all
of its mutants so far. The counts follow the report: in a definition that the tests reach, a mutant with no coverage
counts as survived, though its mark stays `N`. The output is plain text, so CI logs read the same as a terminal.

The console report has a row per definition with its counts and the two scores. It names what was not mutated or has no
coverage and why, and lists every survivor, unviable and timed-out mutant with its source line.

It also lists, under "Killed only by the tests of other namespaces", each killed mutant that the target's own test
namespace does not kill, with the test that did. The own test namespace is the target's name with `-test`, such as
`app.core-test` for `app.core`, when `-t` or `-d` gives it. When a test of another namespace kills a mutant, the runner
runs the own namespace's tests on it again: the ones selected for its function, or all of them when the function runs
every test, through the namespace's `test-ns-hook` when it has one. When they pass, the mutant gets
`:own-tests-passed? true` in the EDN report and the cache. Such a mutant still counts as killed, and the page lists it
under "Caught only by the tests of other namespaces". A mutant whose first run still runs after its timeout gets no
second run, so neither list has it. A run without the own test namespace lists none.

Survivors are grouped by line. On the first 10 lines, the line shows once before the swaps as a `- ` line, and each
survivor shows the line after its swap as a `+ ` line, both without the indent. A line longer than 100 characters is cut
to 100, from 40 before the swap, or earlier so the cut ends at the line end. The `- ` line shows again when a swap needs
another part of the line. The survivors on later lines show only their position and swap, and a line points to `--html`
and `-r` for them, or to the files the run writes.

`-r PATH` writes every mutant and its outcome to EDN. Each target report has `:target`, `:tests`, `:since`,
`:definitions`, `:mutants`, `:totals` and the other counts and gaps. It also has `:exit`, that target's exit code, and
`:duration-ms`, its total wall-clock time across every JVM it ran in, in whole milliseconds. This includes the command
JVM's setup and baseline before a handoff, the parent's handoff guard checks and cache rewrites, and child startup,
execution and shutdown. Parent handoff work counts in the first JVM entry. Shared setup and the shared baseline count
for each target that used them, including a later target handed off before its mutations began, so target totals can
overlap. A target's `:jvms` is a vector in run order, with one map per JVM:

| Key                 | Meaning                                                                                                                                                |
| ------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `:ms`               | This JVM's wall time for the target, in whole milliseconds. The entries sum to the target's `:duration-ms`.                                            |
| `:baseline-ms`      | This JVM's baseline or reuse step in whole milliseconds, or 0 when no baseline was needed.                                                             |
| `:baseline-reused?` | True when this JVM reused the whole baseline record; false for a full baseline or no baseline.                                                         |
| `:start`            | Why it started: `:first` for the command JVM, `:stuck-mutant` after a stuck mutant, or `:jvm-per-target` for the first child requested by that option. |

For example, a target that continued after a stuck mutant can have:

```clojure
{:target app.core
 :duration-ms 15300
 :baseline-ms 100
 :baseline-reused? true
 :jvms [{:ms 12000 :baseline-ms 8000 :baseline-reused? false :start :first}
        {:ms 3300 :baseline-ms 100 :baseline-reused? true :start :stuck-mutant}]
 :restarts ["parse/4:16/body->nil"]}
```

A target stopped by the file guard before any JVM did work for it has an empty `:jvms` vector. The CI summary's "Where
the time went" table shows the JVM count and the sum of their baseline steps, including reuse. The existing phase keys
at the target level describe the last JVM, except for `:plan-ms`, `:plan-stages` and `:unfinished-ms`, which keep every
attempt. Each mutant that ran in this command has `:ms`, from loading it through putting the original back, rounded to
whole milliseconds. Its time survives a handoff, even when a later JVM reuses its outcome. An outcome reused from an
earlier command has no `:ms`. A mutant skipped by `--trust-coverage` has `:tests-run? false` and a whole-number `:ms`
near 0. The console gives one count for the command, and each page gives one count for its target, saying no tests ran
for these mutants. The CI job summary shows this count beside the survivors, per target and in total, such as "12
mutants had no test that calls their function, so no test ran for them." It counts mutants with `:tests-run? false`,
omits zero counts, and reads older reports without this field. When a baseline ran, each target report has
`:baseline-ms`, the actual elapsed time of the full baseline or reuse step in whole milliseconds, including key
preparation, file guard snapshots and cache work. Stored test time does not count. `:baseline-reused?` is true when the
whole record was reused, false after a full baseline. Both keys are absent when every outcome was cached and no baseline
was needed. When a matching record is found, `:baseline-write-check-ms` gives the time to check its guard status,
allowed files and created folders, in whole milliseconds and included in `:baseline-ms`. The coverage record stays in
the cache, outside the EDN report. A full baseline records the scan time as `:capture-scan-ms` inside
`:baseline-stages`, included in `:baseline-ms`. Its top-level `:captured-functions` is a sorted vector of
`[holder wrapped]` qualified symbol pairs, such as `[[app.handlers/saved app.core/handle]]`. It includes direct root
copies and copies in map keys or values, sets and vectors one level deep; the wrapped var itself is excluded. These
copies hide calls from test selection and can change identity comparisons under recording. A passing recording prints a
warning with up to three pairs; a fallback note shows up to 10. The pairs and scan time stay out of the cache. A reused
baseline skips the scan and omits `:captured-functions`, the scan stage and the warning, while keeping any stored
fallback note.

The run report also records `:lock-ms`, the folder lock check and acquisition time in whole milliseconds, separately
from loading and test deadlines. A single-target report keeps it at the top level. With a combined report it is at the
run level; separate target files repeat the command's value. Lock times stay out of the console and cache.

Main holds shared machine access and one core reservation through the complete command, including exact baseline reuse,
worker shutdown, serial plan checks and mutants. Each baseline worker reserves an additional core. Core files use shared
leases for the owning parent and child; other runs probe them exclusively. A child keeps its folder liveness and core
lease until its JVM ends, including while suspended after parent death. There is still one channel per lock file per
JVM. Children receive the resolved lock directory, including per-target and replacement JVMs. Per-target children and
stuck-mutant replacements join their parent's serial reservation, since the parent waits for them. They take shared
machine access themselves. If the parent has no core, it passes an empty list: the child neither allocates nor waits for
a core, and does not repeat the fallback message. A baseline worker still uses an extra reservation acquired by main
before launch.

Core requests take the available shares in one probe and wait only when none are free. They keep no partial allocation
while waiting. An exclusive `cores.lock` gate covers each probe and the switch to shared leases. It is released before
waiting or running code. A busy gate counts as no free core for that probe. If a core cannot become shared, its file is
released and the probe continues. The core and shared machine waits each default to 10000 ms. A core wait that expires
prints `No core lock became available; continuing without a core lock.` Shared machine access stays required, including
for a process with no core lock. Its expired wait stops setup with exit 2 and
`Shared machine access timed out before setup. Wait for the other run.` This permits worker startup on one core while
main keeps its share. Exclusive timeout retries remain deferred.

Programmatic `:cores`, `:core-wait-ms` and `:machine-wait-ms` override the resource bounds for tests.
`mutacio.lock/with-resources` also accepts `:shares` to reserve several worker cores together. These are library
options, not command line flags. `:resource-locks` reports main's `:core-wait-ms`, `:machine-wait-ms`, `:core-count` and
`:core-fallback?`. `:baseline-resource-locks` reports the worker reservation with the same fields. Waits use whole
milliseconds and stay separate from startup, load and accepted test times. The child reports its own acquisition times
under `:resource-waits` in `:baseline-worker-times`. These fields stay out of the cache. Folder and main resource
acquisition precede argument parsing. A failure there stops before a report destination is known; programmatic callers
can inspect its resource times in the setup exception.

Each target report has `:prepare-ms` for reading its source and building its scope and cache data, and `:load-ms` for
loading its namespace when the runner loads it, both in whole milliseconds. Its `:plan-ms` map gives each definition's
name and the total whole milliseconds of its stage checks without a mutation. Its `:plan-stages` map gives each
definition a vector in check order. Each entry has `:stage`, counted from 1 in each JVM, `:tests`, all ordered test
symbols through that stage, `:ms`, the check time, and `:kind`, the decision (`:subset`, `:every` or `:stuck`). After a
restart, entries are joined in attempt order, so stage numbers can be `[1 2 3 1 2]`. Each definition has its own checks.
The entries' times sum to `:plan-ms`. Definitions with no stage check in this run have no entry. Both keys are absent
when no check ran. The cache stores no plan times. One target with `-r run.edn` keeps this report at the top level.

`:unfinished-ms` sums the whole milliseconds of mutant stages run before a later check got stuck or a restore failed
with stages left to run, and of a mutant whose tests changed a file or whose file check failed. It keeps every JVM's
time and is absent when the sum is zero. These mutants have no outcome and are not counted or cached. Those cut off by a
stuck check or a failed restore stay first in `:unreached` when no file changed. The CI summary includes this time in
"Mutants" under "Where the time went".

Each target also has a `:trace` and `:trace-origin-ms`. The origin is the command's start as epoch milliseconds, so a
parent can place a child's local times on the same clock. `:trace` has two parts:

- `:steps` is a vector in start order. It keeps baseline and JVM start steps, and each definition step over 1000 ms.
- `:small-steps` groups definition steps of 0 through 1000 ms under `[jvm kind definition]`. Each group has `:count`,
  `:ms`, `:test-count` and `:slowest-test`. It preserves totals without a row for each fast execution. Stages stay
  combined in each group.

Each detailed step has these keys. All times are whole milliseconds.

| Key             | Meaning                                                                                                      |
| --------------- | ------------------------------------------------------------------------------------------------------------ |
| `:kind`         | `:baseline`, `:plan-check`, `:mutant` or `:jvm-start`.                                                       |
| `:jvm`          | A number unique within the command. The command JVM is 1. Children and baseline workers get new numbers.     |
| `:start-ms`     | The start since the command began, also with `--jvm-per-target` and after a handoff.                         |
| `:ms`           | Elapsed time of this execution, including retries, restoration and checks that wait for test threads to end. |
| `:def`          | The definition name for a plan check or mutant.                                                              |
| `:stage`        | The stage number from 1 for a plan check.                                                                    |
| `:mutant`       | The mutant ID for a mutant execution.                                                                        |
| `:test-count`   | The tests that started, including repeated runs and nested tests.                                            |
| `:slowest-test` | When a test ran, `{:test qualified-symbol :ms time}` for the slowest observed test run.                      |

A step also keeps its available `:outcome`, `:stuck?`, `:retried?` and `:timeout-ms`, or a plan check's `:decision`.
Tests that fail or time out retain their elapsed time even without an end event. Test time starts at its begin event; a
missing end event uses the run's snapshot time. Namespace fixture time stays in the step's elapsed total. Repeated calls
of the same test within one test run sum their time; a recursive call of that test counts at its outer call only. A
mutant replay after a new stage check is a separate execution. The check and the replay do not overlap. The mutant `:ms`
sums every stage, replay and retry; the trace never adds that sum as another step.

A baseline entry measures elapsed wall time, including reuse and failed attempts. Reuse starts no tests and imports no
stored test times into the trace. Baseline worker entries have `:work? true`, `:worker` and `:generation`; their
baseline entries also name the `:job`. Their intervals overlap the coordinator's baseline. Worker startup ends after
loading. Worker test observations include failed recording attempts. They stay in the report, outside the cache. `:jvms`
keeps its existing list of target JVMs; baseline workers appear in the trace and the separate worker timing data.

The CI summary lists the ten slowest definitions with plan checks and mutant executions apart and the slowest test of
each. Its unexplained time is `:duration-ms` less elapsed trace steps and the named `:prepare-ms`, `:load-ms` and
`:test-load-ms` phases, clamped to zero. It includes short step groups and excludes overlapping worker work. Earlier
JVMs' other setup phases, report work, handoff checks and shutdown can appear in that remainder. Shared baseline traces
are repeated in each target that used them; do not sum overlapping target totals. Saved stopped, failed or partial
reports retain the observations available when they were written. A process killed before it writes a report cannot
supply its current step.

A synthetic test with 10,000 executions estimates trace size without a mutation run. It retains 100 slow steps and 99
short-step groups in 34,761 bytes of pretty-printed EDN, against 1,928,829 bytes without compaction. A detailed step
averages about 193 bytes in that sample. Names and printing affect the size. This is a size estimate, not a runtime
measurement. The next nightly supplies the full report size and actual tracing cost.

When a baseline or reuse step ran, `:baseline-stages` maps stage names to whole milliseconds. Its values add up to
`:baseline-ms`. Each stage appears only when it ran. The shared baseline has the same stages in each target that used
it. The stages describe the last JVM, as `:baseline-ms` does.

| Key                  | Work timed                                                                                                                                   |
| -------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| `:cache-key-ms`      | Build the baseline key and read a possible cached record.                                                                                    |
| `:write-check-ms`    | Check the cached record's guard status, allowed writes and created folders. Also reported as `:baseline-write-check-ms`, rounded separately. |
| `:guard-snapshot-ms` | Take the file guard's snapshot before the tests.                                                                                             |
| `:record-targets-ms` | List the target vars to record.                                                                                                              |
| `:var-snapshot-ms`   | Save the vars' roots and spec instrumentation before recording.                                                                              |
| `:capture-scan-ms`   | Find captured function copies before installing recording wrappers.                                                                          |
| `:recording-ms`      | Run with recording, including wrapping, fixtures, tests and cleanup. Sum all recording attempts.                                             |
| `:retry-restore-ms`  | Restore the vars' saved state before a second recording attempt.                                                                             |
| `:plain-ms`          | Run without recording after two recording failures.                                                                                          |
| `:git-ignored-ms`    | Ask git for the paths it ignores.                                                                                                            |
| `:guard-start-ms`    | Take the second snapshot, find baseline writes and hash them, and start the guard.                                                           |
| `:cache-write-ms`    | Write the new baseline record and prune old records.                                                                                         |
| `:other-ms`          | The rest of `:baseline-ms`, including bookkeeping, output, checks after a failed recording and rounding.                                     |

Programmatic baseline job runs also report `:timing-hint-ms`, `:inventory-ms`, `:grouping-ms`, `:manifest-ms`,
`:jobs-ms` and `:merge-ms` in `:baseline-stages` when those steps run. `:baseline-timing-hints?` says whether planning
found test-time hints. These keys are absent from the serial command path. `--jobs N` starts real workers. The hidden
`:mutacio.main/baseline-workers` entry sends the baseline through sequential queue workers. This queue driver uses the
same baseline loops as the real workers. Explicit `:timeout` and `:all-tests` keep the serial path. Exact baseline reuse
starts no worker. The loop adds these wall phases:

| Key                | Work timed                                                        |
| ------------------ | ----------------------------------------------------------------- |
| `:worker-start-ms` | Build input identity and start queue workers or a worker process. |
| `:worker-load-ms`  | Load all targets and tests, and wait for loaded replies.          |
| `:dispatch-ms`     | Send initialization, snapshot permission, assignments and stop.   |
| `:state-ms`        | Handle replies and coordinator state changes.                     |
| `:worker-stop-ms`  | Send stop and wait for each worker to confirm shutdown.           |
| `:worker-lock-ms`  | Wait for the pool's core reservations and shared machine access.  |

The socket pool records `:worker-shutdown-ms` for concurrent bounded process and I/O cleanup. Startup, authentication
and loading share one 300000 ms deadline from launch. A failed baseline stops setup before any reusable record is
written. Each worker keeps `:worker-connect-ms` for bootstrap and the connection wait, and `:worker-auth-ms` for the
token exchange, in `:baseline-worker-times`. These intervals overlap between workers, so they stay out of
`:baseline-stages`. Partial process phases, including `:worker-dump-ms` on failure, also stay with each worker.

Each socket worker's `:main-transport-times` reports coordinator message work, with `:write-ms`, `:parse-ms`,
`:write-bytes` and `:read-bytes`. A direct process scope also returns `:baseline-transport-times`.
`:baseline-worker-times` holds the worker identity, folder liveness acquisition `:lock-ms`, `:load-ms` and its
`:transport-times` with the same four message fields. These work intervals overlap wall phases. Keep them apart from
`:baseline-stages`; they do not enter its sum or its `:other-ms`. The worker message totals end before its final stopped
reply is written. All times are whole milliseconds. These fields stay out of the cache and console. The CI summary shows
socket work separately.

With `--jobs`, `:worker-start-ms` measures the pool's concurrent launch and authentication wall time.
`:worker-shutdown-ms` measures concurrent process cleanup and joining the scope threads. Each entry of
`:baseline-worker-times` has its slot in `:worker`, plus `:start-ms` from launch to authentication, `:load-ms`,
`:work-ms` including failed attempts, `:idle-ms`, `:stop-ms` including the stop reply and process cleanup, and
`:duration-ms` for the whole worker scope. Connect and authentication are parts of `:start-ms`. Its
`:main-transport-times` holds that slot's coordinator message work. These intervals overlap across workers. They do not
enter main's wall-stage sum. `:baseline-worker-count` gives the number started. `:baseline-job-times` keeps accepted and
failed work per assignment as before. The console's test-time percentages describe baseline test work, not parallel
elapsed time, and cannot exceed 100%.

N is capped by fixture-aware units before allocating the job plan. A namespace with once fixtures or a hook counts as
one unit, including an empty hook namespace. An empty inventory starts no worker. Core shares are reserved in one probe
before launch. Every selected worker starts even when only some shares are free. Each child inherits only its own
reservation, or an empty list. Main retains its serial share and shared machine access throughout the run.

`--jobs` has no `auto` value. Without it, behavior stays serial. `-a` and an explicit `--timeout` keep the serial
baseline and print an explanation. `--baseline-timeout` keeps its existing per-attempt limit and accepted-work check; it
does not force the serial path. The default accepted-work sum must stay below 600000 ms. Mutant limits use that sum,
including fixtures, never parallel wall time. Neither limits nor supervisor margins are divided by N.

The baseline key uses the actual `:baseline-mode`, `:serial` or `:jobs`, and excludes N. Jobs records can be reused at
another N. The two modes never cross, and a record without a mode cannot be reused. Outcome keys stay unchanged.
`--jobs` is forwarded to per-target children and stuck-mutant replacements. Reuse starts no worker. A worker failure
during launch, authentication, loading, jobs or shutdown ends the pool, writes no baseline and runs no mutant, with
exit 2. Worker test output stays in the slot's worker log. `--apply` and `--restore` reject `--jobs`.

A failed baseline reports `:baseline-worker-failure`: `:worker`, `:phase`, `:job-id`, `:last-test`, `:waited-ms`,
`:limit-ms`, `:exit-code` and `:log`, omitting unknown fields. `:kind` distinguishes `:test` failures from `:timeout`;
`:failed-test` names a test known to have failed, and `:last-test` names the last test that started in the attempt.
Without a known failed test, a fixture may have failed. `:timeout-frame` names the project frame for a timeout when
available; the reply takes priority over the log. Phases are `:start`, `:load`, `:job`, `:stop` and `:exit`. The job
summary prints this map. The error includes a phase-specific hint and the last log lines, without the thread dump.
Lifecycle lines have a timestamp and `[mutacio worker N]` prefix and are flushed one line at a time. Live failures other
than failed assertions get a bounded dump before termination, including a JVM hung in shutdown. Connected scopes share
one dump allowance plus one stop allowance for cleanup; incomplete startup cancels immediately. If a scope outlasts
cleanup after another failure, the error keeps the first failure and adds the cleanup error as a suppressed exception.

A worker writes stdout and stderr to `.mutate-cache/workers/<slot>.log`, or `workers/<slot>.log` under a configured
cache directory. The coordinator drains both streams together and keeps a bounded output tail for a setup error (at most
ten lines). The protocol uses a separate authenticated loopback socket, so test output cannot enter it. All old slot
logs are removed when the next pool starts, and are kept through exact reuse. A worker receives its slot in
`mutacio.worker` and `MUTACIO_WORKER`. The hidden JVM entry is `mutacio.socket-worker`, which reads its private
bootstrap from stdin and joins the run's folder liveness lock. Connection loss halts the worker even during a load or
test. The coordinator ends only processes it started and installs a shutdown hook for its worker.

The first line sent to the coordinator is limited to 4096 bytes before its newline. The coordinator checks the hello and
token before reading more frames. It closes an invalid connection and accepts another within the original startup
deadline. Each connection has at most 1000 ms to authenticate, or the remaining startup time if shorter. After
authentication, each line is limited to 64 MiB before its newline. A longer line closes the connection with a protocol
error. Limits count UTF-8 bytes, not characters, and also apply when no newline arrives.

Output logs preserve raw bytes. The diagnostic tail is decoded separately, so an incomplete UTF-8 character cannot block
cleanup. Process exit, forced termination, connection close and output cleanup share one shutdown deadline. Normal exit
gets at most half of the remaining allowance, keeping time for forced termination. Output drains within what remains,
then the copier is interrupted. A zero wait never means an unlimited join. The log closes even if a test subprocess
keeps the output pipe open.

`:jobs-ms` times job waits and in-JVM execution; sending and state handling have their own phases. `:merge-ms` times
completeness checks, the accepted-work limit and merge. The first snapshot follows every loaded reply. The final guard
check follows confirmed worker shutdown. A missing confirmation stops setup with exit 2, before publication. A file
change stops setup before any record or mutant.

The transport loop gives loading 300000 ms, each baseline attempt its test limit (600000 ms by default) plus 10000 ms,
and shutdown 10000 ms. Only the next permitted retry restarts the attempt deadline. Ordinary, duplicate and stale
messages do not extend it. Programmatic `:mutacio.main/load-wait-ms`, `:mutacio.main/job-wait-ms` and
`:mutacio.main/stop-wait-ms` options override these bounds for transport tests. The socket entry also accepts
`:mutacio.main/command-wait-ms` for worker idle waits and `:mutacio.main/dump-wait-ms` for failure diagnostics. Socket
writes have a bounded wait too; the coordinator clamps each write to the remaining phase allowance and uses
`:mutacio.main/stop-wait-ms`, and workers use 10000 ms. The input fingerprint normalizes targets, definition lists and
test namespaces to ordered vectors and ignores ambient printing settings.

For real workers, arm a job's supervisor deadline before dispatch. Each permitted retry gets a full new allowance;
replies at or after the current deadline cannot renew it. All real worker loads share the load deadline. A queue worker
with `:advance!` does its work synchronously during send. Its reply wait starts after that send and drains before the
next synchronous command, so load, job and stop work do not use up the reply wait. The coordinator polls active jobs so
a slow worker cannot hide another worker's reply. For J jobs on the slowest worker and baseline limit L, setup is
bounded by `300000 + J * 3 * (L + 10000)` ms, apart from locks, merge, guard, publication and cleanup. Dump collection
runs on a daemon with its own bounded wait; failure cleanup adds at most 10000 ms for a dump and 10000 ms for shutdown.
Diagnostics name the phase, pending jobs, worker slot, generation and available exit code. Connection loss and process
exit both wake supervision. Live socket workers are dumped before termination, except when an assertion failed.
Assertion failures name the test, show its output once and suggest `--jobs 1`, then the serial baseline. Only timeouts
or missed deadlines get a test-hang hint. Before interrupting a timed-out test, a worker baseline logs up to 40
test-thread frames and reports the first frame outside `java.*`, `jdk.*` and `clojure.*`. Mutant runs do not collect
that stack. Owned process scopes terminate workers without an extra protocol stop-write wait. A stop-write error after
successful work is reported after every stop was attempted. A child entry point delegates serving and exits to functions
that tests can call in the same JVM.

A failed, missing, stuck or timed-out job stops setup with exit 2. Every worker is stopped, no reusable baseline is
written, and no mutant runs. When an EDN report was requested, it records `:stop-reason :baseline-failed`,
`:baseline-failure`, empty mutant outcomes and measured `:baseline-stages`. Pool shutdown is a wall stage; each worker's
partial process phases and dump time stay in `:baseline-worker-times`. Failed setup job wall time is
`:baseline-failed-work-ms`; it includes completed jobs discarded with that setup. On a successful baseline, that key
sums failed attempts' work only. It is separate from accepted work and from the wall-phase sum.

`:baseline-job-times` lists each job's `:id`, `:work-ms`, `:accepted-ms`, `:failed-work-ms`, `:stages` and
`:recording-stages` in manifest order. Transport-loop jobs also carry `:run-id`, `:worker`, `:generation`, `:job-id` and
`:input-fingerprint`. Their `:capture-provenance` entries carry the same identities. Times are whole milliseconds. Work
includes scans, wrapping, failed attempts, retry restoration and a plain fallback. Accepted time covers only the
successful attempt, including fixtures, and contributes to the baseline's `:ms` for the default mutant timeout. Keep
these work times apart from wall phases; future workers can overlap them. `:capture-provenance` keeps captured-function
pairs by job ID when records are merged. Current phase times, job work, hint availability and captures stay out of the
stored scheduling record. The record keeps accepted test times.

`:baseline-recording-stages` breaks down `:recording-ms`. Keep it separate from `:baseline-stages` when adding times:
these are parts of recording, not extra work. Each value is in whole milliseconds. Retries sum each stage across both
recordings, including the failed one. A plain fallback has its own `:plain-ms` above; its test times are in
`:test-namespace-ms`. A reused baseline reports only its current reuse stages and has no `:baseline-recording-stages`.
It does not report old test times as work done in this run. Both stage maps stay out of the cache and the console.

| Key                              | Work timed                                                                                                                                                                                                                      |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `:wrap-ms`                       | Find the vars and tests, and install their recording wrappers.                                                                                                                                                                  |
| `:tests-ms`                      | Sum the recorded test times from all recording attempts, before rounding.                                                                                                                                                       |
| `:fixtures-and-test-overhead-ms` | The rest of the test run: fixtures, namespace hooks, dispatch, output capture and thread setup and waiting. Also includes time from tests with no recorded end event. These cannot be separated using the existing test events. |
| `:unwrap-ms`                     | Restore the original functions and test metadata, including spec instrumentation.                                                                                                                                               |
| `:other-ms`                      | The rest of `:recording-ms`, including bookkeeping and rounding.                                                                                                                                                                |

The recording stages sum to `:recording-ms`. Nested tests can overlap in the recorded test times; in that case
`:tests-ms` includes the overlap and `:other-ms` can be negative. A negative rest shows that overlap instead of hiding
it. All durations keep submillisecond precision until their stage totals are converted to whole milliseconds.

`:test-load-ms` times loading all test namespaces in `load-namespaces`, after loading the targets and before preparing
the targets and starting the shared baseline. It is outside both `:load-ms` and `:baseline-ms` and is shared by the
targets in that JVM. A target's `:load-ms` can itself include test namespaces that its dependencies require. The CI
summary adds columns for test loading and the main baseline stages. Old reports leave these columns empty.

With several targets, a path that ends in `.edn` writes one file for the whole run. `:targets` is a vector of the target
reports in run order, each with its `:target`. A target given twice has two reports. `:totals` sums their counts.
`:exit` is the run's exit code. `:duration-ms` is the run's time in milliseconds, including setup and baselines. For
example, with each target report shortened:

```clojure
{:targets [{:target app.core :exit 0 :duration-ms 120 :totals {:mutants 2 :killed 2}}
           {:target app.util :exit 1 :duration-ms 80 :totals {:mutants 1 :survived 1}}]
 :totals {:mutants 3 :killed 2 :survived 1 :no-coverage 0 :unviable 0 :timeout 0}
 :exit 1
 :duration-ms 250}
```

A path that does not end in `.edn` names a folder with one `<target>.edn` per target. Each file has the target report,
with `:exit` and `:duration-ms`, at the top level. A folder from an earlier version at a path that ends in `.edn` stops
the run before it starts, with a message.

After each finished target, both run modes replace the combined file with the targets finished so far. Until all
requested targets finish, this report has `:partial? true`, `:targets-pending` with the remaining names in command
order, and `:exit 2`. Repeated target names stay repeated. The final write removes the partial markers. An ordinary
early stop still writes its final report as described below. Partial writes print no extra console lines. Per-target EDN
files and HTML pages are written after their own target and cover that whole target, so they have no partial markers. A
single target writes its reports once, as before. There are no writes after each definition.

Each report is rendered into a reserved sibling named `<report-path>.mutacio.tmp`, then moved over its destination with
an atomic replacement. If the file system does not support an atomic move, the runner replaces the file with a plain
move. A failed write removes the sibling. The project folder lock keeps runs from sharing it. A target with no source on
the classpath stops the run and keeps the earlier report; with one JVM per target, only the child finds that, after the
removal. Once the sources are found, the runner removes old files at the requested report and page destinations and
their reserved siblings, before loading namespaces or making cache keys. A destination that cannot be removed stops
setup. Symlink destinations are resolved before removal and stay fixed for the run.

The file guard excludes only the run's exact output destinations, reserved siblings, and missing parent folders that
those writes need. It still checks other files in those folders and existing parent folders. Child and handoff JVMs get
the same exclusions. These exclusions are applied after the baseline record is stored, so the baseline's write hashes
and stored record keep their existing meaning.

A report or page under a cache input tree waits until the end of the run. These trees are `cache/source-roots` and
classpath directories under the working directory. This keeps intermediate writes from changing a later target's cache
key, including a target in a new JVM. Child runs use their own working folder and classpath for this check. Missing
classpath folders count too, since an output write could make them new cache inputs. Choose outputs outside these trees;
`mutation/` works with the usual `src` and `test` classpath. The check resolves relative path parts and checks both the
given path and its symlink destination. A link in a source tree can supply bytes to the key even when its destination is
outside that tree.

`:report-prepare-ms` records planning output paths and removing old reports. `:report-write-ms` records completed report
work before the current write starts: rendering EDN or HTML, creating parent folders, writing, moving and cleaning up.
Both are whole milliseconds, separate from baseline, plan and mutant times. The write time is cumulative within the
report writer's JVM and excludes the report's own write and any later writes, such as a page written after its EDN
report. Target files share their parent's counter; private child reports have their child's counter. The combined report
records the parent's work. The job summary shows the completed write time separately.

A run that stops early still writes the combined file. It holds the targets that finished and the one that stopped. A
child JVM that writes no report has zero counts and `:stopped` in the combined file. A stopped target has `:stopped`,
the reason in words. A target that stopped during mutation also has `:stop-reason`: `:stuck`, `:plan-stuck`,
`:restore-error`, `:files-changed` or `:file-check-failed`. A failed file check stops the whole run, including later
targets and new JVMs, since files may have changed. The cache drops that mutant's outcome. A stuck stop remains when the
new JVM limit is reached, two JVMs stop on the same mutant, or the restore failed. A stuck stop also has
`:stuck-mutant`, the id where it stopped. A failed restore has `:restore-error` on the target summary, and on the mutant
when it has a complete outcome. Each target report has `:restarts`, a vector of the mutant ids that made the runner
start a new JVM. The console prints one short line per restarted target with the count and these ids. When a stuck
mutant leaves work in the target, the console names its place, says its loop counts as caught, and says the run goes on
in a new JVM with the number of mutants left in that target. It prints no summary for that attempt. Each target prints
one full summary at the end, from its last JVM, including the reused outcomes. A run that really stops keeps its summary
and "Stopped early" with the reason, including the restart limit or no progress. Only the command's JVM writes user
reports and pages, once from each final summary. Children write EDN reports under `reports/` in the cache folder and get
no `--html`. A plain JVM that hands off writes no report or page. It writes them when the whole run ends, for every
target, so no file of the run changes the cache key or the file guard while it runs. The page includes a file-change
stop found after a child ends. Each mutant has an `:id` in the EDN report and the cache, such as
`holds-focus?/490:43/remove->filter`: its definition, line, column and swap. It also has a place: the hash of its
top-level definition's text, its line and column inside that definition, and its swap.

`--html FILE` writes a page that leads with the test gaps: each one's line before and after the change, a likely reason
no test caught it, and the tests that run for it. Then come tables by function and by test, and the source. The function
table's Time (ms) column sums the times of its mutants that ran. It is blank when none ran. A small list shows the test
namespace times from `:test-namespace-ms`, rounded to whole milliseconds. The page needs no network. Its plain words,
such as "planted bug" for a mutant, map to the usual ones in [the guide](mutation-testing.md#words).

## Skip markers

A `; mutate: skip OPERATOR: REASON` comment after a line, or on the line above it in the same form, leaves that
operator's mutant out. A changed number is named by its text, such as `; mutate: skip 0: REASON`, and a body mutant by
`body`. `:mutate/skip "REASON"` on a definition's name or in a `defn`'s attribute map leaves out all of its mutants.
When more than one has it, the reasons merge as `defn` merges metadata: an attribute map wins over the name, and a map
after the last arity over one before the parameters. Skipped mutants do not run, are not scored, and are listed as
ignored with the reason.

`:mutate/skip "REASON"` in the attribute map of an `ns` form, or on its name, leaves out the whole namespace when the
run finds its targets with no target named. The run prints the namespace and the reason. A named target runs anyway, so
`-d` can still check one definition of it.

```clojure
(ns app.server
  "Start and stop the HTTP server."
  {:mutate/skip "starts a real server on a port"}
  (:require …))
```

Only real comments count. The run stops on a comment that starts like a marker but is not one, on a `:mutate/skip` that
is no reason string, and on one on a form the runner does not mutate. A marker that matches no mutant, or has no code
after it in its form, prints a warning.

## Apply and restore

`--apply 'ROW:COL:OPERATOR'` writes that one mutant into the file and runs nothing. It keeps the replaced text in
`.mutate-applied.edn`, and `--restore` puts it back. Neither takes the options of a run, and a second `--apply` or a run
waits for `--restore`. Both replace the file whole and keep its permissions. The operator picks the mutant when two
share a place: in `(defn width [] 80)`, `'2:16:body'` and `'2:16:80'` name one each.

## Cache

A run writes `.mutate-cache/<target-ns>.edn` in the directory it runs from again after each mutant's outcome, with the
safe write of `--apply`, so a stopped or killed run keeps what it finished. A run that reports no outcome, such as one
whose baseline fails, leaves the cache as it was.

- A cache that cannot be read prints one warning. The run does not use it, and its first outcome replaces it.
- A key that cannot be made, or a cache that cannot be written, prints one warning, and the run goes on without the
  cache.
- Run one runner at a time on a target: the last write wins.

### Cache key

The key is a hash of:

- every file under `src/`, `test/`, `dev/`, `resources/`, `test-projects/` and `docs/`, `deps.edn` and `README.md`, and
  the classpath directories under the working directory. In a git work tree it counts only the files git sees. Outside
  git, or where git lists no file, it counts every file but `.git/` and `.mutate-cache/`. Each file counts by its path,
  length and bytes;
- the `-t` namespaces, in the order given, since the tests run in that order and one can change the state that a later
  one reads;
- a hash of the runner's own sources: `mutacio/main.clj` and the other `mutacio/*.clj` files but the page, `html.clj`;
- `-a` and `--timeout`.

An outcome marked `:tests-run? false` by `--trust-coverage` is not stored among the reusable outcomes. A later run
without the option runs that mutant. The cache key and all other outcomes stay as they are. The last run's gap history
can still include it for progress comparisons.

A run with the same key reuses each cached outcome, timeouts with or without stuck threads included, and runs only the
other mutants. `-d` and `-s` runs share one cache. When every mutant in scope of every target is cached under the same
key, no test runs, the baseline included. If any target needs a baseline, one baseline records the calls for all
targets. The baseline record can be reused only with an exact key match. `--fresh` runs every mutant again and refreshes
the full baseline once per command.

A successful retry can lead to more checks and retries. The cache and report keep the final outcome, whether any run
retried, and the limit that applies: a later timeout's limit, or otherwise the latest retry's limit. The hash of the
runner's sources changes with the timeout rule, so timeouts cached by an older runner cannot skip the retry, also with
`--iterate`.

### Baseline reuse

The cache keeps `.baseline-<hash>.edn`, one record per baseline key, with at most eight records. After a successful
write, keep the current record and the seven newest others. A record holds calls by definition, fixture calls, recording
flags, hooks, test counts, test times, a duration for the default timeout, whether the guard ran, the folders the
baseline created and the guard's write allowances. It records all definitions of each target so different `-d` and `-s`
selections can reuse it. A successful plain baseline after two failed recordings is stored too. Its empty
recorded-definition set keeps test selection off, with its note, count, times and allowances retained.

The key holds the runner version, normalized classpath, ordered target namespaces, ordered test namespaces, `-a`,
`--timeout` and the whole hash of every file under the outcome key's source, test and resource paths. This includes
`deps.edn`, resources and test projects, with the same git ignore rules. A changed byte in any hashed file changes the
key. The baseline key also holds `:baseline-mode`, either `:serial` or `:jobs`. Records from different modes do not
serve each other. Worker count is absent. Older records without a mode require a new baseline. Outcome keys stay
unchanged.

With the same key, reuse the whole record only if every file named by its write allowances still exists with its stored
hash and every folder the baseline created still exists as a folder. A guarded run also requires a record made with the
guard. Otherwise run the full baseline. Restore the stored test times for planning and the stored write allowances for
the guard. A mutant can repeat an allowed write only with identical bytes. With `--fresh`, run every baseline test once
per command and store the new record. A missing or invalid record also requires every baseline test. An unreadable
record prints a warning and is ignored. A failed write warns and lets the run continue. No dependency analysis or
partial baseline runs. When every mutant outcome is cached, no baseline record is read or written.

A direct `mutate-source` call forwards `:fresh` and every option the baseline key reads.

A new JVM after a stuck mutant loads the original baseline targets in their original order and gets every option the key
reads, so it can reuse the record. All children of `--jvm-per-target` use the same ordered baseline targets, so they can
share the first child's record. With `--fresh`, every later target still runs its mutants again. A replacement JVM
resumes completed outcomes of its own target, including the stuck timeout. With `--fresh`, it reuses only this command's
saved outcomes with matching keys. It refreshes the baseline once per command while the saved record remains reusable.
See [ADR 0018](adr/0018-reuse-the-baseline-when-no-file-changed.md).

### Iterate

`--iterate` needs only the same `-t` namespaces, runner and options. It reuses the killed, timed-out and unviable
outcomes by place. After a change, it runs the full baseline, and it runs again every other mutant in scope: the mutants
of the definitions the change touched, and the survivors and no-coverage mutants of the others. A definition whose
outcomes are all reused shows the tests the baseline saw call it. The cache keeps the test lists the report used, so a
later run with no baseline still shows them.

On unchanged sources, `--iterate` resumes: it keeps reusing the outcomes it trusts and runs no baseline when nothing is
left. It marks those outcomes `:trusted?` and drops the name of the test that caught them, and whether only a test of
another namespace did. A run without `--iterate` runs them again.

### Compare with the last run

At the end of a run that prints its report, in every mode, the cache keeps what that run reported, by place, as the last
run, together with its sorted test namespace symbols and whether `-a` was given. Each target compares with its own last
run, only when both runs used the same test namespaces and the same `-a` setting. Their order does not matter for this
comparison. Each gap whose place the last run reported is tagged new or still open, on the console and the page. The
others are open now but were not run last time. The console and the page use the same words, for example:

```text
Since the last run: 1 gap closed, 2 new, 3 still open, 7 open now were not run last time.
```

A new gap was run last time but was not open then. A gap still open was open last time too. A closed gap was open last
time and is caught now. A gap not run last time has no earlier outcome to compare. These words do not change the EDN
report's fields.

When the tests or `-a` differ, the console and the page say "Not compared with the last run: it ran other tests." No gap
gets a new or still open tag, and no gap is listed as closed. The EDN report records
`:progress {:not-compared :other-tests}`. An older cache with no record of the last run's tests stays readable but is
not comparable. With no last run, no comparison or explanation is shown.

## File guard

A planted bug can make a test write into the project, for example when it turns a test's temporary folder into the
working directory. The runner puts back only the code it changed, so it stops the run instead.
[ADR 0007](adr/0007-mutation-test-stop-when-a-test-changes-a-file.md) and
[ADR 0008](adr/0008-mutation-test-guard-skips-what-git-ignores.md) record why.

**What it checks.** Before and after the baseline, and after each mutant that loaded, also one that failed while it
loaded or whose later stage check got stuck, the run takes a snapshot of every file and folder under the directory it
runs from: the path of each, and the size and time of change of each file. It compares each snapshot with the last one
that had no change. Before each target, it takes a new reference snapshot, so the reports of earlier targets do not
count as a test changing a file. Each target keeps the byte hashes of the files that the shared baseline wrote.

**What it skips.**

- the root `.git/` and the cache folder;
- the editor files in `editor-files` in `guard.clj`: the folders `.lsp/`, `.clj-kondo/.cache/`, `.clj-kondo/imports/`,
  `.clj-kondo/inline-configs/`, `.idea/` and `.calva/`, and the names `*.swp`, `*.swo`, `4913`, `.#*`, `#*#`, `*~`,
  `.DS_Store` and `.nrepl-port` at any depth;
- after the baseline, what git ignores (`git status --ignored=matching`), and new paths that git ignores
  (`git check-ignore --stdin`);
- outside a git work tree, when an ignore rule matches the directory itself or a folder above it, or when git fails: the
  folders above, `.cpcache/` and `.shadow-cljs/`. The run prints a note.

A file the baseline added or changed counts as changed only when its bytes change. A file whose bytes cannot be read
counts as changed. An unviable mutant gets no snapshot, so a file that a macro writes while it expands there is blamed
on the next mutant that loads.

**When it stops.** A new, changed or deleted file or folder stops the run with exit 2. The message names the `:id` of
the mutant that just ran, or its loading when it failed while it loaded, and up to 10 paths, files first. It also says
when that mutant's tests still run after the timeout or its restore failed. The run does not undo the files, and the
cache drops that mutant's outcome, so the next run runs it again.

If the cache file is missing or holds no outcome of the mutant, forgetting it writes nothing and the message stays the
same. If the cache file cannot be read, writing the updated cache fails, or an earlier cache write failed, the run still
stops and writes its reports. Instead of promising a rerun, the stop message adds a warning on its own line: "The runner
could not drop the cached outcome of mutant `<id>`, so delete `<cache file>` or run with --fresh before trusting the
next run." The warning names the actual cache file, including when its folder was set elsewhere. This also applies to
the command's file check during a handoff: the warning names the handoff mutant and keeps the child's stop message,
including any cache note about its own mutant. `--fresh` ignores old outcomes even when the cache cannot be read. It
replaces that file only after an outcome completes; a run that stops before its first outcome can leave the old file in
place.

If the file check throws after a mutant ran, the run stops with `:file-check-failed` and exit 2. The report and page
name the mutant and the failure. The cache drops its outcome before the stop, and no later mutant or target runs,
including with `--jvm-per-target` or after a handoff. Files may have changed, so check the working directory before
running again. The run waits at most 2 seconds to inspect the failure's causes and message. If inspection times out, the
description falls back to the failure's class name. Interrupts and cancellations propagate instead of becoming
file-check stops, including any cancellation found before inspection blocks.

**How to recover.** Restore or delete the changed files. Make the test create its temporary folders with
`Files/createTempDirectory`, independent of the code under test. A file your editor saved during the run also stops it:
run again.

## Exit codes

| Code | When                                                                                                     |
| ---- | -------------------------------------------------------------------------------------------------------- |
| 0    | The run finished, and no mutant survived or had no coverage. Timeouts and unviable mutants do not count. |
| 1    | The run finished, and at least one mutant survived or had no coverage.                                   |
| 2    | The run could not start, or it stopped early.                                                            |

A stuck timeout counts as caught. It costs a new JVM when work remains, up to 5 new JVMs per target. It gives exit 2
when the target reaches that limit, two JVMs stop on the same mutant, the restore fails, a file changes, or the file
check fails. The final reports decide the exit code.

## Code

The runner's command line is `src/mutacio/main.clj`. Each job has its namespace under `src/mutacio/`, and its tests
under `test/mutacio/`:

- `forms` reads the target into mutants, skip markers and scope;
- `run` loads each mutant and runs the tests;
- `progress` prints how a run goes: a line for each definition, and the legend;
- `report` summarizes and prints;
- `apply` does `--apply` and `--restore`;
- `guard` finds the files a mutant's tests changed;
- `git` reads the lines `-s` changed, and runs git for the cache key's file list and for the paths git ignores;
- `cache` keeps each outcome for the next run and compares the gaps with the last one;
- `error` holds the error that stops a run;
- `parser` holds the few helpers over rewrite-clj that the others use.

The end-to-end tests in `test/mutacio/main_test.clj` and `html_test.clj` also exercise every job, so to mutate a runner
namespace, run it with all of its test namespaces, which is what a run with no `-t` does. `fixtures.clj` holds the
helpers they share. The tests take their temporary folders from `mutacio.temp-dir`, which asks the JDK for a new one
each call, so a mutant cannot change where they are: `create-dir` with `delete-dir!`, `with-dir`, or `file-path` with
the fixture `delete-created`.
