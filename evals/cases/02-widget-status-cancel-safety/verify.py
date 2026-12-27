#!/usr/bin/env python3
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from verify_common import (
    check_no_swallowed_cancellation,
    emit_result,
    extract_kotlin_function_body,
    run_dev,
)

ws = Path(sys.argv[1])
vm_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/ui/DashboardViewModel.kt").read_text(encoding="utf-8")
body = extract_kotlin_function_body(vm_src, "checkConnectionAndNotify") or ""

checks = []
checks.append({
    "name": "method_defined",
    "passed": bool(body) and "checkMyTimReachable" in body,
    "detail": "checkConnectionAndNotify calls checkMyTimReachable",
})

checks.append({
    "name": "io_off_main_thread",
    "passed": bool(body) and "Dispatchers.IO" in body,
    "detail": "Runs network check off Main Thread via Dispatchers.IO",
})

ce_ok, ce_detail = check_no_swallowed_cancellation(body)
checks.append({
    "name": "rethrows_cancellation_exception",
    "passed": bool(body) and ce_ok,
    "detail": ce_detail,
})

# Must clear isSyncing=false in finally (or in both CancellationException and error/success paths) with NonCancellable or finally block
clears_syncing = bool(re.search(r"widgetStatus\.isSyncing\s*=\s*false", body))
has_finally_or_ce_clear = (
    ("finally" in body and clears_syncing)
    or (
        re.search(r"catch\s*\([^)]*CancellationException", body) is not None
        and body.count("widgetStatus.isSyncing = false") >= 2
    )
)
checks.append({
    "name": "clears_widget_syncing_on_all_exits",
    "passed": bool(body) and has_finally_or_ce_clear,
    "detail": f"clears isSyncing=false safely in finally/cancellation (finally={'finally' in body}, clears={clears_syncing})",
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
