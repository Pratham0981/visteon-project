# pstack skills

This repository vendors the pstack skills (Claude Code port by Michael Denyer of Lauren Tan's pstack) under `.claude/skills/` and its subagents under `.claude/agents/`. Source and pinned version: `.claude/pstack/README.md`.

Invoke the `poteto-mode` skill and follow its instructions when a task meets any of these:

- it touches more than one file, or changes a signature other files call
- it involves a design or architecture choice
- it is a bug whose cause is not yet known, or a performance issue

It routes to the right pstack skill from there. For smaller tasks, such as a contained change to one file with an obvious test, a question, or a one-line edit, work directly and verify on the real artifact.

When the intent is already specific, enter that skill directly: `tdd`, `architect`, `how`, `why`, `arena`, `interrogate`.

The user's instructions (this repository's `AGENTS.md`, project instructions, and direct requests) take precedence over pstack.

## Reading pstack text in this repository

pstack is written for an installed plugin. Here it is vendored as plain project skills, so translate as follows:

- Agent and skill names have no `pstack:` prefix here. Where pstack says `subagent_type: "pstack:poteto-agent"`, use `poteto-agent`; the same applies to `comment-sicko`, `thermo-nuclear-review-subagent`, and `thermo-nuclear-code-quality-review-subagent`. The bare names are correct in this repository.
- "Under the installed plugin" and `${CLAUDE_PLUGIN_ROOT}` mean this repository's `.claude/` directory. For example, `skills/poteto-mode/SKILL.md` is `.claude/skills/poteto-mode/SKILL.md`, and the PR watcher is `.claude/skills/poteto-mode/scripts/watch-pr/watch-pr`.
- The pstack SessionStart hook is not installed; this file replaces it.
