---
id: MC-0086
title: "Mutation-check the changed lines of each pull request in CI"
status: Next
labels: ["ci"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
dependencies: ["MC-0024"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The definition of done asks that the runner kills every mutant of new code. Today the mutation check of a pull request
runs on the laptop, by the agent that writes the change and again after its cleanup. It takes minutes to hours for a
change in `main`, it loads a machine that other sessions share, and the sandbox of an agent cannot lower its priority.
The nightly run (MC-0024) checks all of `src/`, but only after the merge.

### Fix

- A job that runs on each pull request that changes `src/`, and on each push to it:
  `clojure -M:test:mutate -s origin/main -r pr/run.edn --html pr/pages`. It mutates only the lines the pull request
  changed, in every namespace under `src/`. The checkout fetches enough history for the merge base.
- The job summary lists the targets with mutants, the survivors with their ids, and each mutant that only a test of
  another namespace kills, which the definition of done also asks to close. Reuse the script of the nightly run.
- The reports are an artifact for 14 days.
- The job fails on a survivor, a mutant with no coverage, or an early stop. A skip marker with a reason still lets a
  mutant pass, as now.
- A pull request that changes no file under `src/` skips the job.
- `CLAUDE.md` changes the step "Mutation testing new code": the agent runs no mutation check by default. CI runs it. Run
  it on the laptop only to close a survivor that CI found, with `-d` and `--iterate`.

### Notes

- The baseline runs every test once, about 2 minutes on a runner, and a mutant of `main` runs its end-to-end tests. Set
  a time limit for the job, such as 60 minutes, and cancel an older run of the same pull request.
- Change the memories and the briefs of the agents after the merge, so they stop running the check by default.

<!-- SECTION:DESCRIPTION:END -->
