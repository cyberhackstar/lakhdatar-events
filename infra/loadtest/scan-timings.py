"""Run on the staging VM. Only aggregate durations leave the host."""
import json
import math
import subprocess
import sys


def summarize(lines, event):
    timings = {"edge": [], "upstream": []}
    for line in lines:
        try:
            row = json.loads(line)
            if not isinstance(row, dict) or row.get("method") != "POST" or row.get("uri") != "/api/v1/checkin/scan":
                continue
            if not str(row.get("correlation_id", "")).startswith(f"scan-{event}-"):
                continue
            for label, field in (("edge", "request_time"), ("upstream", "upstream_time")):
                try:
                    value = float(row.get(field)) * 1000
                    if math.isfinite(value) and value >= 0:
                        timings[label].append(value)
                except (TypeError, ValueError, OverflowError):
                    continue
        except (ValueError, UnicodeError):
            continue
    report = {}
    for label, values in timings.items():
        values.sort()
        report[label] = {"count": len(values)}
        if values:
            for p in (50, 95, 99):
                report[label][f"p{p}_ms"] = round(values[math.ceil(p * len(values) / 100) - 1], 2)
    return report


if __name__ == "__main__":
    with subprocess.Popen(["docker", "logs", "--since", "15m", "--tail", "50000",
                           "lakhdatar-staging-edge"], stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL) as logs:
        result = summarize(logs.stdout, sys.argv[1])
        if logs.wait() != 0:
            sys.exit("Staging edge timing data unavailable")
    print("SCAN_ORIGIN_TIMINGS", json.dumps(result))
