# ADR 0010: Run Several Target Namespaces In One Command

## Status

Accepted, 2026-12-03 (proposed 2026-12-02); partially superseded by ADR 0015 and ADR 0016

## Outcome

2026-12-03: the two modes were measured on commit `6ccafe0`, on one machine with no other work. Each run used the same
five targets with `--fresh`: `mutacio.apply`, `mutacio.error`, `mutacio.parser`, `mutacio.progress` and
`mutacio.report`. The full run of `src/` was not measured.

| Run                                                          | Time  | Mutants | Killed | Timed out |
| ------------------------------------------------------------ | ----- | ------- | ------ | --------- |
| One JVM, first run                                           | 865 s | 176     | 176    | 0         |
| `--jvm-per-target`, right after                              | 766 s | 176     | 176    | 0         |
| One JVM, second run, with the time of each mutant            | 717 s | 176     | 176    | 0         |
| `mutacio.report` alone in a new JVM, the time of each mutant | 386 s | 91      | 88     | 3         |

These facts follow:

- **The time of a run changes by more than the difference of the modes.** The two runs of one JVM took 865 s and 717 s.
  So the 11 % difference between the first two runs does not show that one mode is faster. The heat of the machine is
  the probable cause.
- **One JVM does not get slower during a run.** In the second run of one JVM, the 91 mutants of `mutacio.report` took
  331 s after the four other targets. Alone in a new JVM, they took 348 s. For the mutants that took more than 200 ms,
  the median time in the long JVM was 0.90 of the time in the new JVM. The loaded classes grew from 41,895 to 74,690
  during `mutacio.report` in the long JVM, and its garbage collection took 7.3 s, against 3.7 s in the new JVM.
- **The baselines of new JVMs are slower.** In one JVM, each baseline took 26.0 s to 27.1 s. In the child JVMs, they
  took 26.7 s to 44.0 s.
- **The outcomes of the modes can differ through timeouts.** `mutacio.report` alone in a new JVM had 3 timed-out mutants
  in `print-report` (`seq -> empty?`, `filter -> remove` and `when -> when-not`) that one JVM killed. A timeout counts
  as caught, so no gap changed. No outcome changed because of state that a target left behind.
- **One target takes most of the time.** `mutacio.report` took 331 s of the 717 s. This affects `--jobs N` (MC-0016):
  one target for each child JVM makes the other children wait for the largest one.

So one JVM stays the default. A pool of worker JVMs that are replaced after a set amount of work was considered and
dropped, since one JVM does not get slower. The comparison with `bin/mutate-self` in the Confirmation was not run: the
script started a JVM and ran a baseline for each target, as `--jvm-per-target` does.

2026-12-03, later: the first full run that completed, `clojure -M:test:mutate --fresh` with no target, on commit
`1923842`. It ran the 8 namespaces above, printed the 4 namespaces with `:mutate/skip` and their reasons, and took 1859
s. Of 730 mutants, 723 were killed, 3 survived and 4 were unviable, so the exit code was 1. Two earlier runs stopped:
one at a mutant of `main/output-file` that made a test write pages into the working directory, which
[#16](https://github.com/olecve/mutacio-clj/pull/16) fixed, and one on purpose. The 3 survivors showed code that was not
needed, and [#20](https://github.com/olecve/mutacio-clj/pull/20) removed it.

The Confirmation is met as follows:

- The command with no target runs the 8 namespaces and prints the 4 skips with their reasons. The comparison of its
  outcomes with `bin/mutate-self` was replaced by the comparison of the two modes above, with the same outcomes.
- No time of `bin/mutate-self` on the same commit exists. Its last run took 18 min 12 s on 2026-12-01, on an older
  commit with fewer tests, so the two times cannot be compared.
- The pull request of MC-0006, [#14](https://github.com/olecve/mutacio-clj/pull/14), is merged.

So this record is accepted. [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md), which is Proposed, plans to replace
the last step of the Implementation, child JVMs for the targets at the same time.

## Context

The runner takes one target namespace for each command ([ADR 0001](0001-mutation-testing-in-one-jvm.md)). It starts one
JVM, loads the target and the test namespaces, runs a baseline of the tests, and then runs each mutant of the target.

These facts follow:

- **A script for a full run.** To check all of a project, a person runs the command once for each namespace. In this
  repository, `bin/mutate-self` (MC-0052) does this for 8 namespaces. On 2026-12-01, `bin/mutate-self --fresh` took 18
  min 12 s.
- **The same work again for each target.** Each command starts a JVM, loads all 12 test namespaces, and runs a baseline
  of all the tests. On this repository, one baseline of 318 tests took 18.2 s to 18.7 s, so the 8 baselines took about
  2.5 min of the 18 min. The time to start a JVM and load the namespaces was not measured here.
- **Code that the runner cannot mutate in itself.** A mutant in `run`, `cache`, `guard` or `git` can break the runner
  that tests it (MC-0024). A run over all of `src/` must leave these namespaces out. Full runs of the other 8 namespaces
  of this repository work: `apply`, `error`, `forms`, `html`, `main`, `parser`, `progress` and `report`.
- **No mutants in parallel in one JVM.** The runner loads each mutant into the live namespace, and the tests share the
  state of the JVM. Two mutants that are loaded at the same time change the outcome of the tests of each other. This
  applies also to mutants of two different targets, since a test can call both.

Backlog task MC-0006 asks for one command for a full run. Its first note asked for one JVM for each target, so that a
stuck mutant in one namespace does not stop the others, and so that the file guard
([ADR 0007](0007-mutation-test-stop-when-a-test-changes-a-file.md)) checks each run on its own.

## Decision

The runner takes several target namespaces in one command, or none for all the namespaces under `--src-dir`. In the
first step, all targets run one after the other in one JVM. A second mode, one JVM for each target, comes as a separate
step, so that the two modes can be compared.

- **The command.** `clojure -M:test:mutate [TARGET-NS …] [options]`. With no target, the runner finds every namespace
  under each `--src-dir`, by default `src`, as it finds test namespaces under `--test-dir`. It sorts them by name. Named
  targets run in the order that the person gives.
- **The namespace skip.** `:mutate/skip "REASON"` in the attribute map of an `ns` form leaves out that namespace when
  the runner finds the targets. The run prints the namespace and the reason. A named target runs also when it has the
  skip, so that `-d` can still check one definition of it. This is the same metadata that a definition already takes.
- **One JVM.** The runner loads every target and the test namespaces once. Then it runs each target as one run does now:
  its own baseline, cache file, guard snapshot and report. After the last target, it prints one line for each target and
  the totals.
- **The exit code.** 2 when a target stops early, 1 when a mutant of any target survived or had no coverage, and 0 when
  no mutant did. In one JVM, a stop stops the whole run, since a stuck thread or a namespace that stays mutated changes
  every later target. The cache keeps the outcomes that finished, so the next run goes on from there.
- **The cache.** Each target keeps its cache file and its key as now. The key does not hold the targets that ran before
  it or the mode. So an outcome that a target got alone can be used again in a run after other targets, and the other
  way. A comparison of the two modes uses `--fresh`.
- **Options for one target only.** `-d` and `--apply` need exactly one named target. With more than one target, `-r` and
  `--html` name a folder, and the runner writes `<target>.edn` and `<target>.html` in it.
- **The second mode.** `--jvm-per-target` starts a child JVM for each target, one after the other, with the classpath of
  the parent and its JVM options. Each child writes its EDN report, and the parent prints the totals and gives the exit
  code. A child that stops because a mutant is stuck or a restore failed ends only that child: the parent goes on with
  the next target, and the exit code is 2. A child that stops because a test changed a file stops the whole run, since
  all children use the same working directory. The same command in the two modes, with `--fresh`, must give the same
  outcomes. A difference shows that a target changes the state of a later target.

## Options

### A script around the runner (rejected)

This is `bin/mutate-self` (MC-0052).

- Good, because the runner does not change.
- Bad, because each target starts a JVM, loads the test namespaces and runs a baseline.
- Bad, because each project writes its own script, with its own list of namespaces to leave out.
- Bad, because the run has no totals. Its exit code is 1 when any target fails, so it does not tell a survivor from a
  target that could not start or stopped early.

### All targets in one JVM, one after the other (chosen, first step)

- Good, because the JVM starts once, and the target and the test namespaces load once.
- Good, because it keeps the warm JVM of ADR 0001, and the loop of one run stays as it is.
- Good, because a later step can run one baseline for all the targets (MC-0054).
- Bad, because a stuck mutant or a failed restore stops the targets after it too. The next run goes on from the cache.
- Bad, because a test that leaves global state behind, or a `defonce` or `defmulti` of one target, can change the
  outcome of a later target. Inside one target, this risk already exists between definitions.

### One child JVM for each target, one after the other (chosen, second step)

- Good, because a stuck mutant or a leftover state of one target cannot change another target, and the run goes on after
  a stuck mutant.
- Good, because the outcomes of the two modes can be compared, to find a target that changes a later one.
- Good, because the parallel mode below needs it.
- Bad, because each target starts a JVM, loads the namespaces and runs a baseline, as the script does.
- Bad, because the parent must pass the options to each child, collect the reports, and handle a child that crashes or
  hangs.

### Child JVMs in parallel (deferred)

This is `--jobs N` (MC-0016), on top of the child JVMs.

- Good, because a machine with many cores runs the targets in less time.
- Bad, because the file guard checks the whole working directory. A file that a test of one child writes stops the run
  of another child.
- Bad, because the tests of two children can use the same port, database or temporary file.
- Bad, because the output of the children mixes, unless the parent keeps it and prints it per target.

### `--exclude NS` on the command line, not the namespace skip (rejected)

- Good, because the source does not change.
- Bad, because the reason is not next to the code, and each person and each script must give the same list.

## Consequences

- `clojure -M:test:mutate` with no target is a full run of the project.
- `bin/mutate-self` goes away. `CLAUDE.md` points to the new command.
- `run`, `cache`, `guard` and `git` get `:mutate/skip` in their `ns` forms, with the reason in plain words (MC-0024).
- The error "Give one target namespace" goes away. `-d` and `--apply` get the error instead when the run has more or
  less than one named target.
- A run over all targets still has one baseline for each target, until MC-0054.
- A cached outcome does not show whether its target ran alone or after other targets.

## Confirmation

- `clojure -M:test:mutate --fresh` with no target, in this repository, runs the 8 namespaces above, prints the 4
  namespaces with `:mutate/skip` and their reason, and gives the same outcomes as `bin/mutate-self --fresh`.
- On the same commit and machine, both with `--fresh`, the new command takes less time than `bin/mutate-self`. The
  record gives the commit and the two times.
- The pull request of MC-0006 is merged.

## Implementation

1. MC-0006: several targets and no target in one JVM, the namespace skip, and the folder for `-r` and `--html`.
2. MC-0053: `--jvm-per-target`, and a comparison of the two modes on this repository.
3. MC-0054: one baseline for all the targets of a run.
4. MC-0016: `--jobs N` on top of the child JVMs.

## Revisit when

- A run over several targets in one JVM gives another outcome for a mutant than `--jvm-per-target`, and the cause is
  state that one target leaves behind. Then make the child JVMs the default.
- A full run of this repository, or of a project that uses the runner, stops at a stuck mutant in one JVM, and the same
  run with `--jvm-per-target` gets through all the targets. Then make the child JVMs the default.
- The baselines take more than half of the time of a full run after MC-0054. Then look again at how a run selects and
  times the tests.

## More Information

- The tasks: [MC-0006](../../backlog/tasks/mc-0006%20-%20Run-several-namespaces-in-one-command.md),
  [MC-0053](../../backlog/tasks/mc-0053%20-%20Run-each-target-in-a-JVM-of-its-own.md),
  [MC-0054](../../backlog/tasks/mc-0054%20-%20Share-one-baseline-across-targets.md),
  [MC-0016](../../backlog/tasks/mc-0016%20-%20Run-mutants-in-parallel.md), and the worker JVM after a hang,
  [MC-0010](../../backlog/tasks/mc-0010%20-%20Run-a-mutant-s-tests-in-a-worker-JVM-that-can-be-stopped-after-a-hang.md).
- The script that this replaces:
  [`bin/mutate-self`](https://github.com/olecve/mutacio-clj/blob/8bbdc7cc196e72a9c35b4c3614f5bdbbb26a1a07/bin/mutate-self),
  from [#13](https://github.com/olecve/mutacio-clj/pull/13).
- The run of one target: `run-cli`, `mutate` and `mutate-source` in
  [`src/mutacio/main.clj`](../../src/mutacio/main.clj).
