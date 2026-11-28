# Architecture Decision Records

Each record states one decision, the options that were considered, and the condition to revisit it.

This repository has no record of its own yet. The first one is ADR 0001.

## Records from cljs-patrol

The runner started in [cljs-patrol](https://github.com/olecve/cljs-patrol), and these records were written there. The
links point to the last cljs-patrol commit before the move, so they show the records and the code as they were then.
[ADR 0016](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0016-extract-the-mutation-runner.md)
in cljs-patrol records the move.

| cljs-patrol ADR                                                                                                                                            | Title                                                        | Status in cljs-patrol                  | Date       |
| ---------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------ | -------------------------------------- | ---------- |
| [0005](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0005-mutation-testing-in-one-jvm.md)                   | Test The Tests By Mutation In One JVM                        | Accepted                               | 2026-11-21 |
| [0006](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0006-mutation-test-which-code-the-runner-changes.md)   | Choose Which Code The Mutation Runner Changes                | Accepted                               | 2026-11-21 |
| [0007](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0007-mutation-test-undo-apply-with-a-kept-copy.md)     | Undo An Applied Mutant With A Kept Copy, Not Git             | Accepted                               | 2026-11-21 |
| [0008](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0008-mutation-test-report-in-plain-words.md)           | Show The Mutation Report In Plain Words On A Page Of Its Own | Accepted                               | 2026-11-21 |
| [0009](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0009-mutation-test-replace-a-body-with-nil.md)         | Replace A Function Body With Nil As A Mutant                 | Accepted                               | 2026-11-21 |
| [0010](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0010-mutation-test-cache-and-resume.md)                | Keep The Results Of A Mutation Run To Resume And Iterate     | Accepted                               | 2026-11-21 |
| [0011](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0011-mutation-test-stop-when-a-test-changes-a-file.md) | Stop A Mutation Run When A Test Changes A File               | Accepted, partially superseded by 0012 | 2026-11-23 |
| [0012](https://github.com/olecve/cljs-patrol/blob/c72792bf19b8b49c4ca1eb18bf2e69ce6f62a1d0/docs/adr/0012-mutation-test-guard-skips-what-git-ignores.md)    | Skip What Git Ignores In The Mutation Test File Guard        | Accepted                               | 2026-11-23 |

## Format

Each record has these sections, in this order. The sections in parentheses are optional.

1. **Status.** One line: the status and its date, such as `Proposed, 2026-11-13`. A later status keeps the first date in
   parentheses, such as `Rejected, 2026-11-12 (proposed 2026-11-12)`.
2. **(Outcome).** A dated addendum after a measurement or a change of status. The sections after it keep the proposal as
   it was. At acceptance, they can be aligned with the code, and the Outcome says so.
3. **Context.** The problem, and the facts that a reader can check.
4. **Decision.** One or two sentences that state the decision first. Then the parts of the decision.
5. **Options.** One `###` heading for each option, with its label in parentheses: chosen, rejected or deferred. An
   option with a real trade-off gets one flat list in the MADR style, with items such as `Good, because …` and
   `Bad, because …`. An option that is not possible, or that loses for one clear reason, gets one line: "Rejected
   because …".
6. **Consequences.** What changes, good and bad.
7. **Confirmation.** What must be true before the status changes to `Accepted`.
8. **(Implementation).** The steps, one pull request each.
9. **Revisit when.** The conditions that make the decision worth a new look. Each one is a fact that a reader can check.
10. **More Information.** Links to pull requests, commits, code and sources. A link to a page outside the repository is
    pinned to a tag or a commit. A link to a file in the repository is a relative link.

A record names no author. It is written in Simplified Technical English. A new record that replaces an old one says so
in its Context, and the old record gets the status `Superseded by ADR NNNN`. When it replaces only a part, the old
record keeps its status and adds `; partially superseded by ADR NNNN`.
