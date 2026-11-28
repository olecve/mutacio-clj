# ADR 0009: Keep Test Fixtures In Small Test Projects

## Status

Accepted, 2026-11-28 (proposed 2026-11-28)

## Context

Most tests of the runner load a target namespace and its tests, plant mutants in the target, and run the tests. Until
now, each test built these namespaces from strings in the test file, such as `fixtures/target-source` and the code that
a test gave to `fixtures/with-target`:

```clojure
(fixtures/with-target (str fixtures/target-tests
                           "(def release (atom false))\n"
                           "(deftest spins (while (not @release)) (is true))\n")
  …)
```

These facts follow:

- **No tools.** Code in a string gets no syntax highlighting, no clj-kondo and no cljfmt. An error in it shows only when
  the test runs.
- **Easy to break.** Escaped quotes and `\n` make a change error prone. Many tests build a namespace from a shared base
  with `str`, so a reader must join the parts to see the code.
- **No project shape.** The runner works on files: it finds test namespaces under `--test-dir`, keeps a cache for each
  target, guards the files of the working directory, and reads the lines that `-s` changed from git. A string fixture
  has no path, so a test of these parts must write its own files.

Backlog task MC-0041 asked to move the fixtures into files. The question came up in the review of the tests of MC-0027.

## Decision

A test that loads and runs a namespace takes it from a small project under `test-projects/<scenario>/`. A short snippet
that a test reads as input stays inline.

- **The layout.** Each scenario is a folder with `src/` and `test/`. The namespace names match the paths, as `require`
  finds them: `src/mutacio/fixtures/target.clj` holds `mutacio.fixtures.target`, and
  `test/mutacio/fixtures/target_test.clj` holds `mutacio.fixtures.target-test`. Each project holds all of its code. It
  does not build a namespace from a shared base.
- **How a test loads one.** `fixtures/with-project` reads the target and the tests of a project, loads them with
  `run/load-text`, calls the test function, and removes both namespaces. `fixtures/target-of`, `fixtures/tests-of` and
  `fixtures/project-file` read one file. The runner still makes its mutants from the text, as before.
- **Placeholders.** A test that writes into a temporary folder needs the path in the tests. The test file holds a string
  literal such as `"{{root}}"`, so the file stays valid Clojure. `fixtures/project-file` puts the printed path in its
  place.
- **What stays inline.** The snippets that `forms_test`, `apply_test` and `cache_test` read as input for operators and
  skip markers, the report input of `html_test`, plain file contents in `guard_test` and `git_test`, a form that a test
  loads while it runs, such as `"(deftest broken (is (= 1 2)))"`, and a small edit of a project's text with
  `str/replace`. Their rows and columns are next to the assertions that check them.
- **Exact text.** A target file keeps the text of its old string, one form for each line, since tests check mutant ids
  such as `2:16`. cljfmt accepts this layout.
- **Formatting and lint.** cljfmt and clj-kondo check `test-projects` as they check `src` and `test`, in CI and in
  `CLAUDE.md`. Many projects declare the same namespaces, so one clj-kondo run mixes their vars and imports up: 26 false
  warnings. `.clj-kondo/config.edn` turns off `:unresolved-var` (in its `:exclude`, since it does not follow
  `:config-in-ns`) and `:unused-import` for the `mutacio.fixtures.*` namespaces only.

## Options

### Strings in the test files (rejected)

- Good, because the code of a fixture is next to the test that uses it.
- Bad, because the code gets no highlighting, no lint and no formatting.
- Bad, because escaped quotes, `\n` and `str` of shared parts make a change error prone and the code hard to read.
- Bad, because a fixture has no path, so a test of the file-based parts must write its own files.

### Plain fixture files in one folder (rejected)

- Good, because the code gets highlighting, lint and formatting.
- Bad, because the files have no project shape. A file name does not match its namespace, so the file-based parts of the
  runner, such as `--test-dir`, cannot run on them as they are.

### Small test projects (chosen)

- Good, because the code gets highlighting, lint and formatting, the same as our own code.
- Good, because each project reads as a whole: its target and its tests, with no `str` of shared parts.
- Good, because the namespace names match the paths, so a later test can point the runner at a copy of a project, as a
  person points it at their own project.
- Bad, because the code of a fixture is in another file than the test that uses it.
- Bad, because the projects repeat the few lines of a shared base, such as the `ns` form and the `labels` test.
- Bad, because clj-kondo needs the override above, and it does not report an unresolved var or an unused import in a
  test project.

### Lint each test project in a run of its own (rejected)

This was the first way to lint the projects, before the override.

- Good, because clj-kondo keeps every linter on in the test projects.
- Bad, because a `clojure -M:clj-kondo` call for each project took 2 min 15 s for the 37 projects.
- Bad, because the fast form, one JVM that calls `clj-kondo.core/run!` for each project, is a script and an alias of its
  own to keep.

### Real CLI runs in a subprocess (deferred)

- Good, because a run of `clojure -M:mutate` inside a copy of a project tests the whole path: the command line, test
  namespace discovery, the exit code and the files that the run writes.
- Bad, because each run starts a JVM, so a test takes seconds. The suite would get slow with more than a few.

The test projects make this possible later, for a few runs.

## Consequences

- A new test that loads and runs a namespace adds a project under `test-projects/`, or uses one that fits.
- The test projects follow the same formatting and lint as `src` and `test`.
- A typo in a var name of a test project shows when its test runs, not in clj-kondo.
- A test file of a project can hold placeholders. The test must fill them before it loads the file.

## Confirmation

- The suite passes with the same count as before the move: 259 tests, 776 assertions.
- A run of the suite leaves `test-projects/` unchanged, with no `.mutate-cache/` in it.
- `clojure -M:cljfmt check src test test-projects` and `clojure -M:clj-kondo --lint src test test-projects` pass, in CI
  too.
- The pull request that moves the fixtures is merged: [#4](https://github.com/olecve/mutacio-clj/pull/4).

## Revisit when

- clj-kondo can lint folders that declare the same namespace without mixing them. Then remove the override for
  `mutacio.fixtures.*`.
- A bug shows in the command line, discovery or the exit code that the in-process tests did not catch. Then add a few
  real CLI runs in a subprocess.
- More than half of the new tests in a year use inline snippets, not projects. Then the line between a project and a
  snippet is in the wrong place.

## More Information

- The task: [MC-0041](../../backlog/tasks/mc-0041%20-%20Keep-test-fixtures-in-small-test-projects-not-strings.md).
- The helpers: [`test/mutacio/fixtures.clj`](../../test/mutacio/fixtures.clj). The projects:
  [`test-projects/`](../../test-projects).
- The lint override: [`.clj-kondo/config.edn`](../../.clj-kondo/config.edn).
- clj-kondo.
  [`:config-in-ns` and `:ns-groups`](https://github.com/clj-kondo/clj-kondo/blob/v2026.08.04/doc/config.md#namespace-groups),
  at v2026.08.04.
