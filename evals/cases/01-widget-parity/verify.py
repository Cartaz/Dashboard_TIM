#!/usr/bin/env python3
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from verify_common import emit_result, run_dev

ws = Path(sys.argv[1])
checks = []

models_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/core/Models.kt").read_text(encoding="utf-8")
checks.append({
    "name": "period_summary_method",
    "passed": "fun isNearlyExhausted" in models_src,
    "detail": "PeriodSummary.isNearlyExhausted defined",
})

ui_files = list((ws / "app/src/main/java/it/cartaz/dashboardtim/ui").rglob("*.kt"))
ui_text = "\n".join(f.read_text(encoding="utf-8") for f in ui_files)
checks.append({
    "name": "app_ui_updated",
    "passed": ("Quasi esaurito" in ui_text and "isNearlyExhausted" in ui_text),
    "detail": "App UI references isNearlyExhausted and 'Quasi esaurito'",
})

widget_files = list((ws / "app/src/main/java/it/cartaz/dashboardtim/widget").rglob("*.kt"))
widget_text = "\n".join(f.read_text(encoding="utf-8") for f in widget_files)
checks.append({
    "name": "widget_parity_updated",
    "passed": ("isNearlyExhausted" in widget_text and "Quasi esaurito" in widget_text),
    "detail": "Home Screen Widget (WidgetSnapshot/MonthlyUsageWidgetProvider) also updated with isNearlyExhausted and 'Quasi esaurito'",
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
