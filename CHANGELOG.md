# Changelog

The changes a user can see in each release, newest first. A release is a git tag; pin it with its commit in `deps.edn`,
as the README shows. Each entry links the pull request that made the change.

## v0.3.1 (2026-12-28)

- Stop the run with `:file-check-failed` and exit 2 when the file check throws after a mutant, also after a stuck test.
  The cache drops that mutant's outcome, no later mutant or target runs, and the reports are still written.
  [#81](https://github.com/olecve/mutacio-clj/pull/81)
- Keep the stop reason and message of a JVM that stopped for changed files after a handoff, and add what the command's
  own file check found. [#82](https://github.com/olecve/mutacio-clj/pull/82)
- Read a failed file check's error for at most 2 seconds, so a stuck error message cannot hang the run.
  [#83](https://github.com/olecve/mutacio-clj/pull/83)
- Stop safely with `:file-check-failed` when the command's own file check throws after a handoff to a new JVM.
  [#84](https://github.com/olecve/mutacio-clj/pull/84)
- Say when the cache could not drop a stopped mutant's outcome, and name the cache file to delete, instead of promising
  that the next run runs it again. [#85](https://github.com/olecve/mutacio-clj/pull/85)

## v0.3.0 (2026-12-23)

- Check a definition's tests in more stages, with budgets of 1, 10, 60 and 180 seconds. Most mutants now run only the
  first stages. `:plan-stages` in the EDN report numbers each check in `:stage`.
  [#72](https://github.com/olecve/mutacio-clj/pull/72)
- Stop with the exception class when restoring a definition fails with an exception that has no message.
  [#73](https://github.com/olecve/mutacio-clj/pull/73)
- Leave a mutant unreached, not cached as a survivor, when its restore fails before its later stages ran. The next run
  runs it again. [#74](https://github.com/olecve/mutacio-clj/pull/74)
- Keep the time of mutants that a stuck check or a failed restore left with no outcome, as `:unfinished-ms` in the EDN
  report. [#75](https://github.com/olecve/mutacio-clj/pull/75)
- Look for changed files when a later stage check gets stuck after a mutant ran, and stop with `:files-changed` when a
  file changed. [#76](https://github.com/olecve/mutacio-clj/pull/76)
- Refuse a lock folder from `mutacio.lock-dir` or `MUTACIO_LOCK_DIR` that is not an absolute path, before writing a lock
  file. [#71](https://github.com/olecve/mutacio-clj/pull/71)

## v0.2.1 (2026-12-18)

- Add `--trust-coverage`: report a mutant that no test covers as no coverage without running every test.
  [#67](https://github.com/olecve/mutacio-clj/pull/67)
- Trace where a run spends its time across all its JVMs, as `:trace` in the EDN report.
  [#66](https://github.com/olecve/mutacio-clj/pull/66)
- Show one summary when a run goes on in a new JVM after a stuck mutant.
  [#65](https://github.com/olecve/mutacio-clj/pull/65)
- Say, when the file guard stops a run, that an editor or another program may have changed the files.
  [#64](https://github.com/olecve/mutacio-clj/pull/64)

## v0.2.0 (2026-12-17)

- Add `--jobs N`: record the baseline in N parallel worker JVMs. [#63](https://github.com/olecve/mutacio-clj/pull/63)

## v0.1.9 (2026-12-17)

- Run the baseline in a worker JVM, and stop a stuck baseline worker.
  [#57](https://github.com/olecve/mutacio-clj/pull/57), [#58](https://github.com/olecve/mutacio-clj/pull/58),
  [#60](https://github.com/olecve/mutacio-clj/pull/60)
- Add `--baseline-timeout` to set the baseline limit apart from the mutant limits.
  [#59](https://github.com/olecve/mutacio-clj/pull/59)
- Keep one run in a project folder at a time, with a lock outside the project.
  [#56](https://github.com/olecve/mutacio-clj/pull/56)
- Save the report after each target, so a stopped run keeps the targets it finished.
  [#61](https://github.com/olecve/mutacio-clj/pull/61)

## v0.1.8 (2026-12-11)

- Time each stage of the baseline in the EDN report. [#52](https://github.com/olecve/mutacio-clj/pull/52)
- Name the captured function copies when recording fails, and give the right fix for code that compares functions.
  [#53](https://github.com/olecve/mutacio-clj/pull/53)

## v0.1.7 (2026-12-11)

- Run again only the baseline tests that a change can affect, and close three edge cases of the reused baseline.
  [#47](https://github.com/olecve/mutacio-clj/pull/47), [#50](https://github.com/olecve/mutacio-clj/pull/50)
- Limit the first stage of a plan to one second, and split it inside a namespace without once fixtures.
  [#42](https://github.com/olecve/mutacio-clj/pull/42), [#44](https://github.com/olecve/mutacio-clj/pull/44)
- Count every JVM of a target in its time. [#49](https://github.com/olecve/mutacio-clj/pull/49)
- Keep the parent's runner properties out of a child JVM. [#48](https://github.com/olecve/mutacio-clj/pull/48)

## v0.1.6 (2026-12-08)

- Check the tests of a definition in stages, and run the fast tests of a mutant first.
  [#34](https://github.com/olecve/mutacio-clj/pull/34), [#41](https://github.com/olecve/mutacio-clj/pull/41)
- Keep the run going in a new JVM after a stuck mutant. [#36](https://github.com/olecve/mutacio-clj/pull/36)
- Write one EDN report for a run of several targets. [#32](https://github.com/olecve/mutacio-clj/pull/32)
- Accept a qualified function name as the target. [#33](https://github.com/olecve/mutacio-clj/pull/33)
- Record the time of each mutant, the baseline, each plan check and preparing each target.
  [#35](https://github.com/olecve/mutacio-clj/pull/35), [#38](https://github.com/olecve/mutacio-clj/pull/38)
- Accept `-h` and `--help`. [#31](https://github.com/olecve/mutacio-clj/pull/31)
- Document the loop with `-s` and `--iterate`. [#30](https://github.com/olecve/mutacio-clj/pull/30)

## v0.1.5 (2026-12-04)

- Keep the output of the tests out of the console; `--show-test-output` prints it.
  [#29](https://github.com/olecve/mutacio-clj/pull/29)
- Run one baseline for all targets. [#24](https://github.com/olecve/mutacio-clj/pull/24)
- Fit the default timeout to slow tests, and run a timed-out mutant again.
  [#26](https://github.com/olecve/mutacio-clj/pull/26)
- Finish a run whose last mutant gets stuck, and count the loop as caught.
  [#28](https://github.com/olecve/mutacio-clj/pull/28)
- Say why the recording baseline failed, and try it once more. [#27](https://github.com/olecve/mutacio-clj/pull/27)
- Compare with the last run only when it ran the same tests. [#25](https://github.com/olecve/mutacio-clj/pull/25)

## v0.1.4 (2026-12-03)

- Run several target namespaces in one command, and each in a JVM of its own with `--jvm-per-target`.
  [#14](https://github.com/olecve/mutacio-clj/pull/14), [#15](https://github.com/olecve/mutacio-clj/pull/15)
- Require JDK 21, and write the output of child JVMs in UTF-8. [#17](https://github.com/olecve/mutacio-clj/pull/17)
- Show the mutants that only the tests of other namespaces kill. [#12](https://github.com/olecve/mutacio-clj/pull/12)
- Show all three ways to close a gap. [#19](https://github.com/olecve/mutacio-clj/pull/19)
- Keep a file's permissions on `--apply` and `--restore`. [#10](https://github.com/olecve/mutacio-clj/pull/10)
- Keep the order of the test namespaces in the cache key. [#9](https://github.com/olecve/mutacio-clj/pull/9)
- Read a form's children as the reader does, skipping `#_` forms. [#7](https://github.com/olecve/mutacio-clj/pull/7)

## v0.1.3 (2026-11-28)

- Show the baseline and a line for each definition while a run goes. [#5](https://github.com/olecve/mutacio-clj/pull/5)
- Stop when a timed-out mutant leaves another thread running. [#2](https://github.com/olecve/mutacio-clj/pull/2)
- Keep spec instrumentation when a mutant is loaded and the original put back.
  [#6](https://github.com/olecve/mutacio-clj/pull/6)

## v0.1.2 (2026-11-28)

- Run every test namespace under `test/` when no `-t` is given, skipping hidden paths and link loops.
- Stop on a test folder that cannot be read or entered.

## v0.1.1 (2026-11-28)

- Fix the pinned cljs-patrol links in the guide and the reference.

## v0.1.0 (2026-11-28)

- First release. The runner plants one small bug at a time in a target namespace, runs the `clojure.test` tests that
  call the changed function in one warm JVM, and reports each bug that no test caught. It has an EDN report, an HTML
  page, a cache, `--since`, `--apply` and `--restore`.
