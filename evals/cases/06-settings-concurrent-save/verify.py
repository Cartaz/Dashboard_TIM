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
body = extract_kotlin_function_body(vm_src, "updateAutoSyncInterval") or ""

checks = []
checks.append({
    "name": "method_defined",
    "passed": bool(body) and "autoSyncIntervalHours" in body,
    "detail": "updateAutoSyncInterval defined",
})

# Must run settingsStore.load() + save() off Main Thread with NonCancellable
uses_io_nc = ("Dispatchers.IO" in body and "NonCancellable" in body)
checks.append({
    "name": "io_and_noncancellable",
    "passed": bool(body) and uses_io_nc,
    "detail": f"Uses Dispatchers.IO + NonCancellable: io={'Dispatchers.IO' in body}, nc={'NonCancellable' in body}",
})

# Must reload fresh settings from settingsStore.load() instead of blindly overwriting with stale _state.value.settings
reloads_fresh = "settingsStore.load()" in body
checks.append({
    "name": "reloads_fresh_settings",
    "passed": bool(body) and reloads_fresh,
    "detail": f"Reloads fresh settingsStore.load() before mutating single field (reloads={reloads_fresh})",
})

ce_ok, ce_detail = check_no_swallowed_cancellation(body)
checks.append({
    "name": "rethrows_cancellation_exception",
    "passed": bool(body) and ce_ok,
    "detail": ce_detail,
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
