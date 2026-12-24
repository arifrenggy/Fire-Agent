"""Recurring/one-shot schedule next-run calculation (pure)."""
import re
import time
from datetime import datetime

from .yaml_config import _clamp_int

_CRON_PART = re.compile(
    r"^(\*|\d+)(?:-(\d+))?(?:/(\d+))?$")


def _cron_values(spec, lo, hi, normalize=None):
    values = set()
    for part in str(spec).split(","):
        part = part.strip()
        match = _CRON_PART.match(part)
        if not match:
            return None
        first = match.group(1)
        last = match.group(2)
        step = int(match.group(3) or 1)
        start = lo if first == "*" else int(first)
        end = hi if first == "*" else (int(last) if last else int(first))
        if step < 1 or not (lo <= start <= hi) or not (lo <= end <= hi):
            return None
        values.update(range(start, end + 1, step))
    if normalize:
        values = {normalize(value) for value in values}
    return values


def _cron_fields(expression):
    parts = str(expression or "").split()
    if len(parts) != 5:
        return None
    minute = _cron_values(parts[0], 0, 59)
    hour = _cron_values(parts[1], 0, 23)
    day = _cron_values(parts[2], 1, 31)
    month = _cron_values(parts[3], 1, 12)
    weekday = _cron_values(parts[4], 0, 7, lambda v: 0 if v == 7 else v)
    if None in (minute, hour, day, month, weekday):
        return None
    return {
        "minute": minute, "hour": hour, "day": day, "month": month,
        "weekday": weekday,
        "dom_restricted": parts[2] != "*",
        "dow_restricted": parts[4] != "*",
    }


def _cron_matches(fields, moment):
    if (moment.tm_min not in fields["minute"]
            or moment.tm_hour not in fields["hour"]
            or (moment.tm_mon + 1) not in fields["month"]):
        return False
    day_ok = (moment.tm_mday in fields["day"])
    # Python strftime weekday: Monday=0..Sunday=6; cron: Sunday=0..Saturday=6
    dow_ok = ((moment.tm_wday + 1) % 7) in fields["weekday"]
    if fields["dom_restricted"] and fields["dow_restricted"]:
        return day_ok or dow_ok
    if fields["dom_restricted"]:
        return day_ok
    if fields["dow_restricted"]:
        return dow_ok
    return True


def cron_next(expression, after=None):
    """Next epoch time for a 5-field cron expression, or None."""
    after = int(after if after is not None else time.time())
    fields = _cron_fields(expression)
    if fields is None:
        return None
    current = after + 60
    for _ in range(60 * 24 * 400):
        moment = time.localtime(current)
        if _cron_matches(fields, moment):
            return current
        current += 60
    return None


def _parse_run_at(value):
    text = str(value or "").strip()
    if not text:
        return None
    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError:
        for fmt in ("%Y-%m-%d %H:%M", "%Y-%m-%dT%H:%M",
                    "%Y-%m-%d"):
            try:
                parsed = datetime.strptime(text, fmt)
                break
            except ValueError:
                continue
        else:
            return None
    if parsed.tzinfo is None:
        pass
    return int(parsed.timestamp())


def schedule_next_run(schedule, after=None):
    """Next epoch run time for a cron, one-shot, daily, or interval schedule."""
    after = int(after if after is not None else time.time())
    run_at = _parse_run_at(schedule.get("runAt"))
    if run_at:
        return run_at if run_at > after else after + 60
    cron = str(schedule.get("cron") or "").strip()
    if cron:
        return cron_next(cron, after) or after + 3600
    daily = str(schedule.get("dailyTime", "") or "").strip()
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