# ADR 0016: Go On In A New JVM After A Stuck Mutant

## Status

Proposed, 2026-12-07

## Context

This record replaces one part of [ADR 0010](0010-run-several-targets-in-one-command.md): what happens after a stuck
mutant. ADR 0010 says: "In one JVM, a stop stops the whole run, since a stuck thread or a namespace that stays mutated
changes every later target." For `--jvm-per-target`, it says that a stuck mutant ends only that child, and the exit code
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

- **`--jvm-per-target`.** The parent starts a new child for the target.
- **A plain run.** The JVM with the stuck thread becomes the parent. It loads and mutates no more code. It runs the rest
  of the work in child JVMs, one for each target, as `--jvm-per-target` does.
- **A limit.** A target may start at most 5 new JVMs. After that, it stops with exit code 2, as before.
- **Only a stuck mutant.** A stuck plan, whose tests loop with no mutation, starts no new JVM: the tests would loop
  there too, and the cache has no outcome for it. A failed restore, a crash and a changed file keep their stop rules.
- **The report.** Each target report has `:restarts`, the ids of the stuck mutants that started a new JVM. The console
  prints one line for each target that started one. The final outcomes and the exit code come from the last JVM of each
  target.
- **`--fresh`.** It applies to the first JVM only. A new JVM reuses what the run before it cached.

## Options

### A new JVM for the rest of the target (chosen)

- Good, because the run finishes, and the user does not need to run the command again.
- Good, because a run without a stuck mutant keeps one warm JVM and pays nothing.
- Good, because it uses the child JVMs and the cache that exist, with no new protocol.
- Bad, because each stuck mutant costs a JVM start, the loading of the namespaces and a baseline in the new JVM.
- Bad, because a plain run now has two modes: one JVM until a stuck mutant, then children.

### Stop the run, as before (rejected)

Rejected because the user loses the rest of the run, and agents do not know that the same command goes on from the
cache.

### Stop the thread by force (rejected)

Rejected because the JDK has no safe way to stop a thread that does not respond to an interrupt. `Thread.stop` throws
`UnsupportedOperationException` since JDK 20.

### Worker JVMs that a supervisor replaces (deferred)

- Good, because it is the full answer: workers run in parallel, and a stuck worker is replaced.
- Bad, because it needs milestone `m-0` first. [ADR 0013](0013-supervise-the-worker-jvms.md) and MC-0063 hold the plan.

When the worker JVMs ship, they take over this decision, with the same limit and report.

## Consequences

- A run with stuck mutants finishes. Its exit code follows the outcomes, unless a target reaches the limit.
- A stuck mutant costs more time than before, but less than a second command by hand.
- A plain run after a stuck mutant behaves like `--jvm-per-target`: each later target gets its own JVM and baseline.
- Each child gets the cache folder of the parent, so all JVMs of a run share one cache.

## Confirmation

- `--jvm-per-target` with a stuck mutant in the middle of a target runs every mutant, counts the stuck one as caught,
  and names it in `:restarts`.
- A plain run with the same project gives the same outcomes, with the rest run in child JVMs.
- More stuck mutants than the limit stop the target with exit code 2.
- A stuck plan, a crash and a changed file start no new JVM.

## Implementation

1. MC-0084: the new JVMs in both modes, the limit, `:restarts`, the tests and the docs.

## Revisit when

- Worker JVMs of milestone `m-0` ship. Then the supervisor replaces a stuck worker, and this mode goes away.
- Users see runs that reach the limit often. Then measure how many stuck mutants a target has, and change the limit.
- A new JVM after a stuck mutant takes much longer than the rest of the run, such as for a large baseline. Then reuse
  the record of test calls across runs (MC-0074) in the new JVM.

## More Information

- The task: [MC-0084](../../backlog/tasks/mc-0084%20-%20Go-on-in-a-new-JVM-after-a-stuck-mutant.md).
- The stuck last mutant:
  [MC-0078](../../backlog/tasks/mc-0078%20-%20Finish-a-run-whose-last-mutant-gets-stuck-and-count-the-loop-as-caught.md).
- The rule this record replaces: "The exit code" and "The second mode" in
  [ADR 0010](0010-run-several-targets-in-one-command.md).
