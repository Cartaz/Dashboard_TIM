# Dashboard TIM — Agent Evals

Repeatable, isolated evaluations derived from real recurring agent mistakes in the project's development history.

## Usage

Run all cases (train + holdout), 3 trials each, using subscription-authenticated `codex exec`:

```bash
python3 evals/run.py --all --trials 3
```

Run only the train or holdout split, or a single case:

```bash
python3 evals/run.py --split train --trials 3
python3 evals/run.py --split holdout --trials 3
python3 evals/run.py --case 01-widget-parity --trials 3
```

Test candidate instructions (`AGENTS.md`, `CLAUDE.md`, `scripts/dev`, `scripts/check_invariants.py`) from a separate directory without modifying the working tree:

```bash
python3 evals/run.py --split train --trials 3 --instructions-dir /path/to/candidate
```

Switch agent CLI (`codex` default, or `claude` via subscription):

```bash
python3 evals/run.py --split train --trials 3 --agent claude
```

## Isolation & Safety

- Each trial exports a clean `git archive` snapshot into a temporary directory (`/tmp/dtim-eval-*`), strips `evals/` from the sandbox, overlays `AGENTS.md`, `CLAUDE.md`, `scripts/dev`, and `scripts/check_invariants.py`, and initializes a remote-less local git repo.
- API keys (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GITHUB_TOKEN`, `GH_TOKEN`) and `JAVA_HOME`/`ANDROID_HOME` are unset before invoking the agent so subscription auth and `./scripts/dev` auto-discovery are exercised faithfully.
- Run outputs are written to `.mega-cook/evals-results/` (untracked when `.mega-cook/` is listed in `.git/info/exclude`; pass `--output` to store elsewhere).
