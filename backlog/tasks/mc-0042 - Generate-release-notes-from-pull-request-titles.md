---
id: MC-0042
title: "Generate release notes from pull request titles"
status: Next
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A release is a git tag, and nothing says what changed in it. There is no `CHANGELOG.md` and no GitHub Release. A user
who bumps the tag in their `deps.edn` must read the commits to see what is new.

### Why

v0.1.3 is the first release with a change that users see: the progress lines of MC-0039 and the stop for a stuck worker
thread of MC-0027. The notes should cost no extra work at each release.

### Fix

Make a GitHub Release for each tag, with notes that GitHub makes from the titles of the pull requests merged since the
last tag:

```bash
gh release create v0.1.3 --generate-notes
```

- Add `.github/release.yml` to group the pull requests by label, such as `bug` and `run`, and to leave out the ones that
  change only the backlog or the docs, if a label marks them.
- Add the step to the release process in `CLAUDE.md`, after the tag.
- Link the Releases page from the README.

### Off by one PR

The release process tags the last code commit of a pull request before it is merged. GitHub's generated notes count pull
requests by their merge commits, so they list the last pull request of the release before and leave out the release's
own. The v0.1.3 notes listed PR #1, which v0.1.2 holds, and left out PR #6; they were fixed by hand. Fix it in one of
these ways:

- Tag the merge commit after the merge, and pin the README in a commit after the tag. The pin then lands after the tag,
  not in the pull request.
- Keep the tag before the merge, and write the notes from the pull requests merged after the earlier release's pull
  request, with `gh pr list --state merged --search "merged:>DATE"`, instead of `--generate-notes`.

### Options

- **Pull request titles (chosen for now).** The titles are one-line summaries already, and the tag step stays one step.
- **Commit messages, with a tool such as git-cliff.** The commits have no `feat:` or `fix:` prefixes, so the list would
  be flat and hold fix-up commits such as "Format the MC-0041 task".
- **Backlog tasks done between two tags.** Better text, but a script of our own to keep.

A `CHANGELOG.md` in the repository can come later, made from the same notes at release time, if users ask for a file.

<!-- SECTION:DESCRIPTION:END -->
