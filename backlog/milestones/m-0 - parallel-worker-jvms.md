---
id: m-0
title: "Parallel worker JVMs"
---

## Description

Record the baseline in parallel workers first, then run mutants in those workers.
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md) sets the baseline decision. ADRs 0011 to
0014 cover the later mutant workers, transport, supervision and shared locks.

Use one option, `--jobs N`, from the start. In the first release, it runs baseline jobs in workers and mutants serially
in main. Stop baseline workers after merge. Later, keep them for mutants under the same option. No `--jobs` stays
serial. `-a` and explicit `--timeout` keep the baseline serial, also with `--jobs`. Add `auto` later, using only free
core locks. Keep the feature opt-in until measurements show the same results and a useful gain.

### Task order

Each part below can ship without waiting for later parts of the same task. Front-matter dependencies name tasks. The
part gates below define the delivery sequence within those tasks.

1. **Done foundations:** MC-0060 plain plans, coverage and results, then MC-0054 one baseline across targets. Keep both
   tasks Done. Exact baseline reuse from ADR 0018 also exists.
2. **Recording boundary:** [MC-0104](../tasks/mc-0104%20-%20Record-the-baseline-in-jobs-and-merge-the-records.md).
   Explicit jobs, fixture-aware namespace/single-test units, packing, timing hints and pure merge, without a new JVM.
   The folder-exclusion part of MC-0068 can ship independently now.
3. **Baseline transport:** MC-0061 baseline loops in sequential in-JVM tests, then MC-0062 one real worker over a
   socket. Require MC-0068 folder exclusion and child liveness before real workers run.
4. **Baseline safety:** the baseline part of MC-0063 bounds setup and stops on any failed or missing job. MC-0068 adds
   core budgeting and shared machine access for main and baseline workers. Main holds its serial share throughout the
   run, including worker shutdown and exact reuse. Each worker adds a share. Its exclusive mutant-retry part comes
   later.
5. **First parallel release:** [MC-0105](../tasks/mc-0105%20-%20Record-the-baseline-in-parallel-worker-JVMs.md). Load
   the complete inventory in each worker, record disjoint jobs, merge in main, check the guard and store one record.
   Stop workers and run mutants serially. Exact reuse starts no baseline worker. Baseline keys separate serial and jobs
   modes, without N. Outcome keys stay unchanged. Default accepted work must stay below the serial baseline limit.
6. **First baseline measurements, then the spike:** the first part of MC-0064 compares serial and jobs 1/2/4, edited
   inputs, fresh runs and unchanged reuse. Compare namespace-only versus hybrid units, hints versus counts,
   fixture-inclusive work, startup, memory and command wall time. Use 5 runs per mode on the same machine and commit.
   Compare medians. Count a gain only when it exceeds the larger of the two ranges (slowest minus fastest run) of the
   two modes. Keep all five times. Run
   [MC-0106](../tasks/mc-0106%20-%20Spike-keep-fresh-worker-JVMs-warm-under-a-supervisor.md) immediately after MC-0105
   ships and these first measurements exist, before mutant work. Do not wait for loading to dominate. The spike measures
   main and worker start and loading separately. Warm workers can save worker costs on a baseline miss. A warm main JVM
   with a thin client can also save main's short-command cost. The spike's measurements decide whether to build either
   form. Leased JVMs are discarded after use and replaced in the background, never reloaded.
7. **Mutant transport and safety:** finish mutant messages in MC-0061/0062 and mutant supervision in MC-0063. Finish
   MC-0068 exclusive machine access and MC-0077 isolated timeout confirmation. MC-0077 is not required for baseline-only
   delivery.
8. **Parallel mutants:** MC-0016, after MC-0105, MC-0063 and MC-0077. Retain baseline workers, use costs that include
   staged checks, and keep source-ordered complete reports. MC-0077 ships with N mutant execution.
9. **Final measurements:** finish MC-0064's mutant and end-to-end comparisons before deciding the command default.
   Report baseline and mutant gains separately. Accept or revise each Proposed ADR from its own evidence.

### Changes 2026-12-11

Changed the milestone from parallel mutants alone to baseline first, then mutants. MC-0010 is Done as absorbed by ADR
0016 and MC-0084. Its remaining worker-isolation cases moved to MC-0063. MC-0073 is deferred outside this milestone.
MC-0097 partial reruns also stay outside it. MC-0106 replaces the reload idea of MC-0080 with fresh warm workers. The
original milestone description was: "Run mutants in parallel in worker JVMs that the main JVM feeds, as ADR 0011
decides."
