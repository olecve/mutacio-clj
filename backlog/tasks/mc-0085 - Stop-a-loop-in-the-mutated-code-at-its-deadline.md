---
id: MC-0085
title: "Stop a loop in the mutated code at its deadline"
status: Idea
labels: ["run"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
dependencies: ["MC-0084"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant that makes a loop run forever leaves a test thread that an interrupt does not stop. MC-0084
([ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md)) then goes on in a new JVM, which costs a JVM
start, the loading of the namespaces and a baseline for each stuck mutant.

The JDK cannot stop such a thread safely. `Thread.stop` throws `UnsupportedOperationException` since JDK 20 and is
removed in JDK 26. The debugger APIs (JVMTI `StopThread`, JDWP `ThreadReference.Stop`) still exist, but they need an
agent and are as unsafe as `Thread.stop`.

mutacio has another way: it rewrites the mutated form and evaluates it itself. So it can put a check of a deadline into
the loops of the mutated definition.

In the report from a consumer project (MC-0084), the loop was in the mutated definition: a `loop` with `recur` whose
predicate the mutant turned around.

### Idea

- When the runner evaluates a mutant, add a check to each `loop`/`recur` and each call of the definition to itself in
  the mutated form. The check reads a deadline that the test run sets, and throws when the deadline passed.
- The throw ends the loop in its own thread, so the JVM stays clean and the next mutant runs there. No new JVM.
- A mutant that throws from this check counts as timed out, not as killed by a failing test.
- The original form gets no check, so the baseline and the tests without a mutant do not change.
- A loop in code that the mutant did not change, such as an unmutated loop that calls a mutated predicate, gets no
  check. A new JVM (MC-0084) stays the fallback for it.

How a stuck mutant would end, with the check and with the new JVM of MC-0084 as the fallback:

```mermaid
flowchart TD
  start([The runner evaluates the mutant, with a check in each of its loops]) --> run[The tests run in the same JVM]
  run --> ends{The tests end before the timeout?}
  ends -- yes --> outcome[Killed or survived, as now]
  ends -- no --> where{Is the loop in the mutated code?}
  where -- yes --> check[The check sees the deadline passed and throws in the loop]
  check --> clean[The thread ends. The mutant is timed out, counts as caught]
  clean --> same[The next mutant runs in the same JVM]
  where -- no --> stuck[The thread keeps running: a stuck mutant]
  stuck --> newjvm[The run goes on in a new JVM, as MC-0084 does]
  outcome --> same
```

### Questions

- The cost of the check in a hot loop: measure it on the runner's own code and a consumer project.
- Loops that a macro makes, such as `doseq`, `dotimes` and `while`: check them after macro expansion, or only the forms
  written in the source.
- A test that catches every `Throwable` would hide the throw. Use an `Error` subclass, and check whether the thread
  still ends.
- Laziness: a lazy sequence that the mutant makes endless and that a test consumes does not loop in the mutated form.

### Sources

- [JDK-8293852](https://bugs.openjdk.org/browse/JDK-8293852): `Thread.stop` throws `UnsupportedOperationException`.
- [JDK-8368370](https://bugs.openjdk.org/browse/JDK-8368370): `Thread.stop` is removed.

<!-- SECTION:DESCRIPTION:END -->
