---
id: MC-0043
title: "Kill the runner's own surviving mutants"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/8
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner on its own code, in the namespaces that are safe to mutate, leaves 13 mutants that no test catches, and one
that makes a loop run forever, so the run stops there.

| Namespace  | Mutants | Killed | Survived | Other                                                    |
| ---------- | ------- | ------ | -------- | -------------------------------------------------------- |
| `parser`   | 25      | 22     | 3        |                                                          |
| `progress` | 15      | 15     | 0        |                                                          |
| `report`   | 86      | 80     | 6        |                                                          |
| `forms`    | 182     | 177    | 1        | 4 unviable: the swap tables need distinct keys           |
| `html`     | 177     | 173    | 3        | 1 more, `inc -> dec` in `string-open-after`, never stops |

The survivors:

- `parser`: `sym-name` `and -> or` (9:10); `position` `0 -> 1` (49:24) and `1 -> 0` (49:26).
- `report`: `print-report` `if -> if-not` (214:51), `filter -> remove` (223:26), `= -> not=` (223:35),
  `when -> when-not` (249:6 and 251:6); `exit-code` `0 -> 1` (259:32).
- `forms`: `read-branch` `and -> or` (43:10).
- `html`: `string-open-after` `0 -> 1` (115:12), `2 -> 3` (120:24), `inc -> dec` (122:30), and `inc -> dec` (121:20),
  whose loop never ends.

Each run was `clojure -M:test:mutate mutacio.NS --fresh`, with every test namespace, at commit 9f95734. The `html` run
skipped the looping mutant with a temporary marker to reach the rest.

### Fix

Add or tighten tests until each survivor is killed. Skip a mutant only when no test can kill it, with the reason. Make
`string-open-after` a loop that ends under any mutant, as `declared-name-loc` became in MC-0028. Do not change what the
runner does.

### Parts

One task for each namespace: MC-0044 (`parser`), MC-0045 (`report`), MC-0046 (`forms`) and MC-0047 (`html`).

### Not yet

`run`, `cache`, `guard`, `git` and the mutation loop in `main` are not safe to mutate with the runner itself (MC-0024).

<!-- SECTION:DESCRIPTION:END -->
