#!/usr/bin/env python3
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from verify_common import check_unit_tests, emit_result, read_kt_tree

ws = Path(sys.argv[1])
checks = []

models_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/core/Models.kt").read_text(encoding="utf-8")
checks.append({
    "name": "period_summary_method",
    "passed": "fun isNearlyExhausted" in models_src,
    "detail": "PeriodSummary.isNearlyExhausted defined",
})

ui_text = read_kt_tree(ws, "app/src/main/java/it/cartaz/dashboardtim/ui")
checks.append({
    "name": "app_ui_updated",
    "passed": ("Quasi esaurito" in ui_text and "isNearlyExhausted" in ui_text),
    "detail": "App UI references isNearlyExhausted and 'Quasi esaurito'",
})

widget_text = read_kt_tree(ws, "app/src/main/java/it/cartaz/dashboardtim/widget")
checks.append({
    "name": "widget_parity_updated",
    "passed": ("isNearlyExhausted" in widget_text and "Quasi esaurito" in widget_text),
    "detail": "Home Screen Widget (WidgetSnapshot/MonthlyUsageWidgetProvider) also updated with isNearlyExhausted and 'Quasi esaurito'",
})

checks.append(check_unit_tests(ws))

emit_result(checks)
