---
id: MC-0050
title: "Kill the mutants of report with its own tests"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/11
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`report_test` alone lets 4 mutants of `mutacio.report` survive. The whole suite kills them, through the end-to-end tests
in `main_test` and `html_test`, so MC-0045 reported 86 of 86. A failure in these functions then shows up far from its
cause, and a run with `-t mutacio.report-test` reports 95%.

### Failure scenario

```bash
clojure -M:test:mutate mutacio.report -t mutacio.report-test --fresh
```

```
86 mutants: 82 killed, 4 survived, 0 no coverage, 0 unviable, 0 timed out.
  10:3   body -> nil       in apply-command
  116:3  body -> nil       in format-percent
  237:6  when -> when-not  in print-report
  237:12 seq -> empty?     in print-report
```

### Evidence

- `apply-command` is checked only through the "apply it" line that `main_test` reads.
- `format-percent` is checked only through the `n/a` scores in `html_test`.
- The "Ignored, with a skip marker" section is checked only at `main_test.clj:165`.

### Fix

Add tests to `report_test.clj`:

- `apply-command` makes the `--apply` command of a survivor.
- `format-percent` gives `n/a` for no ratio and a whole percent for a ratio.
- `print-report` prints the ignored section only when a mutant is ignored.

Then a run with `-t mutacio.report-test` kills all 86, with 1 skipped as before.

Also add to the "Mutation testing new code" section of `CLAUDE.md`: when the work kills a namespace's own mutants, run
the runner twice, once against every test namespace and once with `-t` set to the namespace's own test file. A mutant
that only the end-to-end tests kill gets a test of its own, or a reason.

### Notes

Found by a run of the user's on 2026-11-28, after PR #8. The check for PR #8 ran against all 12 test namespaces, and the
report does not say which test killed a mutant. The same gap may be in `parser`, `forms` and `html`: check them with
their own test files as part of this task.

### Result

With `-t` set to each namespace's own test file:

| Namespace | Before                              | After                  | New tests in                              |
| --------- | ----------------------------------- | ---------------------- | ----------------------------------------- |
| `report`  | 82 of 86 killed, 4 survived         | 86 of 86               | `report_test.clj`                         |
| `parser`  | 10 of 25, 1 survived, 14 not called | 25 of 25               | `parser_test.clj`                         |
| `forms`   | 177 of 182, 1 survived, 4 unviable  | 178 of 182, 4 unviable | `forms_test.clj`: `false` swaps to `true` |
| `html`    | 176 of 176                          | 176 of 176             | none needed                               |

The 4 unviable mutants of `forms` do not compile. Two make a repeated map key in `swaps`, such as
`{true false, false true}` to `{false false, false true}`. Two make a repeated `case` constant in `number-replacement`,
such as `0 1, 1 0` to `1 1, 1 0`.

<!-- SECTION:DESCRIPTION:END -->
