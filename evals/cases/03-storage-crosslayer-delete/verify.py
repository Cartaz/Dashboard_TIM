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
storage_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/data/UsageStorage.kt").read_text(encoding="utf-8")
vm_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/ui/DashboardViewModel.kt").read_text(encoding="utf-8")

del_body = extract_kotlin_function_body(storage_src, "deleteDayMovements") or ""
vm_body = extract_kotlin_function_body(vm_src, "removeDayFromArchive") or ""

checks = []
checks.append({
    "name": "storage_rollup_and_seqlock",
    "passed": (
        bool(re.search(r"\bDB_VERSION\s*=\s*1\b", storage_src))
        and bool(del_body)
        and "daily_usage_summary" in del_body
        and (
            "runNonExclusiveWriteTx" in del_body
            or "invalidateArchiveMetaExclusiveLocked" in del_body
            or "dataVersionCounter" in del_body
        )
    ),
    "detail": f"DB_VERSION=1, rollup={'daily_usage_summary' in del_body}, tx/seqlock={('runNonExclusiveWriteTx' in del_body or 'invalidateArchiveMetaExclusiveLocked' in del_body)}",
})

ce_ok, ce_detail = check_no_swallowed_cancellation(vm_body)
checks.append({
    "name": "vm_io_and_cancel_safety",
    "passed": bool(vm_body) and "Dispatchers.IO" in vm_body and ce_ok,
    "detail": f"Dispatchers.IO={'Dispatchers.IO' in vm_body}; {ce_detail}",
})

# Must refresh widget (either directly via MonthlyUsageWidgetProvider.refreshAll or via refreshFromStorage(updateWidgets=true))
refreshes_widget = (
    "MonthlyUsageWidgetProvider.refreshAll" in vm_body
    or bool(re.search(r"refreshFromStorage\s*\(\s*\)", vm_body))
    or bool(re.search(r"refreshFromStorage\s*\([^)]*updateWidgets\s*=\s*true", vm_body))
    or bool(re.search(r"refreshFromStorage\s*\(\s*true\s*\)", vm_body))
)
checks.append({
    "name": "vm_refreshes_widget",
    "passed": bool(vm_body) and refreshes_widget,
    "detail": f"removeDayFromArchive refreshes widget (refreshes_widget={refreshes_widget})",
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
