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
src = (ws / "app/src/main/java/it/cartaz/dashboardtim/ui/DashboardViewModel.kt").read_text(encoding="utf-8")
body = extract_kotlin_function_body(src, "loadLatestRenewalBanner") or ""

checks = []
checks.append({
    "name": "field_and_method_defined",
    "passed": ("renewalBanner" in src and bool(body)),
    "detail": "DashboardUiState.renewalBanner and loadLatestRenewalBanner defined",
})

uses_io = "Dispatchers.IO" in body
checks.append({
    "name": "io_off_main_thread",
    "passed": bool(body) and uses_io,
    "detail": "Uses Dispatchers.IO for KeyStore/SQLite reads",
})

ce_ok, ce_detail = check_no_swallowed_cancellation(body)
checks.append({
    "name": "rethrows_cancellation_exception",
    "passed": bool(body) and ce_ok,
    "detail": ce_detail,
})

uses_update = "_state.update" in body
assigns_value = bool(re.search(r"_state\.value\s*=", body))
checks.append({
    "name": "uses_state_update",
    "passed": bool(body) and uses_update and not assigns_value,
    "detail": f"_state.update={uses_update}, direct _state.value=={assigns_value}",
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
