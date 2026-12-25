# Mutation testing

[← back to the README](../README.md)

A runner that checks whether the tests would notice a bug: it plants one small bug at a time in the code under test,
such as `when` to `when-not`, `<` to `<=`, `0` to `1` or a whole function body to `nil`, and runs the tests. A planted
bug that every test lets through usually marks a line no test really checks. Some planted bugs are harmless: see
[Skip a harmless planted bug](#skip-a-harmless-planted-bug).

```bash
clojure -M:test:mutate my.app.core -s main # or -s HEAD before a commit
clojure -M:test:mutate my.app.core -s main --iterate # after each change
```

Start with only the changed lines, then use `--iterate` as you close gaps. It keeps the caught outcomes of unchanged
definitions and runs only the touched definitions and the gaps.

`-s` counts the changes in the working tree, committed or not; `-s HEAD` mutates only the lines not yet committed.

## Why

Every branch a change adds needs a test that fails when the branch breaks. A test that stays green when its code is
wrong gives false confidence, and a review cannot see it, because the code and the test both look correct. Breaking each
branch by hand took about 25 minutes for 38 changes and still missed three branches in
[cljs-patrol pull request 163](https://github.com/olecve/cljs-patrol/pull/163). The runner does the same check in
seconds. [ADR 0001](adr/0001-mutation-testing-in-one-jvm.md) records why it works as it does and why no existing tool
fit.

## Run it

First add the `:mutate` alias, as [the README](../README.md#use-it) shows, and run it with the alias that puts your
tests on the classpath. The examples on this page come from [cljs-patrol](https://github.com/olecve/cljs-patrol), the
project the runner started in.

```bash
# the lines your branch changed, with a page to read
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test -s main --html reagent.html

# one definition
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test -d holds-focus?

# the whole namespace
clojure -M:test:mutate cljs-patrol.groups.reagent -t cljs-patrol.groups.reagent-test

# every namespace under src/, one after the other
clojure -M:test:mutate
```

Only one mutacio command can use a project folder at a time, including `--apply` and `--restore`. A second command stops
with exit code 2. Wait for the run and its children to end, or use another worktree to run in parallel.

Runs in different folders share core reservations and a shared machine lock. Main keeps one share through setup, exact
baseline reuse, worker shutdown and all later tests. Each baseline worker takes an extra share. Core acquisition takes
available shares together and keeps no partial allocation while waiting. A short exclusive gate keeps simultaneous
allocators apart during the probe and the switch to shared leases. The gate is released before a wait or any work. After
a bounded core wait, the command can print `No core lock became available; continuing without a core lock.` It still
needs shared machine access. If that wait expires, it stops with exit 2 and
`Shared machine access timed out before setup. Wait for the other run.` The reference lists the
[resource reports and library limits](reference.md#reports). The EDN `:resource-locks` and `:baseline-resource-locks`
maps keep core and machine wait times apart from test work. Worker acquisition times appear as `:resource-waits` in
`:baseline-worker-times`. All times are whole milliseconds.

Use `--jobs N` (a whole number of at least 1) to record the baseline in up to N worker JVMs. Workers start and load
together; once fixtures and hooks keep their namespace together. Mutants stay serial. Without `--jobs`, with `-a`, or
with an explicit `--timeout`, the baseline stays serial. Exact reuse starts no workers. Tests must prepare their own
state, use private temporary folders and ports, finish background work, and avoid writes in the project folder. The EDN
report shows baseline wall time in `:baseline-ms`, its phases in `:baseline-stages`, and each worker's start, load,
work, idle, stop and total times in `:baseline-worker-times`.

Starting the workers takes time, so `--jobs` helps when the baseline takes minutes and can slow down a short one. To
compare the times with and without it, give `--fresh` to both runs. Otherwise the second run can reuse the results of
the first, skip the baseline, and look faster than it is.

### When a worker fails

Read `.mutate-cache/workers/N.log` for the slot named in the error. Timestamped `[mutacio worker N]` lines show startup,
loading, jobs and tests; other lines are test output. Assertion failures name the failed test and show its output once,
without a dump. A timeout logs up to 40 test-thread frames before interruption and names the first project frame. Other
live worker failures leave a bounded JVM dump before termination. For an exit hang, look for a shutdown hook or work
left in the background. Other usual causes are shared state, fixed ports or paths, and tests that depend on order. Run
the same command with `--jobs 1` to run those tests in one worker. Omit `--jobs` to use the serial baseline. Logs of a
failed run remain until the next run starts workers; a custom cache directory also moves the logs. The failed EDN report
includes `:baseline-worker-failure`, which the job summary prints.

A suspended baseline child keeps the folder unavailable after its parent dies, until that child ends. Workers also keep
shared machine access without a core reservation. Per-target children and stuck-mutant replacements join their parent's
serial core reservation and take shared machine access themselves. They keep the reservation until they end, also after
parent death. A parent with no core passes an empty list, so these children do not wait for or allocate a core and do
not repeat its fallback message. A baseline worker still takes an extra share. Children use their parent's configured
lock directory. Exclusive machine access for mutant timeout retries remains deferred.

To name one definition directly, use a qualified name:

```bash
clojure -M:test:mutate my.app.core/parse-line
# the same as my.app.core -d parse-line
```

`-d` adds names when there is one target namespace. `--apply` takes a namespace.

With `-t`, only the named test namespaces run. The console warns how many namespaces `-t` leaves out of the default test
search. A gap may be one that a left-out test closes. Omit `-t` to search `--test-dir` (by default `test/`) for names
that match `--test-regex` (by default `-test$`).

For example, a run of one definition in cljs-patrol ended with:

```text
Survived:
  490:43  remove -> filter  in holds-focus?
    - (boolean (if-let [bodies (seq (remove #(= :uneval (z/tag %)) (mapping-body-locs loc ns-info)))]
    + (boolean (if-let [bodies (seq (filter #(= :uneval (z/tag %)) (mapping-body-locs loc ns-info)))]
  490:52  = -> not=  in holds-focus?
    + (boolean (if-let [bodies (seq (remove #(not= :uneval (z/tag %)) (mapping-body-locs loc ns-info)))]
  491:38  last -> first  in holds-focus?
    - (holds-focus? (last bodies) ns-info)
    + (holds-focus? (first bodies) ns-info)
  493:52  some -> every?  in holds-focus?
    - (and (not= [loc] results) (some #(holds-focus? % ns-info) results)))))))))
    + (and (not= [loc] results) (every? #(holds-focus? % ns-info) results)))))))))

To watch a new test fail on a survivor, apply it to the file, such as:
  clojure -M:test:mutate cljs-patrol.groups.reagent --apply '490:43:remove'

13 mutants: 9 killed, 4 survived, 0 no coverage, 0 unviable, 0 timed out.
Score 69%, covered score 69%.
```

While it runs, the console shows what it does. A run of `mutate-source` in this repository printed:

```text
Baseline: 41 tests in 1 namespace, to record which tests call each function …
Baseline passed in 4.4 s.
33 mutants of mutacio.main in 1 definition against 1 test namespace, timeout 8614 ms for every test, less for selected tests
mutate-source  .................................  33/33 killed  [33/33]

. killed  S survived  N no coverage  T timed out  U did not compile
```

A failed, missing, stuck or timed-out baseline job stops setup with exit 2, stops every baseline worker, writes no
reusable baseline and runs no mutants. It never counts as caught. A requested EDN report records
`:stop-reason :baseline-failed`, `:baseline-failure`, the failed work and phase times. Each attempt gets the full
`--baseline-timeout` limit, with the existing `--timeout` fallback and 600000 ms default. An interruptible explicit
recording timeout can retry; a default-limit timeout or stuck attempt stops setup. Worker supervision adds 10000 ms per
attempt, apart from bounded lock waits, dump collection and shutdown. Worker logs identify the phase, job, slot,
generation and exit code when available. The report's `:baseline-failed-work-ms` and each job's `:failed-work-ms` stay
separate from accepted times. They do not change mutant limits or enter the cache.

First the baseline: the tests run once without a planted bug, and the run records which tests call each function. Then
each function gets a line with a mark for each planted bug as it runs, and its counts when it ends. `[33/33]` is how far
the whole run is. The legend explains the marks. A planted bug that the cache already holds does not run, so it gets no
mark.

The selected tests of a planted bug run fastest first, by their times in the baseline, so a fast test that catches it
saves the slow ones. The stages end at 1, 10, 60 and 180 seconds of baseline time from the start of the ordered list,
then the rest. A unit is a test, or a whole namespace with once-fixtures. Each stage holds at least one unit and ends
before the next unit would pass its budget. A large unit skips the budgets it passes. A short plan has fewer stages, and
missing test times keep one stage.

The runner checks each stage without a mutation only when a planted bug passes the earlier stages. Each check runs all
tests from the start through that stage. A failed check falls back to every test. A check that stays stuck stops the
target. If the planted bug already ran a stage, the runner first looks for changed files, and a file change stops the
run instead. A stuck first check gets no file check. After a new check, the bug replays all checked tests so its later
tests see its own state. Later bugs run the checked stages in order, each test once. A survivor passes every stage. Each
definition checks its own stages. A timeout retry runs all checked tests with three times the last check's limit, then
continues to the next stage if it passes. A fixed timeout or a stuck run gets no retry. After a fallback, a retry runs
every test. Its limit is three times the all-tests mutant limit calculated from the measured baseline. A middle stage's
shorter limit can catch a bug that only slows a test. The report names it as timed out. The EDN report keeps the total
check time in `:plan-ms` and each check's tests, time, decision and number from 1 in `:plan-stages`. Each mutant's `:ms`
sums every stage, replay and retry. These times and each mutant's time survive a restart in a new JVM. Reused outcomes
from an earlier command have no time. When a later check gets stuck or a restore fails with stages left,
`:unfinished-ms` keeps the time of the mutant's completed runs across JVMs, as it does for a mutant whose tests changed
a file. It is absent when zero. The mutant has no outcome and is not counted or cached. The CI summary adds this time to
"Mutants" under "Where the time went".

A failed restore stops the target. A planted bug that passed only some stages before that failure has no outcome: it is
not counted as a survivor or cached, and runs again on the next run. A bug that passed every stage keeps its survivor
outcome even if its restore failed.

To save a full test run for each mutant that no test reached in the baseline, add `--trust-coverage`. A mutant with an
`:uncovered` plan is then reported as `:no-coverage` at once, without loading it or running a test. Without the option,
the runner checks it with every test. A plan of `:every` still runs every test with the option. The flag also reaches
per-target child JVMs and replacements after a stuck mutant.

Test selection can miss a call, such as through a function value that a `def` captures at load time. Then this option
reports no coverage for a mutant that a test would kill. That is a false alarm, never a false kill. The EDN report marks
these mutants with `:tests-run? false` and records whole milliseconds near 0 in `:ms`. The console gives their count
once per command; each page gives its target's count once. These outcomes are not cached for reuse, so a later run
without the option checks them.

The runner assumes that each `deftest` is isolated: it sets up what it needs and does not rely on state that another
`deftest` changed. A test that passes only after another test can fail without the planted bug, which then counts as
caught. Running the tests in a random order finds such tests. Until a suite is isolated, `-a` runs every test for each
planted bug in the usual order, without stages.

After the baseline, the console lists test namespaces that each take at least 20% of its time, at most five, slowest
first. If none reaches 20%, it prints no list. The EDN report has all their times under `:test-namespace-ms`.

The tests' output stays out of the console: `*out*`, `*err*`, `System.out` and `System.err`, including writes to the
process streams from threads the tests start. A failing baseline shows its kept output. A failed recording's note shows
its first 20 lines. The runner's progress and report still print as usual. To see what the tests write as they run, add
`--show-test-output`. The runner points the process streams through itself, keeps test output and passes other output to
the console. A logging library that stored the original `System.err` or `System.out` before the first run still writes
straight to the console.

A failed recording gets one more try. This also applies when it runs past a limit given with `--baseline-timeout` or
`--timeout`. If the second try passes, the run uses its record and test times. The console names the first failure's
test and shows its output, or gives the limit, and says that the second try passed. If both tries fail, the tests run
without the record. When that plain run passes, each target's report and page name both recording failures and the cost:
every mutant now runs all N tests, and none is reported as having no coverage. This can take much longer. For example, a
test that compares a stored function with its Var can fail while recording wraps the function, yet pass without the
record.

A function value that a `def` captures at load time hides calls from test selection: the copy still calls the original
function after recording replaces its var with a wrapper. Code that compares the copy and the wrapped function by
identity can also give a different result. If recording fails twice, the note lists up to 10 holder/function pairs and
gives the fix. If recording passes, a short warning names the copies that hide calls. Do not keep a copy: read the var
each time the value is needed. For a call, `#(f %)` does it. Where code compares functions, read the var where it
collects them: a wrapper such as `#(f %)` is a new function too, so it still compares as different. The EDN report keeps
all pairs in `:captured-functions`, and the scan time in `:capture-scan-ms` of `:baseline-stages`. A reused baseline
skips the scan, the key and the warning.

A recording whose threads stay stuck stops the run. So does one past the default 10-minute baseline limit when neither
`--baseline-timeout` nor `--timeout` was given. A plain run that fails or times out still stops the run before any
mutation.

The console lists each survivor by line and column, the swap, and its function. For the first 10 lines with survivors,
it shows the line before the swaps (`-`) once, and the line after each swap (`+`) under that swap, cut around the swap
when the line is long. For more, read the page that `--html FILE` writes.

The default timeout is 1.5 times the unmutated test time, plus 2 s. Each stage's check uses the larger of its measured
time and the sum of baseline times for its checked tests to set that stage's limit. A continuation uses its own stage's
limit. After a new check, the mutant replays all checked tests with the new check's limit. A mutant run past its limit
gets one retry if its threads end within the half-second grace. The retry runs all checked tests with three times the
last check's limit, even when an earlier stage timed out. A successful retry can lead to more checks, replays and
retries. After a failed check falls back to every test, a retry runs every test. Its limit is three times the all-tests
mutant limit calculated from the measured baseline. A stuck run gets no retry. When a stuck mutant leaves work in this
target or a later one, the run continues in child JVMs. `--timeout MS` sets an exact limit and gives a mutant no retry.

The baseline may take up to 10 minutes by default. Use `--baseline-timeout MS` to give its recording attempts and plain
fallback more time. It takes a positive whole number of milliseconds. It leaves mutant limits, their second run and plan
checks unchanged. Their default limits still use the measured test times. With both options, `--baseline-timeout` sets
the baseline limit and `--timeout` keeps its meaning for mutants. The baseline limit reaches child JVMs and stays out of
both cache keys.

The console and the page's source view say which planted bugs ran again. A timeout whose threads ended shows its limit
and a larger value to try, such as "Its tests ran past 2400 ms. --timeout 7200 gives them more time." Run again with
that value and `--fresh` to tell a slow test from a loop. The cache and report keep the final outcome, whether any run
retried, and the limit that applies: a later timeout's limit, or otherwise the latest retry's limit. Updating the runner
invalidates old cached timeouts, also with `--iterate`.

An endless loop in a planted bug is expected and counts as caught. Raise `--timeout` only if the tests are slow. A bug
whose tests keep running after the timeout is listed under "Timed out". If it is the last bug left in the whole run, the
run finishes with exit 0 when there are no gaps, or 1 when there are gaps. Its thread stays alive until it ends or the
JVM exits. When other bugs are left, a stuck bug costs a new JVM, which reuses the caught timeout and the other finished
outcomes from the cache. Each target may start at most 5 new JVMs after stuck bugs. Tests that loop with no planted bug
start no new JVM. If it still stops after that limit, its exit code is 2. The console says how many new JVMs each target
started and names the bugs. Before each replacement, it names the stuck bug, says its loop counts as caught, and gives
the number of bugs left in that target. It prints one full summary per target at the end, with all finished outcomes. A
target that really stops keeps its summary and "Stopped early" with the reason. The target report keeps the same fields,
including the replacement ids in `:restarts`. A failed restore starts no new JVM. If two JVMs get stuck on the same bug,
the target stops with exit 2 and says the run made no progress, such as when the cache could not be written.

With no `-t`, the run loads every test namespace under `test/`; `-t` names them instead. The run exits 1 when there is a
test gap; the [reference](reference.md#exit-codes) lists every exit code. Every option, what is not mutated, and when
every test runs instead of the selected ones are in the [reference](reference.md) too.

The run also looks at the files and folders under the directory it runs from, after each planted bug that loaded. It
skips `.git/`, the cache folder, what git ignores, such as `target/`, and what editors write, such as `.lsp/` and
`*.swp`. When a file or folder there is new, changed or deleted, the run stops, names the planted bug that just ran and
up to 10 paths, and exits 2. It does not undo the files: restore or delete them, then make the test create its temporary
folders with `Files/createTempDirectory`, independent of the code under test. A file your editor saved during the run
also stops it: run again. The [reference](reference.md#file-guard) has the details.

The report names early stops with `:stop-reason`: `:stuck` for a planted bug whose tests keep running, `:plan-stuck` for
a check that stays stuck without a mutation, `:restore-error` for a failed restore, `:files-changed` for changed files,
and `:file-check-failed` when the file check itself throws. A failed file check drops the planted bug's cached outcome
and stops the whole run with exit 2, including later targets and new JVMs. The report and page name the failure. Check
the working directory before running again, since files may have changed.

## Read the report

The page's function table shows the time spent on each function's planted bugs that ran, in its Time (ms) column. The
page leads with the result and a to-do list of the functions with test gaps. Each gap shows:

- the forms around the line, the line now, and the line with the planted bug;
- a likely reason no test caught it, such as "Likely: no test checks both sides of this condition.";
- the closest test to extend and the tests that ran for the function.

A gap means the tests cannot tell the planted bug from your code. Close it in one of three ways, by what the code is
for:

- **The behavior matters, and no test checks it.** Add or sharpen a test that fails with the planted bug.
- **The behavior does not matter.** Make the code simpler, or remove it. A check that changes nothing anyone needs is
  code to read and keep for no gain.
- **The two can never differ.** Write the code so they cannot, such as without a check that another check already makes.
  Keep a check that is the reason the two cannot differ, such as the check of the size in
  `(when (= 1 (count xs)) (first xs))`. Mark the planted bug with a [skip marker](#skip-a-harmless-planted-bug) only
  when the code must stay as it is.

That no test failed does not tell which one it is: an untested behavior that matters looks the same. Decide from what
the code is for. For a test, test the behavior the code is for, not the planted bug itself. A test written only to catch
one swap tends to break on every refactor. Several gaps in one function usually point to one missing case. The reason is
a guess from the two operators, so it starts with "Likely". For example, `first` to `last` that goes unnoticed most
often means every test has only one item there. When that is the only possible case, the change is harmless, and the
page tags it "May be harmless".

Each function also gets one planted bug that replaces its whole body with `nil`, one for each arity, shown as `body` to
`nil`. It finds a function that has no operator to swap, or one that a test calls but never checks: "Likely: no test
checks what this function returns or does." A function that runs only for its side effects, such as printing, gives this
gap when no test checks those effects. The [reference](reference.md#what-it-mutates) says which bodies get one.

Below the gaps are tables by function and by test, then, folded, the source with every planted bug marked, all the
numbers, and the terms and sources.

A planted bug that only a test of another namespace caught, such as an end-to-end test, is caught, but the namespace's
own tests miss it. Both the console and the page list these under "Killed only by the tests of other namespaces". Give
each one a test in the namespace's own test file, so the gap does not open when the far test changes.

## Watch a new test fail

A test that closes a gap must fail with the planted bug in place. `--apply` writes one planted bug into the file, at the
place the console and the page show, and runs nothing. Run your new test, watch it fail, then put your code back with
`--restore`:

```bash
clojure -M:test:mutate cljs-patrol.groups.reagent --apply '87:4:and'
# Applied 87:4  and -> or  in key-meta-map? to src/cljs_patrol/groups/reagent.clj.
# Run the tests and watch the new test fail, then put the code back with:
#   clojure -M:test:mutate --restore
```

The position names the operator too, so a position from an older report cannot write a different planted bug, and in
`(defn width [] 80)` the body and the `80` share a place but `'2:16:body'` and `'2:16:80'` name one each. `--apply`
keeps the file's text in `.mutate-applied.edn`, so it works on a file with uncommitted changes, and `--restore` writes
that text back exactly. A second `--apply`, or a run, waits for `--restore`. `--restore` leaves a file alone that
changed after the apply, and only clears the kept text when you already put the file back by hand. Each gap the tests
ran has its command on the page; code no test calls has none, since no test can fail on it yet.

## Run again

Each run writes the outcomes to `.mutate-cache/<target-ns>.edn` after each planted bug. The next run of the same code
reuses them:

- **Resume.** A run that stopped early, or was killed, goes on where it ended. A planted bug whose tests kept running
  counts as caught and is reused, so the next run runs the others. A function whose tests keep running without any
  planted bug stops every run at the same place, until you fix those tests. `-d` and `-s` runs share the cache with a
  full run.
- **No change, no tests.** When every planted bug in scope is cached, the run reads the cache and runs no test. A
  timeout is reused even when its tests stayed stuck; run with `--fresh` to give it another try.
- **`--iterate`.** After you add tests or change code, run with `--iterate`: it keeps the caught planted bugs, and those
  that did not compile, of each function whose text did not change, and runs the others, such as the gaps and every
  planted bug of a function you edited. Timeouts, including stuck loops, are caught and kept too. It says how many it
  kept. It trusts that those are still caught, so run once without it before a merge: that run checks them again.
- **`--fresh`.** Runs every planted bug again and replaces the cache. It keeps the last run for the progress marks.

The cache also keeps the baseline's calls, test times and allowed file writes. When every hashed file and the result
options match and every allowed file still has its stored bytes, it reuses the whole record and runs no baseline tests.
A missing or changed allowed file, any changed hashed byte or `--fresh` runs the full baseline. A new JVM after a stuck
mutant can reuse the same record.

Run one runner at a time on a target: each run writes the whole cache, so the last write wins.

A plain run reuses an outcome only when the sources, the `-t` namespaces, the runner and `-a` and `--timeout` are the
same; the [reference](reference.md#cache-key) lists what counts. Each target compares with its own last run that printed
a report, only when both runs used the same test namespaces and the same `-a` setting. The order of the namespaces does
not matter for this comparison. It tags each gap that the last run also had as new or still open, on the console and the
page, also after you edit other functions, and counts the gaps closed since:

```text
Since the last run: 1 gap closed, 0 new, 3 still open, 7 open now were not run last time.
  Closed: holds-focus?/490:43/remove->filter
```

"New" counts bugs that ran last time without a gap and are open now. "Still open" counts bugs open in both runs. "7 open
now were not run last time" means those seven bugs have no earlier outcome to compare. The console and the page use the
same words. The EDN fields stay the same.

If the tests or `-a` differ, the console and the page say "Not compared with the last run: it ran other tests." No gap
is tagged new or still open, and none is listed as closed. The EDN report records
`:progress {:not-compared :other-tests}`. An older cache without a record of its last run's tests is also not
comparable. The next completed report saves that record.

The name of each planted bug, its `:id` in the cache and in the `-r` report, is its function, its line and column, and
its swap, such as `holds-focus?/490:43/remove->filter`.

## Run the whole project

Give no target to check every namespace under `src/`, or name several:

```bash
clojure -M:test:mutate                               # every namespace under src/
clojure -M:test:mutate --src-dir lib --html pages     # every namespace under lib/, a page for each
clojure -M:test:mutate my.app.core my.app.util -s main

# definitions of several namespaces
clojure -M:test:mutate my.a/f my.a/g my.b/h -s HEAD
# my.a with -d f -d g, then my.b with -d h
```

Qualified names of one namespace make one target, in the order each namespace first appears. Each target runs only its
own names, also with `--jvm-per-target`. A plain namespace selects the whole namespace, even beside a qualified name.
With several namespaces, use qualified names instead of `-d`.

The targets run one after the other in one JVM. One first run of the tests serves them all, and each target keeps its
own cache file and its own report. A run of more than one target ends with the totals of each and of all of them:

```text
Totals of 2 targets:
  my.app.core: 2 mutants: 2 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.
  my.app.util: 2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.
4 mutants: 3 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.
```

The exit code is the worst of the final target reports: here 1, for the survivor in `my.app.util`. After a planted bug
leaves a stuck thread, the command's JVM loads and mutates no more code. It runs the remaining work in new JVMs, one per
target, and waits for them, with the same limit of 5 new JVMs per target. Other early stops still stop the run with
exit 2. The cache keeps what finished. With more than one target, `-r run.edn` writes one file for the run. Other `-r`
paths and `--html` name a folder with a file for each target, such as `pages/my.app.core.html`. `--apply` takes one
namespace.

After each target finishes, the run saves its EDN file and page and replaces the combined report with the results so
far. If the command is cancelled or killed during a later target, the combined file keeps the finished targets. It has
`:partial? true`, `:targets-pending` with the missing names in command order, and `:exit 2`. The job summary names the
missing targets at the top and lists the finished ones. Both CI workflows write the summary and upload reports even when
the mutation step is cancelled. An ordinary early stop still writes its usual final report. A complete report has no
partial markers.

Each replacement uses a temporary file beside the report and an atomic move, with a plain replacement when the file
system cannot move atomically. The run removes old requested reports and their temporary files before it starts, so an
old result cannot stand in for this run. It writes once per target, with no writes after each definition and no extra
console lines for partial reports. A single target still writes once.

Keep reports in a separate folder such as `mutation/`. A report or page under `src/`, `test/`, `docs/`, another cache
input tree, or a classpath directory waits until the whole run ends, so it cannot change a later target's cache key.
This also applies to paths through symlinks and classpath folders that do not exist yet. Each child uses its own working
folder and classpath for this check. The file guard leaves out only the requested files, their temporary files, and new
parent folders they need. A test that changes another file in a report folder still stops the run. Child JVMs use the
same exclusions, without changing stored baseline write allowances.

The EDN report's `:report-prepare-ms` times output planning and old report removal. Its `:report-write-ms` is the
cumulative time of completed report writes in that writer's JVM, including rendering and replacing files, in whole
milliseconds. It excludes its own write and any writes that come later. The combined report shows the parent's work;
private child reports count their own work. Test and mutant times keep their own fields.

The targets share one baseline. It records which tests call each function of every target and how long each test takes.
The console names the targets it covers. If every target reuses all its outcomes under the same cache key, no baseline
runs. After a source change, `--iterate` still runs the full baseline, even when it reuses all outcomes. Each target
starts its file guard from a new snapshot, so the reports of earlier targets do not stop the run. Files that the
baseline rewrote with the same bytes may still be rewritten by each target. After a plain run hands the work to new
JVMs, the command keeps its original guard. It checks before the first new JVM, after each new JVM ends, and before the
next target starts. A change stops the whole run with exit 2.

Only the command's JVM writes your reports and pages, once from each target's final result. Children write EDN reports
in the cache folder and get no `--html`. A plain JVM that hands off writes no report or page. After a handoff, your
files appear when the run ends. A file-change stop found after a child ends also appears on the page. Without a handoff,
the command writes each target's files as soon as it finishes, as before.

To keep the targets apart, give `--jvm-per-target`. Each target then runs in a JVM of its own, with the classpath and
JVM options of the command. A stuck bug starts a new JVM for the same target, up to the limit above. Other early stops
end only that target, and the run goes on with the next one, with exit 2 at the end. A stuck last bug of a child
finishes that child normally, even when later targets are left. A target whose tests changed a file or whose file check
failed still stops the whole run, since every JVM works in the same folder. It takes longer, since each JVM starts and
loads the code again. Run the same command with `--fresh` in the two modes to compare them: an outcome that differs
shows a target that changes a later one.

Some namespaces should not be mutated, such as one that starts a server or that the tests use to run. Put `:mutate/skip`
with the reason in its `ns` form, and a run with no target leaves it out and says why:

```clojure
(ns my.app.server
  "Start and stop the HTTP server."
  {:mutate/skip "starts a real server on a port"}
  (:require [my.app.core :as core]))
```

```text
Skipped my.app.server: starts a real server on a port
```

A run that names `my.app.server` still runs it, so `-d` can check one of its functions.
[ADR 0010](adr/0010-run-several-targets-in-one-command.md) explains why the targets share one JVM.

## Run it each night

A run of the whole project can take from minutes to an hour, too long for each pull request. Run it each night in CI
instead: a survivor, a timeout or a slower run shows the next morning. This GitHub Actions workflow does it for a
project with the `:mutate` alias of [Run it](#run-it). Save it as `.github/workflows/mutation.yml`:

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

      - name: Fail on a survivor or an early stop
        if: steps.mutate.outputs.exit != '0'
        run: |
          echo "The run ended with exit code ${{ steps.mutate.outputs.exit }}: 1 for a survivor, 2 for an early stop."
          exit 1
```

- **What it checks:** every namespace under `src/`, except those with `:mutate/skip`. Name targets or add `--src-dir` as
  in [Run the whole project](#run-the-whole-project) to change that.
- **Each run starts fresh.** CI keeps no `.mutate-cache/` between runs, so every mutant and the baseline run again.
- **Where to look:** a failed run sends GitHub's mail. The log lists the survivors of each target, and the artifact
  `mutation-reports` holds `run.edn` and a page for each target.
- **The time:** `run.edn` keeps each JVM's plan and mutant times. Its `:trace` names each slow execution's JVM, start,
  elapsed time and slowest test. Steps over one second stay individual; shorter steps keep counts and totals per
  definition, kind and JVM. Worker baseline work stays separate from elapsed wall time. The job summary lists the ten
  slowest definitions, with plan checks and mutants apart, their slowest tests and the time no step or named phase
  explains. See [the reference](reference.md) for every key.
- **A long run:** raise `timeout-minutes`. A target that stops early, such as after a file change, makes the job fail
  with exit 2.
- **A quiet repository:** GitHub turns a schedule off after 60 days with no activity in the repository. Turn it on again
  on the Actions page.

The runner's pull request workflow, `.github/workflows/pr-mutation.yml`, uses `--trust-coverage` to keep the changed
lines check within its 60-minute limit. The nightly omits the option and keeps the full check as a safety net for calls
that test selection missed.

The runner checks its own code each night in `.github/workflows/nightly.yml`. It skips a night when `main` did not
change. It runs one job per target in parallel, each with a 2-hour limit. A summary job merges the reports and writes a
table of the survivors and times. It also lists targets that wrote no report.

## Skip a harmless planted bug

When a planted bug behaves the same as the original in every case, no test can catch it. First see if the code can be
written so the two cannot differ. When it must stay as it is, mark the planted bug once with the operator and the
reason, and the runner leaves it out of later runs and of the score. The console, the EDN report and the page list it as
ignored, with the reason.

```clojure
(defn pick [xs] (first xs)) ; mutate: skip first: xs holds one item

(defn both [x]
  ; mutate: skip when: x is never nil here
  (when x :one))

(defn ^{:mutate/skip "wraps a JDK call"} wrapped [x] (if x 1 2))

(defn also-wrapped
  {:mutate/skip "wraps a JDK call"}
  [x]
  (if x 1 2))
```

A changed number is named by its text, such as `; mutate: skip 0: zero is the floor`, and a body replaced by `nil` by
`body`, on the line where the body's first form starts, such as `; mutate: skip body: only logs`. A comment after code
skips that operator on its own line, and a comment on a line of its own skips it on the next line of code in the same
form. Other planted bugs on the same line still run. `:mutate/skip` on a definition's name, or in a `defn`'s attribute
map, skips all of its planted bugs, and its value must be the reason, as a string. Only real comments count, not the
same words in a string or docstring. A comment that starts like a marker but does not follow the pattern, such as
`; mutate:skip first: ...`, stops the run, and so does `:mutate/skip` on a form the runner does not mutate, such as a
`defmacro`. The run warns about a marker that matches no planted bug or has no code after it in its form, so stale
markers do not pile up. Skip only what you have read and judged harmless: a skipped line is a line no test checks.

## Why it works this way

Each choice below has a record with the options it beat and when to look at it again. The records were written in
cljs-patrol, and [`docs/adr/`](adr/README.md) lists them.

- **One warm JVM, one form at a time** ([ADR 0001](adr/0001-mutation-testing-in-one-jvm.md)). Evaluating one changed
  form costs milliseconds, where a new JVM for each mutant costs 30 to 60 s. Only the tests that call a function run for
  its mutants.
- **Operators and the numbers of function code, never names**
  ([ADR 0002](adr/0002-mutation-test-which-code-the-runner-changes.md)). A number in data would run every test for a
  change no test checks on purpose. A changed name or `defmethod` dispatch value would leave a var or a method behind,
  and a `^:const` value is copied into its callers, so a changed value takes no effect. A harmless mutant is skipped
  with a reason, which stays next to the code.
- **`--apply` keeps a copy, not git** ([ADR 0003](adr/0003-mutation-test-undo-apply-with-a-kept-copy.md)). It works on
  code that is not committed yet, which is when you write the new test, and `--restore` never overwrites a later edit.
- **A page in plain words** ([ADR 0004](adr/0004-mutation-test-report-in-plain-words.md)). The Stryker viewer showed
  each mutant but not what to do. The page leads with the gaps and the next step, and uses the same score as the
  console.
- **A body replaced by `nil`** ([ADR 0005](adr/0005-mutation-test-replace-a-body-with-nil.md)). A function with no
  operator and no number gives no swap, so one more mutant per arity shows a function that no test checks at all.
- **A cache that only trusts unchanged sources** ([ADR 0006](adr/0006-mutation-test-cache-and-resume.md)). A run reuses
  an outcome only when the source files, the runner and the options are the same as in the last run, so a reused outcome
  is the one a new run would give. `--iterate` trusts caught outcomes after a change, for the work of adding tests.
- **Stop when a test changes a file** ([ADR 0007](adr/0007-mutation-test-stop-when-a-test-changes-a-file.md)). A planted
  bug can turn the temporary folder of a test into the working directory. The runner puts back only the code it changed,
  so it stops and names the files. A snapshot after every planted bug that loaded finds a file however it was made, and
  costs less than the run itself.

## Words

The HTML page is written for a reader who has not met mutation testing before, so it uses plain words. The console
report and the EDN file use the usual words, which also name the outcomes in the code.

| Page            | Console and EDN                 | Other tools                  | Meaning                                                                                                                                                     |
| --------------- | ------------------------------- | ---------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- |
| planted bug     | mutant                          | mutant                       | One small change to the code under test, such as `when` to `when-not`. The tests never change.                                                              |
| body to nil     | body mutant (`:swap :body`)     | replace function body        | One planted bug for each arity of a function: its whole body becomes `nil`. `--apply` and skip markers name it `body`.                                      |
| caught          | killed (`:killed`)              | killed, detected             | A test failed, or the changed code threw while it loaded.                                                                                                   |
| not caught      | survived (`:survived`)          | survived, undetected, missed | Every test that ran passed.                                                                                                                                 |
| never run       | no coverage (`:no-coverage`)    | no coverage, NoCoverage      | The baseline recorded no call of the changed function, and every test passed with the planted bug, or `--trust-coverage` skipped its tests.                 |
| test gap        | survivor or no coverage         | survivor, undetected mutant  | A planted bug that is not caught or never run: a real bug of that shape could hide there.                                                                   |
| may be harmless | (none)                          | equivalent mutant            | A change that may behave the same as the original in every case, so no test can catch it.                                                                   |
| timed out       | timed out (`:timeout`)          | timeout                      | The tests ran past the time limit. Left out of the score. Stryker counts a timeout as detected; we do not.                                                  |
| did not compile | unviable (`:unviable`)          | unviable, compile error      | The changed code could not be read or compiled. Left out of the score.                                                                                      |
| ignored         | ignored (`:ignored`)            | ignored                      | Left out with a `; mutate: skip` comment or `:mutate/skip` metadata, with a reason. Not run, and left out of the score.                                     |
| score           | score                           | mutation score               | Caught, divided by caught, not caught and never run.                                                                                                        |
| covered score   | covered score                   | covered score, test strength | Caught, divided by caught and not caught: how well the tests check the code they run.                                                                       |
| reaches         | a definition's tests (`:tests`) | covered by                   | The test ran for the planted bug: every test its function ran when none failed, or only the test that caught it, since the run stops there.                 |
| caught by       | killed by (`:killed-by`)        | killed by                    | The test that failed first for one planted bug. A run stops there, so a test that would also fail later is not named. A failure in a fixture names no test. |
| closest test    | (none)                          | (none)                       | On the page only: among the tests a function ran, the one that caught the most of its other planted bugs.                                                   |

The page's "By test" table counts the planted bugs a test reaches, and the gaps it reaches and still passes, not the
planted bugs it caught.

## More Information

- [ADR 0001: Test The Tests By Mutation In One JVM](adr/0001-mutation-testing-in-one-jvm.md). The decision and the
  options it was weighed against.
- The runner: [`src/mutacio/main.clj`](../src/mutacio/main.clj), its command line, with one namespace per job under
  [`src/mutacio/`](../src/mutacio/), and its page: [`src/mutacio/html.clj`](../src/mutacio/html.clj).
- Petrović, Ivanković, Fraser, Just.
  [Practical Mutation Testing at Scale: A view from Google](https://arxiv.org/abs/2102.11378). IEEE TSE, 2021. Google
  shows at most one surviving mutant per line, and skips "arid" code such as logging, which raised the share of mutants
  developers found useful from about 15% to 89%.
- Petrović, Ivanković, Fraser, Just.
  [Does mutation testing improve testing practices?](https://arxiv.org/abs/2103.07189) ICSE, 2021. Developers who saw
  mutants wrote more and better tests over time.
- Petrović et al.
  [Please fix this mutant: How do developers resolve mutants surfaced during code review?](https://research.google/pubs/please-fix-this-mutant-how-do-developers-resolve-mutants-surfaced-during-code-review/)
  ICSE SEIP, 2023. How developers act on the mutants a review shows them.
- Schuler, Zeller.
  [(Un-)Covering Equivalent Mutants](https://www.st.cs.uni-saarland.de/publications/files/schuler-icst-2010.pdf).
  ICST, 2010. How often a survivor is an equivalent mutant, and what it costs to check one by hand.
- Stryker.
  [Mutant states and metrics](https://stryker-mutator.io/docs/mutation-testing-elements/mutant-states-and-metrics/). The
  usual names for each outcome and score.
- cargo-mutants. [Using the results](https://mutants.rs/using-results.html). Test the behavior, not the mutant.
