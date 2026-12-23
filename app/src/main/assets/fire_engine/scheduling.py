"""Recurring-schedule next-run calculation (pure)."""
import re
import time

from .yaml_config import _clamp_int


def schedule_next_run(schedule, after=None):
    """Next epoch run time for an interval or daily schedule."""
    after = int(after if after is not None else time.time())
    daily = str(schedule.get("dailyTime", "") or "")
    match = re.match(r"^([01]\d|2[0-3]):([0-5]\d)$", daily)
    if match:
        local = time.localtime(after)
        candidate = time.mktime((
            local.tm_year, local.tm_mon, local.tm_mday,
            int(match.group(1)), int(match.group(2)), 0,
            0, 0, -1))
        if candidate <= after:
            candidate += 86400
        return int(candidate)
    interval = _clamp_int(schedule.get("intervalMinutes"), 60, 5, 10080)
    return after + interval * 60
