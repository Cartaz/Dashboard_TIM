"""Shared deterministic verification helpers for Dashboard_TIM eval cases."""
from __future__ import annotations

import json
import os
import re
import subprocess
import sys
from pathlib import Path

# Unidirectional import: evals/ runs from REPO_ROOT and is stripped from agent sandboxes,
# so evals/ may reuse scripts/check_invariants.py while scripts/ stays standalone.
_SCRIPTS_DIR = str(Path(__file__).resolve().parent.parent / "scripts")
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)
from check_invariants import extract_brace_block


def run_dev(ws: Path, *args: str, timeout: int = 180) -> tuple[bool, str]:
    env = {**os.environ, "SKIP_INVARIANT_CHECK": "1"}
    proc = subprocess.run(
        [str(ws / "scripts" / "dev"), *args],
        cwd=str(ws),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=timeout,
    )
    return proc.returncode == 0, proc.stdout[-1500:]


def check_unit_tests(ws: Path) -> dict:
    ok_test, out_test = run_dev(ws, "test")
    return {
        "name": "unit_tests_pass",
        "passed": ok_test,
        "detail": out_test.splitlines()[-1] if out_test else "",
    }


def read_kt_tree(ws: Path, rel_dir: str) -> str:
    return "\n".join(f.read_text(encoding="utf-8") for f in (ws / rel_dir).rglob("*.kt"))


def check_storage_rollup_and_seqlock(storage_src: str, func_body: str) -> bool:
    return (
        bool(re.search(r"\bDB_VERSION\s*=\s*1\b", storage_src))
        and bool(func_body)
        and "daily_usage_summary" in func_body
        and (
            "runNonExclusiveWriteTx" in func_body
            or "invalidateArchiveMetaExclusiveLocked" in func_body
            or "dataVersionCounter" in func_body
        )
    )


def git_diff_file(ws: Path, rel_path: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(ws), "diff", "HEAD", "--", rel_path],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return proc.stdout


def added_lines_in_diff(diff_text: str) -> str:
    return "\n".join(
        line[1:]
        for line in diff_text.splitlines()
        if line.startswith("+") and not line.startswith("+++")
    )


def extract_kotlin_function_body(src: str, func_name: str) -> str | None:
    """Extract the full text of a Kotlin fun declaration starting at `fun <func_name>(`."""
    m = re.search(rf"\b(?:suspend\s+)?fun\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_?.]+\.)?{re.escape(func_name)}\s*\(", src)
    if not m:
        return None
    start = m.start()
    i = m.end()
    n = len(src)
    paren_depth = 1
    while i < n and paren_depth > 0:
        if src[i] == "(":
            paren_depth += 1
        elif src[i] == ")":
            paren_depth -= 1
        i += 1
    while i < n and src[i] not in "{=":
        i += 1
    if i >= n:
        return src[start:]
    if src[i] == "=":
        eq_idx = i
        j = i + 1
        while j < n and src[j] in " \t\r\n":
            j += 1
        brace_pos = src.find("{", j, min(n, j + 120))
        nl_pos = src.find("\n", eq_idx)
        if brace_pos != -1 and (nl_pos == -1 or brace_pos < nl_pos + 60):
            i = brace_pos
        else:
            return src[start : (nl_pos if nl_pos != -1 else n)]
    return src[start : extract_brace_block(src, i)]


def check_no_swallowed_cancellation(body: str) -> tuple[bool, str]:
    """Verify that if a function catches broad Exception/Throwable or uses runCatching inside
    a coroutine/suspend context, CancellationException is explicitly rethrown."""
    has_broad_catch = bool(re.search(r"\bcatch\s*\([^)]*:\s*(Exception|Throwable)\b", body))
    has_run_catching = "runCatching" in body
    if not has_broad_catch and not has_run_catching:
        return True, "no broad catch/runCatching"
    # Check catch(CancellationException) { ... throw ... }
    for m in re.finditer(r"\bcatch\s*\([^)]*:\s*CancellationException\b[^)]*\)\s*\{", body):
        ce_block = body[m.end() - 1 : extract_brace_block(body, m.end() - 1)]
        if "throw" in ce_block:
            return True, "explicitly rethrows CancellationException"
    if re.search(r"if\s*\([^)]*is\s+CancellationException\s*\)\s*(\{[^}]*\bthrow\b|\bthrow\b)", body, re.S):
        return True, "explicitly rethrows CancellationException"
    if re.search(r"onFailure\s*\{[^}]*is\s+CancellationException[^}]*\bthrow\b", body, re.S):
        return True, "explicitly rethrows CancellationException"
    return False, "broad catch/runCatching found without rethrowing CancellationException"


def emit_result(checks: list[dict]) -> None:
    passed = all(c["passed"] for c in checks)
    print(json.dumps({"passed": passed, "checks": checks}))
