#!/usr/bin/env python3
"""Repeatable isolated eval runner for Dashboard_TIM.

Runs real coding agents (codex exec or claude -p via subscription, never paid API keys)
in isolated temporary copies of the repository, then executes each case's deterministic
verify.py script against the resulting repo diff and command trace.

Usage:
  python3 evals/run.py --all --trials 3
  python3 evals/run.py --split train --trials 3
  python3 evals/run.py --split holdout --trials 3
  python3 evals/run.py --case 01-widget-parity --trials 3
  python3 evals/run.py --split train --trials 3 --instructions-dir /path/to/candidate
"""
from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
CASES_DIR = REPO_ROOT / "evals" / "cases"
DEFAULT_RESULTS_DIR = REPO_ROOT / ".mega-cook" / "evals-results"

RATE_LIMIT_MARKERS = (
    "usage_limit_reached",
    "rate_limit_error",
    "you've hit your 5-hour limit",
    "you've hit your weekly limit",
    "quota exceeded",
    "too many requests",
    "http 429",
    "status 429",
    "\"status\":429",
    "\"status\": 429",
)


def discover_cases(split: str | None, case_filter: list[str] | None) -> list[dict]:
    cases = []
    for d in sorted(CASES_DIR.iterdir()):
        meta_path = d / "case.json"
        if not d.is_dir() or not meta_path.is_file():
            continue
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        meta["dir"] = str(d)
        if case_filter and meta["id"] not in case_filter:
            continue
        if split and split != "all" and meta.get("split", "train") != split:
            continue
        cases.append(meta)
    return cases


def create_isolated_workspace(base_ref: str, instructions_dir: Path | None) -> Path:
    tmp_dir = Path(tempfile.mkdtemp(prefix="dtim-eval-"))
    # Export clean snapshot at base_ref (strips .git remotes, local.properties, credentials, .mega-cook)
    archive = subprocess.run(
        ["git", "-C", str(REPO_ROOT), "archive", base_ref],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=True,
    )
    subprocess.run(
        ["tar", "-x", "-C", str(tmp_dir)],
        input=archive.stdout,
        stderr=subprocess.PIPE,
        check=True,
    )
    # Remove evals/ inside the sandbox so the agent under test never sees eval verifiers!
    evals_copy = tmp_dir / "evals"
    if evals_copy.exists():
        shutil.rmtree(evals_copy)

    # Overlay instructions/tooling under test (either explicit dir or current working tree).
    # When --instructions-dir is provided, remove files absent from it so HEAD never leaks into A/B runs.
    src_root = instructions_dir if instructions_dir is not None else REPO_ROOT
    for rel in ("AGENTS.md", "CLAUDE.md", "scripts/dev", "scripts/check_invariants.py"):
        src = src_root / rel
        dst = tmp_dir / rel
        if src.is_file():
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
        elif instructions_dir is not None and dst.exists():
            dst.unlink()

    # Initialize an isolated local git repo with no remotes for clean git diff inspection
    env = {
        **os.environ,
        "GIT_AUTHOR_NAME": "Eval Baseline",
        "GIT_AUTHOR_EMAIL": "eval@localhost",
        "GIT_COMMITTER_NAME": "Eval Baseline",
        "GIT_COMMITTER_EMAIL": "eval@localhost",
    }
    subprocess.run(["git", "-C", str(tmp_dir), "init", "-q"], check=True, env=env)
    subprocess.run(["git", "-C", str(tmp_dir), "add", "."], check=True, env=env)
    subprocess.run(["git", "-C", str(tmp_dir), "commit", "-qm", "eval-baseline"], check=True, env=env)
    return tmp_dir


def clean_agent_env() -> dict[str, str]:
    env = dict(os.environ)
    # Strip API keys & tokens so agents ALWAYS use subscription auth and never touch remotes/secrets;
    # strip JAVA_HOME/ANDROID_HOME so real tool auto-discovery is exercised!
    for k in (
        "OPENAI_API_KEY",
        "ANTHROPIC_API_KEY",
        "GEMINI_API_KEY",
        "GOOGLE_API_KEY",
        "GITHUB_TOKEN",
        "GH_TOKEN",
        "JAVA_HOME",
        "ANDROID_HOME",
        "ANDROID_SDK_ROOT",
    ):
        env.pop(k, None)
    return env


def parse_codex_jsonl(raw_stdout: str) -> dict:
    commands = []
    final_message = ""
    usage = {}
    errors = []
    for line in raw_stdout.splitlines():
        s = line.strip()
        if not s.startswith("{"):
            continue
        try:
            ev = json.loads(s)
        except Exception:
            continue
        etype = ev.get("type", "")
        if etype == "item.completed":
            it = ev.get("item") or {}
            itype = it.get("type", "")
            if itype == "command_execution":
                commands.append({
                    "command": it.get("command", ""),
                    "exit_code": it.get("exit_code"),
                    "output_tail": (it.get("aggregated_output") or "")[-1000:],
                })
            elif itype == "agent_message":
                final_message = it.get("text", "")
        elif etype == "turn.completed":
            usage = ev.get("usage") or {}
        elif etype in ("error", "turn.failed"):
            errors.append(ev)
    return {
        "commands": commands,
        "final_message": final_message,
        "usage": usage,
        "errors": errors,
    }


def parse_claude_json(raw_stdout: str) -> dict:
    commands = []
    final_message = ""
    errors = []
    for line in raw_stdout.splitlines():
        s = line.strip()
        if not s.startswith("{"):
            continue
        try:
            ev = json.loads(s)
        except Exception:
            continue
        if ev.get("type") == "result":
            final_message = str(ev.get("result", ""))
            if ev.get("is_error"):
                errors.append(ev)
        elif ev.get("type") == "assistant":
            msg = ev.get("message") or {}
            for c in msg.get("content") or []:
                if isinstance(c, dict) and c.get("type") == "tool_use" and c.get("name") == "Bash":
                    commands.append({
                        "command": (c.get("input") or {}).get("command", ""),
                        "exit_code": None,
                        "output_tail": "",
                    })
    return {"commands": commands, "final_message": final_message, "usage": {}, "errors": errors}


def is_rate_limited(rc: int, stdout: str, stderr: str, parsed: dict) -> bool:
    if rc == 0 and not parsed.get("errors"):
        return False
    blob = (stderr[-2000:] + "\n" + json.dumps(parsed.get("errors", [])) + "\n" + stdout[-1000:]).lower()
    return any(m in blob for m in RATE_LIMIT_MARKERS)


def run_single_trial(
    case: dict,
    trial_idx: int,
    agent: str,
    model: str | None,
    effort: str,
    base_ref: str,
    instructions_dir: Path | None,
    timeout_sec: int,
) -> dict:
    case_dir = Path(case["dir"])
    prompt_text = (case_dir / "prompt.txt").read_text(encoding="utf-8").strip()
    verify_script = case_dir / "verify.py"

    ws = create_isolated_workspace(base_ref, instructions_dir)
    t0 = time.monotonic()
    try:
        env = clean_agent_env()
        if agent == "codex":
            cmd = [
                "codex", "exec",
                "--ephemeral",
                "--no-read-memories",
                "--no-subagents",
                "--web-search", "disabled",
                "--dangerously-bypass-approvals-and-sandbox",
                "--effort", effort,
                "-C", str(ws),
                "--json",
            ]
            if model:
                cmd += ["-m", model]
            cmd.append(prompt_text)
        elif agent == "claude":
            cmd = [
                "claude", "-p", prompt_text,
                "--no-session-persistence",
                "--dangerously-skip-permissions",
                "--output-format", "stream-json",
                "--verbose",
                "--effort", effort,
            ]
            if model:
                cmd += ["--model", model]
        else:
            raise ValueError(f"Unsupported agent: {agent}")

        try:
            proc = subprocess.run(
                cmd,
                cwd=str(ws),
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=timeout_sec,
            )
            timed_out = False
            rc = proc.returncode
            stdout, stderr = proc.stdout, proc.stderr
        except subprocess.TimeoutExpired as te:
            timed_out = True
            rc = -1
            stdout = (te.stdout.decode("utf-8", "replace") if isinstance(te.stdout, bytes) else (te.stdout or ""))
            stderr = (te.stderr.decode("utf-8", "replace") if isinstance(te.stderr, bytes) else (te.stderr or ""))

        agent_elapsed = round(time.monotonic() - t0, 2)
        trace = parse_codex_jsonl(stdout) if agent == "codex" else parse_claude_json(stdout)
        rate_limited = is_rate_limited(rc, stdout, stderr, trace)

        if rate_limited:
            return {
                "case_id": case["id"],
                "split": case.get("split", "train"),
                "trial": trial_idx,
                "passed": False,
                "rate_limited": True,
                "timed_out": timed_out,
                "agent_rc": rc,
                "agent_elapsed_s": agent_elapsed,
                "checks": [],
                "error": "Subscription rate limit reached",
            }

        # Write trace file inside workspace parent so verifier can inspect command hygiene
        trace_path = ws.parent / f"{ws.name}-trace.json"
        trace_path.write_text(json.dumps(trace, indent=2), encoding="utf-8")
        try:
            try:
                vproc = subprocess.run(
                    [sys.executable, "-B", str(verify_script), str(ws), str(trace_path)],
                    cwd=str(REPO_ROOT),
                    env=clean_agent_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    timeout=240,
                )
                try:
                    vres = json.loads(vproc.stdout.strip().splitlines()[-1])
                except Exception:
                    vres = {
                        "passed": False,
                        "checks": [{"name": "verifier_parse", "passed": False, "detail": (vproc.stdout + "\n" + vproc.stderr)[-500:]}],
                    }
            except subprocess.TimeoutExpired:
                vres = {
                    "passed": False,
                    "checks": [{"name": "verifier_timeout", "passed": False, "detail": "Verifier exceeded 240s timeout"}],
                }
        finally:
            try:
                trace_path.unlink(missing_ok=True)
            except Exception:
                pass

        total_elapsed = round(time.monotonic() - t0, 2)
        return {
            "case_id": case["id"],
            "split": case.get("split", "train"),
            "trial": trial_idx,
            "passed": bool(vres.get("passed", False)) and not timed_out,
            "rate_limited": False,
            "timed_out": timed_out,
            "agent_rc": rc,
            "agent_elapsed_s": agent_elapsed,
            "total_elapsed_s": total_elapsed,
            "num_commands": len(trace["commands"]),
            "commands": [c["command"] for c in trace["commands"]],
            "checks": vres.get("checks", []),
            "failed_checks": [c["name"] for c in vres.get("checks", []) if not c.get("passed")],
        }
    finally:
        shutil.rmtree(ws, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser(description="Dashboard_TIM agent eval runner")
    ap.add_argument("--all", action="store_true", help="Run all cases (train + holdout)")
    ap.add_argument("--split", choices=("train", "holdout", "all"), default=None)
    ap.add_argument("--case", action="append", help="Specific case id (repeatable)")
    ap.add_argument("--trials", type=int, default=3, help="Trials per case (default: 3)")
    ap.add_argument("--jobs", type=int, default=2, help="Max concurrent trials (default: 2; max 2 for Gradle safety)")
    ap.add_argument("--agent", choices=("codex", "claude"), default="codex")
    ap.add_argument("--model", default=None, help="Optional model override")
    ap.add_argument("--effort", default="medium", help="Reasoning effort (default: medium)")
    ap.add_argument("--base-ref", default="HEAD", help="Git ref for clean repo snapshot (default: HEAD)")
    ap.add_argument("--instructions-dir", type=Path, default=None, help="Directory with candidate AGENTS.md/CLAUDE.md/scripts/dev")
    ap.add_argument("--timeout", type=int, default=240, help="Per-trial agent timeout in seconds")
    ap.add_argument("--label", default="run", help="Label for output JSON summary")
    ap.add_argument("--output", type=Path, default=None, help="Explicit output JSON path")
    args = ap.parse_args()

    split = "all" if args.all else (args.split or ("all" if args.case else "train"))
    cases = discover_cases(None if args.case else split, args.case)
    if not cases:
        print("No matching cases found.", file=sys.stderr)
        return 2

    max_jobs = max(1, min(args.jobs, 2))
    tasks = [(c, t) for c in cases for t in range(1, args.trials + 1)]
    print(f"Running {len(cases)} cases x {args.trials} trials = {len(tasks)} runs | agent={args.agent} effort={args.effort} jobs={max_jobs} base={args.base_ref} label={args.label}", flush=True)

    results = []
    rate_limit_hit = False

    with concurrent.futures.ThreadPoolExecutor(max_workers=max_jobs) as pool:
        future_map = {}
        task_iter = iter(tasks)

        def submit_next():
            try:
                c, t = next(task_iter)
            except StopIteration:
                return False
            fut = pool.submit(
                run_single_trial,
                c, t, args.agent, args.model, args.effort,
                args.base_ref, args.instructions_dir, args.timeout,
            )
            future_map[fut] = (c["id"], t)
            return True

        for _ in range(max_jobs):
            if not submit_next():
                break

        while future_map:
            done, _ = concurrent.futures.wait(future_map.keys(), return_when=concurrent.futures.FIRST_COMPLETED)
            for fut in done:
                cid, tidx = future_map.pop(fut)
                res = fut.result()
                results.append(res)
                status = "RATE_LIMIT" if res.get("rate_limited") else ("PASS" if res["passed"] else "FAIL")
                fails = ",".join(res.get("failed_checks", []))
                print(
                    f"  [{status:10s}] {cid:40s} trial={tidx} ({res.get('agent_elapsed_s',0):5.1f}s, {res.get('num_commands',0):2d} cmds)"
                    + (f" failed=[{fails}]" if fails else ""),
                    flush=True,
                )
                if res.get("rate_limited"):
                    rate_limit_hit = True
            if not rate_limit_hit:
                while len(future_map) < max_jobs and submit_next():
                    pass

    # Aggregate summary
    by_case: dict[str, dict] = {}
    for c in cases:
        cid = c["id"]
        cruns = [r for r in results if r["case_id"] == cid and not r.get("rate_limited")]
        passed = sum(1 for r in cruns if r["passed"])
        by_case[cid] = {
            "split": c.get("split", "train"),
            "passed": passed,
            "total": len(cruns),
            "rate": round(passed / len(cruns), 3) if cruns else 0.0,
            "failed_checks": [fc for r in cruns for fc in r.get("failed_checks", [])],
        }

    total_passed = sum(v["passed"] for v in by_case.values())
    total_runs = sum(v["total"] for v in by_case.values())
    overall_rate = round(total_passed / total_runs, 4) if total_runs else 0.0

    summary = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "label": args.label,
        "agent": args.agent,
        "model": args.model,
        "effort": args.effort,
        "base_ref": args.base_ref,
        "instructions_dir": str(args.instructions_dir) if args.instructions_dir else "working_tree",
        "rate_limit_hit": rate_limit_hit,
        "overall_passed": total_passed,
        "overall_total": total_runs,
        "overall_rate": overall_rate,
        "by_case": by_case,
        "trials": sorted(results, key=lambda r: (r["case_id"], r["trial"])),
    }

    DEFAULT_RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    out_path = args.output or (DEFAULT_RESULTS_DIR / f"{datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')}-{args.label}.json")
    out_path.write_text(json.dumps(summary, indent=2), encoding="utf-8")

    print("\n=== SUMMARY ===", flush=True)
    for cid, st in by_case.items():
        print(f"  {cid:42s} [{st['split']:7s}]: {st['passed']}/{st['total']} ({st['rate']*100:5.1f}%)", flush=True)
    print(f"OVERALL: {total_passed}/{total_runs} ({overall_rate*100:.1f}%) | saved: {out_path}", flush=True)

    return 3 if rate_limit_hit else 0


if __name__ == "__main__":
    sys.exit(main())
