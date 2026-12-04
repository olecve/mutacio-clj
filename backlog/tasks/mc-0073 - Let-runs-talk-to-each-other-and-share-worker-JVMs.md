---
id: MC-0073
title: "Let runs talk to each other, and share worker JVMs"
status: Idea
labels: ["run"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Several runs go on at the same time on one machine: from Claude and Codex sessions, terminals and CI, and from worktrees
of the same project. [ADR 0014](../../docs/adr/0014-keep-mutation-runs-apart.md) keeps them apart with core locks
(MC-0068): each run takes what is free and does not know the other runs. So a run that started first keeps its workers
while a later run waits, no run can give cores back when another one needs them, and each run starts and loads its own
worker JVMs, though another run may have warm workers for the same project.

### Idea

Let the runs of one user on one machine talk to each other:

- **Find each other.** Each run writes a small file in the lock folder: its process id, a port, a token, its project,
  its classpath hash and how many workers it has. A run reads these files to find the others, and drops the file of a
  process that ended.
- **Share the load.** The runs agree on how many workers each one has, such as an even share of the cores, and change it
  as runs start and end. A run that ends, or will end soon, tells the others, so they can start workers on the cores it
  frees.
- **Share worker JVMs.** A worker that has loaded a project could serve another run of the same project: same classpath
  hash, same source hashes. This saves the start and the load of a JVM, but asks the most: a worker must be clean
  between runs, it must belong to one run at a time, and a worktree with other code must never get it. A long-lived pool
  of workers, as the Gradle daemon is, is one form of this.

### Questions

- Is it worth it over the core locks of MC-0068, which need no talk between runs? Measure first: how often runs overlap,
  and how much time workers that start and load take.
- Who decides the shares: each run by the same rule, or one run as the leader, or a small daemon?
- Trust: only runs of the same user, with a token, on the loopback address.
- What a shared worker must reset between runs (namespaces, spec instrumentation, threads that tests started), and how
  to tell that a worker is clean.

### Notes

An idea to look at after milestone m-0, when the worker JVMs and the core locks exist. If it holds up, it needs an ADR
of its own.

<!-- SECTION:DESCRIPTION:END -->
