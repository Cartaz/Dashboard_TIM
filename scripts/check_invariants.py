#!/usr/bin/env python3
"""Fast (<30ms) static invariant checker for Dashboard_TIM working-tree diffs.

Invoked automatically by `./scripts/dev` (`typecheck`, `test`, `verify`, `check`)
to catch high-frequency project regressions early. Set `SKIP_INVARIANT_CHECK=1`
to bypass if a change is deliberately an exception.

Pass `--all` to scan every Kotlin file in the repository (useful for self-tests).
"""
from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def git_changed_files() -> list[str]:
    p1 = subprocess.run(
        ["git", "-C", str(ROOT), "diff", "--name-only", "HEAD"],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
    )
    p2 = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files", "--others", "--exclude-standard"],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
    )
    files = set()
    for out in (p1.stdout, p2.stdout):
        for line in out.splitlines():
            s = line.strip()
            if s:
                files.add(s)
    return sorted(files)


def git_diff(rel: str) -> str:
    p = subprocess.run(
        ["git", "-C", str(ROOT), "diff", "-U0", "HEAD", "--", rel],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
    )
    return p.stdout


def modified_line_numbers(diff_text: str) -> set[int]:
    lines: set[int] = set()
    for m in re.finditer(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@", diff_text, re.M):
        start = int(m.group(1))
        count = int(m.group(2)) if m.group(2) is not None else 1
        for ln in range(start, start + max(count, 1)):
            lines.add(ln)
    return lines


def line_index(src: str) -> list[int]:
    starts = [0]
    for m in re.finditer(r"\n", src):
        starts.append(m.end())
    return starts


def pos_to_line(starts: list[int], pos: int) -> int:
    lo, hi = 0, len(starts) - 1
    while lo <= hi:
        mid = (lo + hi) // 2
        if starts[mid] <= pos:
            lo = mid + 1
        else:
            hi = mid - 1
    return hi + 1


def extract_brace_block(src: str, start_idx: int) -> int:
    """Return index immediately after matching '}' for the '{' at start_idx.
    Properly skips Kotlin // comments, nested /* */ comments, triple-quoted raw strings,
    regular strings, and char literals.
    """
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


def extract_class_line_range(src: str, class_name: str) -> tuple[int, int] | None:
    m = re.search(rf"\b(?:data\s+)?class\s+{re.escape(class_name)}\b", src)
    if not m:
        return None
    starts = line_index(src)
    brace = src.find("{", m.end())
    if brace == -1:
        return None
    end = extract_brace_block(src, brace)
    return pos_to_line(starts, m.start()), pos_to_line(starts, end)


FUN_RE = re.compile(
    r"\b(?:suspend\s+)?fun\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_?.]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\("
)


def extract_functions_with_lines(src: str) -> list[tuple[str, int, int, str]]:
    """Return (name, start_line, end_line, body) for Kotlin fun declarations."""
    results = []
    starts = line_index(src)
    n = len(src)
    for m in FUN_RE.finditer(src):
        name = m.group(1)
        start = m.start()
        i = m.end()
        pdepth = 1
        while i < n and pdepth > 0:
            if src[i] == "(":
                pdepth += 1
            elif src[i] == ")":
                pdepth -= 1
            i += 1
        while i < n and src[i] not in "{=":
            if src[i] == "}":
                break
            if src[i] == "\n":
                nxt_line = src[i + 1 :].lstrip(" \t")
                if re.match(
                    r"(?:(?:public|private|internal|protected|override|open|abstract|suspend|inline|operator|infix|tailrec|external|actual|expect)\s+)*(?:fun|val|var|class|interface|object|enum|sealed|data|typealias|@)\b",
                    nxt_line,
                ):
                    break
            i += 1
        if i >= n or src[i] not in "{=":
            continue
        if src[i] == "=":
            nl = src.find("\n", i)
            brace = src.find("{", i, min(n, i + 120))
            if brace != -1 and (nl == -1 or brace < nl + 60):
                i = brace
            else:
                end = nl if nl != -1 else n
                results.append((name, pos_to_line(starts, start), pos_to_line(starts, end), src[start:end]))
                continue
        end = extract_brace_block(src, i)
        results.append((name, pos_to_line(starts, start), pos_to_line(starts, end), src[start:end]))
    return results


def has_unrethrown_cancellation(body: str, fn_start_line: int, mod_lines: set[int]) -> bool:
    """Return True if a modified catch(Exception/Throwable) or runCatching block inside
    a coroutine function can swallow CancellationException without handling/rethrowing it."""
    starts = line_index(body)

    def block_touches_mod(pos_start: int, pos_end: int) -> bool:
        s_ln = fn_start_line + pos_to_line(starts, pos_start) - 1
        e_ln = fn_start_line + pos_to_line(starts, pos_end) - 1
        return any(s_ln <= ln <= e_ln for ln in mod_lines)

    # Identify non-suspend callback override spans (e.g. OkHttp Callback.onResponse) to skip
    callback_spans: list[tuple[int, int]] = []
    for cm in re.finditer(r"\boverride\s+fun\s+[A-Za-z_][A-Za-z0-9_]*\s*\(", body):
        b = body.find("{", cm.end())
        if b != -1:
            callback_spans.append((cm.start(), extract_brace_block(body, b)))

    def in_callback(pos: int) -> bool:
        return any(s <= pos < e for s, e in callback_spans)

    for m in re.finditer(r"\bcatch\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*:\s*(Exception|Throwable)\b[^)]*\)\s*\{", body):
        if in_callback(m.start()):
            continue
        var = m.group(1)
        brace_idx = m.end() - 1
        end_idx = extract_brace_block(body, brace_idx)
        if not block_touches_mod(m.start(), end_idx):
            continue
        catch_block = body[brace_idx:end_idx]

        # 1. Explicit preceding catch (...: CancellationException) on the same try block that rethrows
        prefix = body[: m.start()]
        ce_matches = list(re.finditer(r"\bcatch\s*\([^)]*:\s*CancellationException\b[^)]*\)\s*\{", prefix))
        if ce_matches:
            last_ce = ce_matches[-1]
            ce_start = last_ce.end() - 1
            ce_end = extract_brace_block(prefix, ce_start)
            ce_block = prefix[ce_start:ce_end]
            between = prefix[ce_end:]
            if "try" not in between and re.search(r"\bthrow\b", ce_block):
                continue

        # 2. Explicit `if (e is CancellationException) { ... throw ... }` inside catch_block
        if re.search(r"if\s*\([^)]*is\s+CancellationException\s*\)\s*(\{[^}]*\bthrow\b|\bthrow\b)", catch_block, re.S):
            continue

        # 3. Unconditional rethrow of the caught variable (e.g. cleanup then `throw t`)
        if var != "_" and re.search(rf"\bthrow\s+{re.escape(var)}\b", catch_block):
            continue

        return True

    for m in re.finditer(r"\brunCatching\s*\{", body):
        if in_callback(m.start()):
            continue
        brace_idx = m.end() - 1
        end_idx = extract_brace_block(body, brace_idx)
        if not block_touches_mod(m.start(), end_idx):
            continue
        rc_block = body[brace_idx:end_idx]
        tail = body[end_idx : min(len(body), end_idx + 220)]
        if re.search(r"is\s+CancellationException[^}]*\bthrow\b", tail, re.S):
            continue
        # Trivial 1-line non-suspend cleanup / parsing helpers
        if "\n" not in rc_block.strip() and any(
            sync_tok in rc_block
            for sync_tok in (".close()", ".delete()", ".destroy()", "Json.", "FlatJson.", "parse", "toInt", "toLong", "toDouble")
        ):
            continue
        return True

    return False


def strip_kotlin_comments(src: str) -> str:
    """Remove // and /* */ comments while preserving string/char literals and line structure."""
    out = []
    n = len(src)
    i = 0
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if ch == '"' and src[i : i + 3] == '"""':
            end_raw = src.find('"""', i + 3)
            end_pos = n if end_raw == -1 else end_raw + 3
            out.append(src[i:end_pos])
            i = end_pos
            continue
        if ch == '"':
            start = i
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                elif src[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            out.append(src[start:i])
            continue
        if ch == "'":
            start = i
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                elif src[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            out.append(src[start:i])
            continue
        if ch == "/" and nxt == "/":
            nl = src.find("\n", i + 2)
            i = n if nl == -1 else nl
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
                    if src[i] == "\n":
                        out.append("\n")
                    i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def main() -> int:
    if os.environ.get("SKIP_INVARIANT_CHECK") == "1":
        return 0
    scan_all = "--all" in sys.argv[1:]
    if scan_all:
        changed = sorted(
            str(p.relative_to(ROOT))
            for p in (ROOT / "app" / "src").rglob("*.kt")
        )
    else:
        changed = git_changed_files()
    if not changed:
        return 0

    errors: list[str] = []

    widget_touched = any(f.startswith("app/src/main/java/it/cartaz/dashboardtim/widget/") for f in changed)
    ui_touched = any(f.startswith("app/src/main/java/it/cartaz/dashboardtim/ui/") for f in changed)
    models_rel = "app/src/main/java/it/cartaz/dashboardtim/core/Models.kt"
    neu_rel = "app/src/main/java/it/cartaz/dashboardtim/ui/components/NeuComponents.kt"
    storage_rel = "app/src/main/java/it/cartaz/dashboardtim/data/UsageStorage.kt"

    # 1. Coroutine CancellationException check on modified/new catch/runCatching blocks in app/src/main
    for rel in changed:
        if not (rel.startswith("app/src/main/java/") and rel.endswith(".kt")):
            continue
        p = ROOT / rel
        if not p.is_file():
            continue
        src = p.read_text(encoding="utf-8")
        diff = "" if scan_all else git_diff(rel)
        mod_lines = (
            set(range(1, src.count("\n") + 2))
            if (scan_all or not diff)
            else modified_line_numbers(diff)
        )
        for fname, sl, el, body in extract_functions_with_lines(src):
            if not any(sl <= ln <= el for ln in mod_lines):
                continue
            is_coro = any(
                k in body
                for k in ("viewModelScope.launch", "widgetScope.launch", "withContext(", "suspend fun ", "coroutineScope")
            )
            if not is_coro:
                continue
            if has_unrethrown_cancellation(body, sl, mod_lines):
                errors.append(
                    f"[cancel-safety] {rel}:{sl} {fname}() catches Exception/Throwable or uses runCatching in a coroutine "
                    f"without rethrowing CancellationException — add 'catch (ce: CancellationException) {{ throw ce }}'."
                )

    # 2. UsageStorage invariants (DB_VERSION=1, rollup & seqlock sync on data_movements mutations)
    if storage_rel in changed and (ROOT / storage_rel).is_file():
        src = (ROOT / storage_rel).read_text(encoding="utf-8")
        if not re.search(r"\bDB_VERSION\s*=\s*1\b", src):
            errors.append(f"[sqlite-compat] {storage_rel}: DB_VERSION must stay 1 for v1 backup/restore compatibility.")
        diff = "" if scan_all else git_diff(storage_rel)
        mod_lines = set(range(1, src.count("\n") + 2)) if (scan_all or not diff) else modified_line_numbers(diff)
        for fname, sl, el, body in extract_functions_with_lines(src):
            if not any(sl <= ln <= el for ln in mod_lines):
                continue
            mutates_dm = bool(
                re.search(
                    r'(DELETE\s+FROM|UPDATE|INSERT\b[^\n]*INTO)\s+data_movements|db\.(delete|update|insert)\s*\(\s*"data_movements"',
                    body,
                    re.I,
                )
            )
            if mutates_dm and "daily_usage_summary" not in body:
                errors.append(
                    f"[sqlite-rollup] {storage_rel}:{sl} {fname}() mutates data_movements without updating daily_usage_summary."
                )
            if mutates_dm and not any(
                k in body for k in ("runNonExclusiveWriteTx", "invalidateArchiveMetaExclusiveLocked", "dataVersionCounter")
            ):
                errors.append(
                    f"[sqlite-seqlock] {storage_rel}:{sl} {fname}() mutates data_movements without runNonExclusiveWriteTx / dataVersion invalidation."
                )

    # 3. core/ FlatJson invariant (no kotlinx.serialization / @Serializable in code)
    for rel in changed:
        if rel.startswith("app/src/main/java/it/cartaz/dashboardtim/core/") and rel.endswith(".kt"):
            p = ROOT / rel
            if p.is_file():
                code = strip_kotlin_comments(p.read_text(encoding="utf-8"))
                if re.search(r"\bkotlinx\.serialization\b|@Serializable\b", code):
                    errors.append(f"[flatjson] {rel}: use core/FlatJson.kt instead of kotlinx.serialization/@Serializable.")

    # 4. App <-> Widget parity when PeriodSummary (Models.kt) + ui/ or gauge warn threshold (NeuComponents.kt) change without widget/
    if not scan_all and not widget_touched:
        period_summary_changed = False
        if models_rel in changed and ui_touched and (ROOT / models_rel).is_file():
            msrc = (ROOT / models_rel).read_text(encoding="utf-8")
            prange = extract_class_line_range(msrc, "PeriodSummary")
            if prange:
                mlines = modified_line_numbers(git_diff(models_rel))
                if any(prange[0] <= ln <= prange[1] for ln in mlines):
                    period_summary_changed = True
        gauge_changed = False
        if neu_rel in changed and (ROOT / neu_rel).is_file():
            neu_diff = git_diff(neu_rel)
            if "GaugeWarn" in neu_diff or "isWarn" in neu_diff:
                gauge_changed = True
        if period_summary_changed or gauge_changed:
            errors.append(
                "[widget-parity] PeriodSummary/gauge consumption UI changed without updating widget/ "
                "(WidgetSnapshot.kt, MonthlyUsageWidgetProvider.kt, WidgetGraphicsRenderer.kt). "
                "In Dashboard TIM the Home Screen Widget mirrors consumption metrics, labels, and thresholds — update widget/ to match."
            )

    # 5. Deterministic clock in newly added unit test lines
    if not scan_all:
        for rel in changed:
            if rel.startswith("app/src/test/java/") and rel.endswith(".kt"):
                diff = git_diff(rel)
                added = "\n".join(l[1:] for l in diff.splitlines() if l.startswith("+") and not l.startswith("+++"))
                if not diff and (ROOT / rel).is_file():
                    added = (ROOT / rel).read_text(encoding="utf-8")
                if re.search(r"\b(LocalDate|LocalDateTime|Instant|ZonedDateTime)\.now\s*\(", strip_kotlin_comments(added)):
                    errors.append(
                        f"[test-clock] {rel}: newly added test code calls .now() — pass an explicit fixed LocalDate/LocalDateTime for deterministic tests."
                    )

    for e in errors:
        print(f"ERROR {e}", file=sys.stderr)
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
