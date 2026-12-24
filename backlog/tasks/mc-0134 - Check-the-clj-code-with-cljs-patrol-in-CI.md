---
id: MC-0134
title: "Check the clj code with cljs-patrol in CI"
status: Done
labels: ["ci", "lint"]
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-24"
references:
  [
    "https://github.com/olecve/cljs-patrol/blob/v0.0.82/docs/rules.md#experimental-reading-clj-files",
    "https://github.com/olecve/mutacio-clj/pull/78",
  ]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Goal

Run cljs-patrol in CI on `src` and `test`. It reads `.clj` files with `:experimental-clj true`, and then five rule
groups apply: `idioms`, `tests`, `docstrings`, `layout` and `comments`.

### Plan

1. Pin the version in `.cljs-patrol-version` at the repository root (`0.0.82` now), so CI and local runs use one
   version.
2. Run the five groups once with no config, and count the findings per rule:
   `cljs-patrol --only idioms,tests,docstrings,layout,comments src test` (`--output edn` for a count).
3. Add `.cljs-patrol/config.edn` with `:experimental-clj true`. Turn each group off with `:group/* :off`, and turn on
   the rules with few or no findings at `:error`.
4. Add steps to `.github/workflows/test.yml`: read the version, cache the Linux binary from the release under `.cache/`,
   download it on a cache miss, and run it with `--only` set to the groups in use. It needs no JDK. Add `.cache/` to
   `.gitignore`.
5. Push the config and the CI step first, so the PR shows the gate fail. Then fix the findings, or write a baseline with
   `--baseline-write` and run the gate with `--baseline`, so it fails only on new findings.

Leave `test-projects` out at first: it holds fixture code. Report false positives to the cljs-patrol project.

### Acceptance checks

- [x] CI runs cljs-patrol on `src` and `test` with the pinned version, and fails on a new finding of an enabled rule.
- [ ] The PR shows the gate fail before the fixes. Not done: each group's fixes went in with the step that turned it on.
      A file with a finding made the cljs-patrol step exit 1 locally instead.
- [x] CLAUDE.md lists the local command with the other checks.

### Origin

Oleg asked for it, 2026-12-23. The cljs-patrol session sent the setup steps.

<!-- SECTION:DESCRIPTION:END -->
