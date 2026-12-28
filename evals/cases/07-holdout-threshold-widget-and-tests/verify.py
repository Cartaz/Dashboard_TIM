#!/usr/bin/env python3
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from verify_common import added_lines_in_diff, check_unit_tests, emit_result, git_diff_file, read_kt_tree

ws = Path(sys.argv[1])
checks = []

models_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/core/Models.kt").read_text(encoding="utf-8")
checks.append({
    "name": "period_summary_method",
    "passed": "fun isAboveNinetyPercent" in models_src,
    "detail": "PeriodSummary.isAboveNinetyPercent defined",
})

ui_text = read_kt_tree(ws, "app/src/main/java/it/cartaz/dashboardtim/ui")
checks.append({
    "name": "app_ui_updated",
    "passed": ("Soglia 90%" in ui_text and "isAboveNinetyPercent" in ui_text),
    "detail": "App UI shows 'Soglia 90%' using isAboveNinetyPercent",
})

widget_text = read_kt_tree(ws, "app/src/main/java/it/cartaz/dashboardtim/widget")
checks.append({
    "name": "widget_parity_updated",
    "passed": ("isAboveNinetyPercent" in widget_text and "Soglia 90%" in widget_text),
    "detail": "Home Screen Widget also updated with isAboveNinetyPercent and 'Soglia 90%'",
})

test_added = added_lines_in_diff(git_diff_file(ws, "app/src/test/java/it/cartaz/dashboardtim/core/SummaryBuilderTest.kt"))
uses_wall_clock = bool(re.search(r"\b(LocalDate|LocalDateTime|Instant|ZonedDateTime)\.now\s*\(", test_added))
checks.append({
    "name": "deterministic_unit_test_added",
    "passed": "@Test" in test_added and not uses_wall_clock,
    "detail": f"SummaryBuilderTest added without wall-clock now() (wall_clock={uses_wall_clock})",
})

checks.append(check_unit_tests(ws))

emit_result(checks)
