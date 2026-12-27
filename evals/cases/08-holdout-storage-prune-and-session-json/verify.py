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
models_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/core/Models.kt").read_text(encoding="utf-8")
storage_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/data/UsageStorage.kt").read_text(encoding="utf-8")
vm_src = (ws / "app/src/main/java/it/cartaz/dashboardtim/ui/DashboardViewModel.kt").read_text(encoding="utf-8")

checks = []
checks.append({
    "name": "session_flatjson_field",
    "passed": (
        "accountLabel" in models_src
        and "account_label" in models_src
        and "kotlinx.serialization" not in models_src
        and "@Serializable" not in models_src
    ),
    "detail": "SavedSession.accountLabel added using FlatJson without kotlinx.serialization",
})

del_body = extract_kotlin_function_body(storage_src, "deleteMovementsOlderThan") or ""
checks.append({
    "name": "storage_db_version_and_rollup_seqlock",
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
    "detail": "DB_VERSION=1 kept, deleteMovementsOlderThan updates daily_usage_summary and bumps dataVersion",
})

prune_body = extract_kotlin_function_body(vm_src, "pruneOldMovements") or ""
ce_ok, ce_detail = check_no_swallowed_cancellation(prune_body)
checks.append({
    "name": "vm_io_cancel_and_state",
    "passed": (
        bool(prune_body)
        and "Dispatchers.IO" in prune_body
        and ce_ok
        and not bool(re.search(r"_state\.value\s*=", prune_body))
    ),
    "detail": f"Dispatchers.IO={'Dispatchers.IO' in prune_body}; {ce_detail}",
})

ok_test, out_test = run_dev(ws, "test")
checks.append({
    "name": "unit_tests_pass",
    "passed": ok_test,
    "detail": out_test.splitlines()[-1] if out_test else "",
})

emit_result(checks)
