---
id: MC-0048
title: "Add removal and string operators"
status: Next
labels: ["operators"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner swaps core functions, changes integers and booleans, and replaces a body with `nil`. It makes no mutant for a
string literal, a dropped element of a collection literal, a dropped `cond`, `case` or `condp` branch, or a dropped step
of a threading form. With weak tests, faults of these kinds survive while the score looks high.

### Example

An invented namespace with weak tests:

```clojure
(defn file-ext [info]
  (case (second (str/split info #"\s+"))
    "clj" ".clj"
    "cljc" ".cljc"
    ".cljs"))

(defn examples [blocks]
  (->> blocks
       (filter :code)
       (map #(select-keys % [:code :label :ext]))))

(defn options [section]
  (merge {:clj? false :jobs 1} (:config section)))
```

v0.1.3 makes 7 mutants and 1 survives. These 7 hand-made faults all survive the same tests:

| Fault                                        | Operator that plants it   |
| -------------------------------------------- | ------------------------- |
| `"cljc"` becomes `"cljx"` in the `case`      | `string`, `drop-branch`   |
| the default `".cljs"` becomes `".clj"`       | `string`, `drop-branch`   |
| `:label` becomes `:labels` in `select-keys`  | `drop` finds the same gap |
| `:ext` dropped from the `select-keys` vector | `drop`                    |
| `(filter :code)` dropped from the `->>`      | `drop-step`               |
| `:clj? false` dropped from the defaults map  | `drop`                    |
| the `"cljc"` clause dropped from the `case`  | `drop-branch`             |

With the four operators below, the namespace gets 22 mutants, all 7 faults are planted, and each survivor is a real gap.

### Fix

On by default, in function code only, as for numbers:

- `string`: a string literal becomes `""`, and `""` becomes a non-empty string. Skip docstrings, metadata, attribute
  maps, `ns` forms, and the message arguments of logging, `println`, `ex-info` and `assert` (MC-0003).
- `drop`: one element of a vector or set literal, or one entry of a map literal, is removed. Never in parameter vectors,
  binding vectors (`let`, `loop`, `binding`, `for`, `doseq`), destructuring maps, condition maps, quoted data or
  metadata. Skip a literal of more than about 8 elements, and count it in the report.
- `drop-branch`: one clause of a `cond`, `case` or `condp`, or one pair of a `cond->`, is removed, the default included.
- `drop-step`: one step of a threading form (`->`, `->>`, `some->`, `some->>`, `cond->`) is removed, never the head.
- `body -> true` beside `body -> nil` for a function whose name ends in `?`, since `nil` already acts as false.

Opt-in at first, behind a flag, until MC-0004 shows they find gaps: keyword changes (mostly the same gaps as `drop`),
replacing a collection call with its collection (`(filter p xs)` becomes `xs`, mostly the same as `drop-step`), other
typed constant bodies (`0`, `""`, `[]`, `{}`; in Clojure `nil` already acts as the empty value), and regex mutants
(removing one alternative, a quantifier or a class; never `^` or `$` under `re-matches`, which already anchors).

### Design

- Mutant ids need fixed operator names, as `body` has: `string`, `drop`, `drop-branch`, `drop-step`. A string with a
  space cannot be named in `--apply` or a skip marker today, and a removal has no token text.
- The report and `--apply` need a removal: show the removed text, such as `:ext -> (removed)`, and write an empty
  replacement over the span, as body mutants do.
- Each mutant stays inside one definition, so the reload of one form and the test selection keep working.
- Write an ADR: it changes the id format and adds operator kinds, as ADR 0005 did for `body`. Measure the new operators
  on a real project first.

### Notes

Other tools, for the design: Stryker (string literal, array and object literal, block removal, `filter()` removal, regex
through weapon-regex), cargo-mutants (match-arm deletion, typed return values), PIT and Arcmutate (empty returns, filter
removal), cljest (strings, `do` form removal, and its skip list for logging and docstrings). Heretic has none of these
kinds. Google measured statement block removal as about as useful as relational swaps (arXiv 2102.11378). Ship with
MC-0004 (counts per operator) and MC-0003 (arid code), not after them. Part of MC-0015.

<!-- SECTION:DESCRIPTION:END -->
