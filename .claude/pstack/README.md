# Vendored pstack

- Source: https://github.com/michael-denyer/pstack-claude
- Commit: `57e5f8db6fb5fa727f9f9d32a4dc56a385be22e4` (2026-12-10), plugin version 0.9.185
- Copied unchanged: `plugins/pstack/skills/` to `.claude/skills/` and `plugins/pstack/agents/` to `.claude/agents/`
- Not copied: the plugin's hooks (the SessionStart routing text lives in `.claude/rules/pstack.md` instead), its `lib/`, and the files for other agent harnesses
- Licenses: MIT, see `LICENSE`, `LICENSE-thermos`, `LICENSE-cursor-team-kit`, and the `NOTICE` files in this folder

Why vendored: cloud threads in a claude.ai project load a repository's `.claude/skills/` and `.claude/agents/`, but they do not install plugin marketplaces declared in `.claude/settings.json`, and they do not run repository hooks.

## Updating

1. Clone the upstream repository at the new commit and review the diff of `plugins/pstack/skills/` and `plugins/pstack/agents/` since the commit above.
2. Replace the vendored copies: remove the pstack skill folders and agent files, then copy the new ones in. Do not touch skills in `.claude/skills/` that did not come from pstack.
3. Update the commit and version above.
