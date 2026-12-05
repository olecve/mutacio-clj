---
id: MC-0024
title: "Run the full mutation check every night on main"
status: Next
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-12-05"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The full run of the runner on its own code happens only when someone starts it by hand. It takes about 31 min on a
laptop (1859 s, 2026-12-03), so it does not run on each pull request. A survivor, a timeout or a slower run that a
change brings shows only at the next full run by hand.

The runner already checks its own code: `clojure -M:test:mutate --fresh` runs every namespace under `src/`, and `run`,
`cache`, `guard` and `git` stay out with `:mutate/skip`.

### Fix

- A GitHub Actions workflow with a schedule, at an odd minute such as 03:17 UTC, and a manual start. It runs only on
  `main`.
- Skip the run when `main` has not changed since the last successful nightly run.
- Run `clojure -M:test:mutate --fresh` with `-r` and `--html` into a folder.
- Write the job summary: for each target, the mutants, killed, survived, timed out, the score and the run time, and the
  survivors with their place.
- Keep the EDN and HTML reports as artifacts for 30 days.
- Fail the job on a survivor or a run that stops early, so GitHub sends a mail.
- The README or `CLAUDE.md` says where to find the nightly results.

### Notes

- GitHub-hosted runners are free for public repositories, and a job may run up to 6 hours. Check the current limits in
  GitHub's docs when this is done.
- GitHub turns off a scheduled workflow after 60 days with no activity in the repository; it can be turned on again by
  hand.
- Runner speed varies, so the run time shows a trend over several nights, not a single comparison.
- A mutant in `run`, `cache`, `guard` or `git` can break the runner that tests it. They stay out until worker JVMs
  (milestone m-0) run the copy under test apart from the runner.

<!-- SECTION:DESCRIPTION:END -->
