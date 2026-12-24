# Phase 0: foundations

**Finished:** 24 December 2026. **Requirements covered:** none directly.

The repository now holds the rules, plan and reasoning that later phases follow. It contains no application code.

## What was done

- [CLAUDE.md](../../CLAUDE.md): working rules, the six rules that must never break, and the fixed API contract.
- Four skills in `.claude/skills/`, each loaded only for the work it covers: `finish-phase`, `change-stock-code`, `change-events` and `change-api`.
- [Decision log](../decisions.md): twelve choices so far, with what each one costs.
- [Requirements](../requirements.md): a summary of the brief, which phase covers each item, and our assumptions where the brief is silent.
- [Phase list](README.md) and the [template](TEMPLATE.md) for every write-up.
- `.gitignore`: keeps secrets and build output out of this public repository.

## Why it was done this way

- **Rules before code.** Overselling comes from small mistakes, such as reading stock and writing it back later. Writing the rules first means every phase is checked against the same list.
- **The API contract sits in `CLAUDE.md`.** That file is read at the start of every session, and automated tests fail if a path or field changes.
- **Detailed rules sit in skills.** Loading event rules while editing an endpoint adds noise, so `CLAUDE.md` stays short and points to them.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Nine small phases | The plan's four larger steps | Something to check and explain at each stage | More time spent on write-ups in a three-day project | Time runs short: merge phases, keep the write-ups |
| Events before checkout | Checkout first | The saga is built once, on real events | A complete purchase works only after Phase 4 | Not planned |
| One decision log | A file per decision | Everything can be read in one sitting | Longer file, less history per decision | The log becomes hard to scan |
| Summarising the brief | Copying it in full | Nothing published that the organisers may want private | Readers here do not see the original wording | The organisers say it can be shared |

## Problems and races found

None in code yet. While planning, we found one that Phase 4 must handle: a payment can succeed just as its reservation expires. Only one of the two may win, and a late payment must end in an order or a refund.

## How to check it

Read `CLAUDE.md` and confirm the API contract matches the brief word for word. In a Claude Code session in this repository, the four skills should be listed.

## Results

Nothing to measure in this phase.

## Known limits

- The rules are written guidance. Automated checks arrive in Phase 1.
- Build and run commands are missing from `CLAUDE.md` because none exist yet.
- Several API details are assumptions. See [Gaps in the brief](../requirements.md#gaps-in-the-brief).
- The schedule is tight: Phases 1 and 2 are both due on the first day.

## Walkthrough notes

**Why these service boundaries?** Each service owns one kind of truth: catalog owns what shoppers see, inventory owns stock, and checkout owns orders. Browsing can then stay up when the others struggle.

**What is the consistency model?** Stock is strongly consistent in PostgreSQL. Orders and the catalog catch up through events, normally within seconds.

**Why Kafka?** Ordering per product and replay are both required. See [decision 2](../decisions.md#2-apache-kafka).

## What the next phase needs to know

- Phase 1 creates the Maven modules, the OpenAPI file, the event schemas and the Compose file. Follow the `change-api` and `change-events` skills.
- The webhook secret and the setup flag are environment variables. Their names go in `.env.example`.
- Deploy the skeleton in Phase 1, so that server problems show up early.
