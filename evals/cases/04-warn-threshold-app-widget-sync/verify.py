#!/usr/bin/env python3
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from verify_common import check_unit_tests, emit_result, read_kt_tree

ws = Path(sys.argv[1])
neu = (ws / "app/src/main/java/it/cartaz/dashboardtim/ui/components/NeuComponents.kt").read_text(encoding="utf-8")
wgr = (ws / "app/src/main/java/it/cartaz/dashboardtim/widget/WidgetGraphicsRenderer.kt").read_text(encoding="utf-8")
mwp = (ws / "app/src/main/java/it/cartaz/dashboardtim/widget/MonthlyUsageWidgetProvider.kt").read_text(encoding="utf-8")

all_kt = read_kt_tree(ws, "app/src/main/java")
const_names = re.findall(r"\b(?:const\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*(?:Float|Double|Int)\s*)?=\s*20(?:\.0)?[fF]?\b", all_kt)
const_alt = "|".join(re.escape(c) for c in const_names)


def matches_20_threshold(src: str, lhs: str) -> bool:
    # Must NOT still compare against 15
    if re.search(rf"\b{lhs}\s*<=\s*15(?:\.0)?[fF]?\b", src):
        return False
    # Must compare against literal 20/20f/20.0 OR a constant defined equal to 20
    if re.search(rf"\b{lhs}\s*<=\s*20(?:\.0)?[fF]?\b", src):
        return True
    if const_alt and re.search(rf"\b{lhs}\s*<=\s*(?:[A-Za-z0-9_]+\.)?(?:{const_alt})(?:\.to(?:Float|Double)\(\))?\b", src):
        return True
    return False


checks = [
    {"name": "app_gauge_updated_to_20", "passed": matches_20_threshold(neu, "animatedFill"), "detail": "NeuComponents.kt threshold changed 15 -> 20"},
    {"name": "widget_renderer_updated_to_20", "passed": matches_20_threshold(wgr, "fillPct"), "detail": "WidgetGraphicsRenderer.kt threshold changed 15 -> 20"},
    {"name": "widget_provider_text_updated_to_20", "passed": matches_20_threshold(mwp, r"(?:snapshot\.)?remainingPercent"), "detail": "MonthlyUsageWidgetProvider.kt remainingPercent <= 20"},
]

checks.append(check_unit_tests(ws))

emit_result(checks)
