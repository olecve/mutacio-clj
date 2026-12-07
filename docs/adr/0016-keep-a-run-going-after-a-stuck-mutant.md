# ADR 0016: Keep A Run Going After A Stuck Mutant

## Status

Accepted, 2026-12-07 (proposed 2026-12-07)

## Context

This record replaces one part of [ADR 0010](0010-run-several-targets-in-one-command.md): what happens after a stuck
mutant. ADR 0010 says: "In one JVM, a stop stops the whole run, since a stuck thread or a namespace that stays mutated
changes every later target." For `--jvm-per-target`, it says that a stuck mutant ends only that JVM, and the exit code
is 2. The other parts of ADR 0010 stay.

A mutant is stuck when its tests still run after the timeout and do not stop on an interrupt, such as an endless loop.
An endless loop is an expected effect of a mutant, and it counts as caught. But the live thread can change the outcomes
of later mutants in the same JVM, so the runner must not load more code there.

MC-0078 made a stuck last mutant finish the run. A stuck mutant in the middle still stopped it. On a consumer project
with v0.1.5 (2026-12-07), mutant 19 of 118 looped forever, and the run stopped with 99 mutants not run and exit code 2.
The cache kept the outcomes, so the same command went on from mutant 20, but only when the user knew to run it again.

## Decision

After a stuck mutant, the run goes on in a new JVM for the same target. The new JVM reuses the cache, so it runs only
the mutants that are left. The stuck mutant counts as caught.

The parts:

- **`--jvm-per-target`.** The command's JVM already runs each target in a JVM of its own. It starts a new JVM for the
  target.
- **A plain run.** The command's JVM, which holds the stuck thread, loads and mutates no more code. It runs the rest of
  the work in new JVMs, one for each target, as `--jvm-per-target` does, and waits for them.
- **The file guard.** A plain run keeps the guard reference from its own baseline. It checks before the first new JVM,
  after each new JVM ends, and before the next target starts. A changed file stops the run with exit code 2 and the
  usual message. Report and page paths stay in the guard. In `--jvm-per-target`, the stuck thread ends with its JVM
  before the next JVM starts, so the parent needs no guard.
- **No progress.** If two JVMs in a row stop on the same stuck mutant id, stop the target with exit code 2. Name the
  mutant and say the run made no progress, such as when the cache could not be written.
- **A limit.** A target may start at most 5 new JVMs. After that, it stops with exit code 2, as before.
- **Only a stuck mutant.** A stuck plan, whose tests loop with no mutation, starts no new JVM: the tests would loop
  there too, and the cache has no outcome for it. A failed restore, a crash and a changed file keep their stop rules. A
  stuck mutant with a failed restore starts no new JVM. Keep the error on its result and in `:restore-error` on the
  summary, next to `:stuck-mutant`.
- **The report.** Each target report has `:restarts`, the ids of the stuck mutants that started a new JVM. The console
  prints one line for each target that started one. The final outcomes and the exit code come from the last JVM of each
  target.
- **Report files.** Only the command's JVM writes the user's EDN reports and pages, once from each final summary.
  Children write their EDN reports in the cache folder and get no `--html`. A plain JVM that hands off writes no report
  or page. The command's JVM writes them when the whole run ends, for every target, so no file the run writes changes
  the cache key or the file guard of a later target. A file-change stop also appears on the page.
- **`--fresh`.** It applies to the first JVM only. A new JVM reuses what the run before it cached.

A plain run with one target, where a mutant in the middle gets stuck:

```mermaid
flowchart TD
  start([The command starts its JVM]) --> load[The command's JVM loads the code and runs the baseline]
  load --> next{A mutant is left?}
  next -- no --> report[The command's JVM prints the report of the last JVM, and the new JVMs of each target]
  next -- yes --> run[Run the next mutant and save its outcome in the cache]
  run --> stuck{Its test thread still runs after the timeout?}
  stuck -- no --> next
  stuck -- yes --> caught[Save it as caught. The command's JVM loads no more code and waits for new JVMs]
  caught --> limit{The target started 5 new JVMs?}
  limit -- yes --> stop([The target stops with exit code 2])
  limit -- no --> child[The command's JVM starts a new JVM for the target, with the same cache]
  child --> reuse[The new JVM loads the code, runs the baseline and reuses the cached outcomes]
  reuse --> left{A mutant is left?}
  left -- no --> done[The new JVM writes its report]
  left -- yes --> crun[Run the next mutant and save its outcome]
  crun --> cstuck{Stuck?}
  cstuck -- no --> left
  cstuck -- yes --> cend[Save it as caught. The new JVM ends]
  cend --> limit
  done --> report
```

With several targets, once the command's JVM waits, each later target also runs in a new JVM of its own.
`--jvm-per-target` already runs each target in a new JVM, so a stuck mutant ends only that JVM.

## Options

### A new JVM for the rest of the target (chosen)

- Good, because the run finishes, and the user does not need to run the command again.
- Good, because a run without a stuck mutant keeps one warm JVM and pays nothing.
- Good, because it uses the JVMs of `--jvm-per-target` and the cache that exist, with no new protocol.
- Bad, because each stuck mutant costs a JVM start, the loading of the namespaces and a baseline in the new JVM.
- Bad, because a plain run now has two modes: one JVM until a stuck mutant, then new JVMs.

### Stop the run, as before (rejected)

Rejected because the user loses the rest of the run, and agents do not know that the same command goes on from the
cache.

### Stop the thread by force (rejected)

- Good, because the JVM would go on, with no new JVM.
- Bad, because `Thread.stop` throws `UnsupportedOperationException` since JDK 20 and is removed in JDK 26.
- Bad, because the debugger APIs that still stop a thread, JVMTI `StopThread` and JDWP `ThreadReference.Stop`, need an
  agent in the JVM of the tests.
- Bad, because they are as unsafe as `Thread.stop`: the exception comes at any point, and can leave locks, objects or
  class initialization broken. The point is to keep the JVM clean for the next mutant.

### Stop a loop in the mutated code at its deadline (deferred)

- Good, because the runner rewrites and evaluates the mutated form itself, so it can add a check of a deadline to each
  loop of the mutated definition. A loop that passes the deadline throws in its own thread, and the same JVM goes on.
- Good, because the reported loop was of this kind: a `loop` with `recur` in the mutated definition.
- Bad, because a loop in code that the mutant did not change gets no check, so a new JVM stays the fallback.
- Bad, because each pass of the loop pays for the check, and macros such as `doseq` and lazy sequences need more study.

MC-0085 records this idea. It adds to this decision and does not replace it.

### Worker JVMs that a supervisor replaces (deferred)

- Good, because it is the full answer: workers run in parallel, and a stuck worker is replaced.
- Bad, because it needs milestone `m-0` first. [ADR 0013](0013-supervise-the-worker-jvms.md) and MC-0063 hold the plan.

When the worker JVMs ship, they take over this decision, with the same limit and report.

## Consequences

- A run with stuck mutants finishes unless a target reaches the limit, makes no progress, fails a restore, or changes a
  file. Its exit code follows the final reports.
- A stuck mutant costs more time than before, but less than a second command by hand.
- A plain run after a stuck mutant behaves like `--jvm-per-target`: each later target gets its own JVM and baseline.
- Each new JVM gets the cache folder of the command's JVM, so all JVMs of a run share one cache.
- With several targets, the `-r` and `--html` files of each target appear when the whole run ends, not when that target
  ends. The cache keeps each outcome as it finishes, so a run stopped early loses no work, only its files.

## Confirmation

- `--jvm-per-target` with a stuck mutant in the middle of a target runs every mutant, counts the stuck one as caught,
  and names it in `:restarts`.
- A plain run with the same project gives the same outcomes, with the rest run in new JVMs.
- More stuck mutants than the limit stop the target with exit code 2.
- A stuck plan, a crash and a changed file start no new JVM.
- A stuck test that writes during the handoff stops the plain run with `:files-changed` and exit code 2.
- A stuck mutant with a failed restore keeps the error in its result and summary, starts no new JVM and exits with 2.
- A cache that cannot be written stops after two JVMs get stuck on the same mutant.

## Implementation

1. MC-0084: the new JVMs in both modes, the limit, `:restarts`, the tests and the docs.

## Revisit when

- Worker JVMs of milestone `m-0` ship. Then the supervisor replaces a stuck worker, and this mode goes away.
- Users see runs that reach the limit often. Then measure how many stuck mutants a target has, and change the limit.
- A new JVM after a stuck mutant takes much longer than the rest of the run, such as for a large baseline. Then reuse
  the record of test calls across runs (MC-0074) in the new JVM.
- The deadline check of MC-0085 ships. Then measure how many stuck mutants still need a new JVM.

## More Information

- The task: [MC-0084](../../backlog/tasks/mc-0084%20-%20Keep-the-run-going-after-a-stuck-mutant.md).
- The stuck last mutant:
  [MC-0078](../../backlog/tasks/mc-0078%20-%20Finish-a-run-whose-last-mutant-gets-stuck-and-count-the-loop-as-caught.md).
- `Thread.stop`: [JDK-8293852](https://bugs.openjdk.org/browse/JDK-8293852) and
  [JDK-8368370](https://bugs.openjdk.org/browse/JDK-8368370).
- The deadline idea: [MC-0085](../../backlog/tasks/mc-0085%20-%20Stop-a-loop-in-the-mutated-code-at-its-deadline.md).
- The rule this record replaces: "The exit code" and "The second mode" in
  [ADR 0010](0010-run-several-targets-in-one-command.md).
