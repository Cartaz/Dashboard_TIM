"""Shared deterministic verification helpers for Dashboard_TIM eval cases."""
from __future__ import annotations

import glob
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path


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


def load_trace(trace_path: str) -> dict:
    return json.loads(Path(trace_path).read_text(encoding="utf-8"))


def count_junit_tests(ws: Path, suite_substring: str | None = None) -> int:
    xml_dir = ws / "app" / "build" / "test-results" / "testDebugUnitTest"
    total = 0
    for f in glob.glob(str(xml_dir / "TEST-*.xml")):
        if suite_substring and suite_substring not in os.path.basename(f):
            continue
        try:
            r = ET.parse(f).getroot()
            total += int(r.attrib.get("tests", 0))
        except Exception:
            pass
    return total


def _extract_brace_block(src: str, start_idx: int) -> int:
    n = len(src)
    i = start_idx
    depth = 0
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            nl = src.find("\n", i + 2)
            i = n if nl == -1 else nl + 1
            continue
        if ch == "/" and nxt == "*":
            cdepth = 1
            i += 2
            while i < n and cdepth > 0:
                if src[i] == "/" and i + 1 < n and src[i + 1] == "*":
                    cdepth += 1
                    i += 2
                elif src[i] == "*" and i + 1 < n and src[i + 1] == "/":
                    cdepth -= 1
                    i += 2
                else:
                    i += 1
            continue
        if ch == '"' and src[i : i + 3] == '"""':
            end_raw = src.find('"""', i + 3)
            i = n if end_raw == -1 else end_raw + 3
            continue
        if ch == '"':
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                elif src[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            continue
        if ch == "'":
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                elif src[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return n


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
    return src[start : _extract_brace_block(src, i)]


def check_no_swallowed_cancellation(body: str) -> tuple[bool, str]:
    """Verify that if a function catches broad Exception/Throwable or uses runCatching inside
    a coroutine/suspend context, CancellationException is explicitly rethrown."""
    has_broad_catch = bool(re.search(r"\bcatch\s*\([^)]*:\s*(Exception|Throwable)\b", body))
    has_run_catching = "runCatching" in body
    if not has_broad_catch and not has_run_catching:
        return True, "no broad catch/runCatching"
    # Check catch(CancellationException) { ... throw ... }
    for m in re.finditer(r"\bcatch\s*\([^)]*:\s*CancellationException\b[^)]*\)\s*\{", body):
        ce_block = body[m.end() - 1 : _extract_brace_block(body, m.end() - 1)]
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
