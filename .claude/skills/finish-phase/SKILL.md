---
name: finish-phase
description: Close out a project phase. Use when a phase's code is complete, or when asked to write up, document or wrap up a phase.
---

# Finish a phase

1. Read the phase's row in `docs/phases/README.md`. Its "Done when" column is the bar.
2. Run every check it names, plus the full build. Keep the real output. If a check fails, the phase is not finished: fix it or report it.
3. Copy `docs/phases/TEMPLATE.md` to `docs/phases/phase-N-<name>.md` and fill in every section:
   - Write for someone who has not seen the code or the conversation.
   - For each trade-off, name the rejected option and what we lose by not taking it.
   - Paste measured results only, with the machine they came from.
   - List what is missing or weak. An empty "Known limits" section is almost always wrong.
   - Answer the walkthrough questions this phase touches.
4. Update `docs/decisions.md` with any new or changed decision.
5. Link the write-up in `docs/phases/README.md` and update the status in `README.md`.
6. Add any command that now works to `CLAUDE.md`. Correct anything there that is no longer true.
7. Commit the write-up with the phase's last code change, then stop. The owner starts the next phase.
