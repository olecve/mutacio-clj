# mutacio-clj

[![Test](https://github.com/olecve/mutacio-clj/actions/workflows/test.yml/badge.svg?branch=main)](https://github.com/olecve/mutacio-clj/actions/workflows/test.yml)

Mutation testing for Clojure. It plants one small bug at a time in your code, such as `when` to `when-not` or `<` to
`<=`, runs the tests that call that code, and shows each bug that no test caught. Each one usually marks a line that no
test really checks.

```bash
clojure -M:test:mutate my.app.core -s main # or -s HEAD before a commit
clojure -M:test:mutate my.app.core -s main --iterate # after each change
```

Start with only the changed lines, then use `--iterate` as you close gaps. It keeps the caught outcomes of unchanged
definitions and runs only the touched definitions and the gaps.

## How it differs

- **One warm JVM.** It evaluates one changed definition over the loaded namespace, runs the tests, and evaluates the
  original back. No new JVM starts for each mutant, so a mutant costs milliseconds.
- **Only the tests that call the code.** A first run records which tests call each function. A mutant runs only those
  tests, and stops at the first failure, with a timeout from their own run.
- **Only the lines your branch changed.** `-s main` mutates the lines that changed since the branch left `main`. `-d`
  picks named definitions.
- **A report that says what to do.** The console and the HTML page lead with the test gaps: the line before and after
  the change, a likely reason no test caught it, and the tests that ran for it. `--apply` writes one mutant into the
  file so you can watch a new test fail, and `--restore` puts your code back.
- **Runs you can stop and resume.** It caches each outcome, so a stopped run goes on where it stopped, and `--iterate`
  reuses the bugs your tests already caught, so after an edit it runs only the rest.

It needs JDK 21 or later, `deps.edn` and `clojure.test`. It does not run ClojureScript.

## Use it

Add an alias to your `deps.edn`:

```clojure
:mutate {:extra-deps {io.github.olecve/mutacio-clj {:git/tag "v0.1.9" :git/sha "183a6d4"}}
         :main-opts ["-m" "mutacio.main"]}
```

Run it together with the alias that puts your tests on the classpath, here `:test`, and name the namespace to mutate. It
runs every namespace under `test/` whose name ends in `-test`, but only the tests that call each changed function:

```bash
# the lines your branch changed, with a page to read
clojure -M:test:mutate my.app.core -s main --html report.html

# one definition
clojure -M:test:mutate my.app.core/parse-line

# definitions of several namespaces, on changed lines
clojure -M:test:mutate my.a/f my.a/g my.b/h -s HEAD

# the whole namespace
clojure -M:test:mutate my.app.core

# record the baseline in two worker JVMs, then run mutants serially
clojure -M:test:mutate my.app.core --jobs 2

# every namespace under src/
clojure -M:test:mutate

# the same, each namespace in a JVM of its own
clojure -M:test:mutate --jvm-per-target
```

The first run runs every test once, to record which tests call each function. While the run goes, it prints a line for
each function with a mark for each planted bug and its counts, as [the guide](docs/mutation-testing.md#run-it) shows. A
second run on unchanged code reuses its outcomes. To run fewer test namespaces, name them with `-t`. For another layout,
give the folder and a regex:

```bash
clojure -M:test:mutate my.app.core -t my.app.core-test
clojure -M:test:mutate my.app.core --test-dir spec --test-regex '-spec$'
```

`--jobs N` records the baseline in up to N worker JVMs; mutants stay serial, and `-a` or an explicit `--timeout` keeps
the baseline serial. Tests must use private temporary folders and ports, finish background work, and prepare their own
state; see [the guide](docs/mutation-testing.md#when-a-worker-fails) for worker logs and failures.

A namespace whose `ns` form has `{:mutate/skip "REASON"}` is left out of a run that names no target, as
[the guide](docs/mutation-testing.md#run-the-whole-project) shows. The run exits 1 when a planted bug survived or no
test reached it, 2 when it cannot start or stops early, and 0 otherwise. Add `.mutate-cache/` and `.mutate-applied.edn`
to your `.gitignore`. To check the whole project each night in CI, copy the workflow in
[the guide](docs/mutation-testing.md#run-it-each-night).

## Close a gap

A survivor shows its place, such as `53:39  < -> <=  in parse-line`. The tests cannot tell it from your code, so close
it in one of three ways, by what the code is for:

- **The behavior matters:** write a test that fails with it.
- **The behavior does not matter:** make the code simpler, or remove it.
- **The two can never differ:** write the code so they cannot, or mark it with a skip marker when the code must stay.

That no test failed does not tell which one it is. For a test, write the planted bug into the file, watch the new test
fail, then put your code back:

```bash
clojure -M:test:mutate my.app.core --apply '53:39:<'
clojure -M:test                       # the new test fails
clojure -M:test:mutate --restore
```

Test the behavior the code is for, not the planted bug itself. [The guide](docs/mutation-testing.md#read-the-report)
explains how to read the report.

## Docs

- [The guide](docs/mutation-testing.md): why, how to run it, and how to read the report.
- [The reference](docs/reference.md): every option, outcome and file.
- [Decision records](docs/adr/README.md): why it works this way.

## Develop

```bash
clojure -M:test                       # the tests
clojure -M:cljfmt check src test      # formatting
clojure -M:clj-kondo --lint src test  # lint
clojure -M:test:mutate mutacio.report # mutation-test the runner's own report code
```

The runner started in [cljs-patrol](https://github.com/olecve/cljs-patrol). Its history came with it.

## License

Copyright © 2026 Oleg Tsvetkov

Distributed under the [Eclipse Public License 2.0](LICENSE).
