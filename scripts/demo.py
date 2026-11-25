#!/usr/bin/env python3
"""Run durable recovery against real JVM service and worker processes."""

import argparse
import contextlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import time
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parent.parent
FIXTURES = ROOT / "fixtures"
HTTP = build_opener(ProxyHandler({}))


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


class Demo:
    def __init__(self, binary, output):
        self.binary = binary
        self.out = output
        self.plan = load(FIXTURES / "demo-plan-v1.json")
        self.live = output / "live"
        self.clone = output / "restored"
        self.log = output / "process"
        self.log.mkdir()

    def cli(self, label, *args, expected=0):
        command = [self.binary, *map(str, args)]
        result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", timeout=40)
        (self.log / f"{label}.stdout").write_text(result.stdout, encoding="utf-8")
        (self.log / f"{label}.stderr").write_text(result.stderr, encoding="utf-8")
        require(result.returncode == expected, f"{label} exit {result.returncode}, expected {expected}: {result.stderr}")
        return [json.loads(line) for line in result.stdout.splitlines() if line]

    @contextlib.contextmanager
    def process(self, label, *args):
        command = [self.binary, *map(str, args)]
        with (self.log / f"{label}.stdout").open("w", encoding="utf-8") as out:
            with (self.log / f"{label}.stderr").open("w", encoding="utf-8") as err:
                task = subprocess.Popen(command, stdout=out, stderr=err)
                try:
                    yield task
                finally:
                    if task.poll() is None:
                        task.terminate()
                        try:
                            task.wait(8)
                        except subprocess.TimeoutExpired:
                            task.kill()
                            task.wait(5)

    @contextlib.contextmanager
    def server(self, label, home, *flags):
        with self.process(label, "serve", "--home", home, "--port", 0, *flags) as service:
            end = time.monotonic() + 10
            while time.monotonic() < end:
                require(service.poll() is None, f"{label} exited before readiness")
                raw = (self.log / f"{label}.stdout").read_text(encoding="utf-8")
                if raw.endswith("\n"):
                    url = json.loads(raw.splitlines()[0])["url"]
                    self.req(url, "/health")
                    yield url, service
                    return
                time.sleep(0.025)
            raise RuntimeError(f"{label} readiness timed out")

    def req(self, url, route, *, method="GET", body=None, params=None):
        if params:
            route += "?" + urlencode(params)
        headers = {"X-ClockHarbor-Control": "1"}
        payload = None
        if body is not None:
            payload = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        with HTTP.open(Request(url + route, data=payload, headers=headers, method=method), timeout=10) as response:
            return json.loads(response.read())

    def post(self, url, route, body=None, params=None):
        return self.req(url, route, method="POST", body=body, params=params)

    def interrupted(self, url, route, service, code, **kwargs):
        try:
            self.post(url, route, **kwargs)
        except (URLError, ConnectionError, OSError, EOFError) as error:
            (self.log / f"fault-{code}.stderr").write_text(repr(error) + "\n", encoding="utf-8")
        except Exception as error:
            if error.__class__.__name__ != "RemoteDisconnected":
                raise
        else:
            raise RuntimeError(f"{route} replied despite injected interruption")
        require(service.wait(10) == code, f"{route} process did not exit at its boundary")

    def seed(self, url):
        zones = {}
        for name in ["zone-west-a", "zone-west-b", "zone-east"]:
            source = FIXTURES / f"{name}-input.json"
            canonical = self.cli(f"normalize-{name}", "zone", "--file", source)[0]
            registered = self.post(url, "/v1/zones", canonical)
            require(registered == canonical, f"{name} normalized JSON did not round trip")
            save(self.out / f"{name}-v1.json", canonical)
            zones[name] = canonical
        for row in self.plan["schedules"]:
            self.publish(url, row, self.plan["start"], zones["zone-west-a"], 0)
        changed = next(row for row in self.plan["schedules"] if row["name"] == "fold-revised")
        self.publish(url, changed, self.plan["second_effective"], zones["zone-west-b"], 1)

    def publish(self, url, plan, at, zone, expected):
        late = plan.get("max_age_ms", 0)
        return self.post(url, "/v1/schedules", {
            "scheduleId": plan["name"], "expectedRevision": expected, "effectiveAt": at,
            "zoneId": zone["zoneId"], "zoneVersion": zone["version"], "zoneSha256": zone["sha256"],
            "cron": plan["cron"], "gapPolicy": plan["gap"], "foldPolicy": plan["fold"],
            "action": {"id": "record", "subject": plan["name"], "text": "fixture"},
            "retry": {"maxAttempts": 3, "delayMillis": 1000},
            "lateness": {"mode": "MAX_AGE" if late else "ALL", "maxAgeMillis": late},
        })

    def fold_oracle(self, url):
        first, until = self.plan["fold_window"]
        reports = {
            schedule: self.req(url, "/v1/preview", params={"schedule": schedule, "from": first, "until": until})
            for schedule in ("fold-steady", "fold-revised")
        }
        steady = [(r["dueUtc"], r["fold"], r["revision"]) for r in reports["fold-steady"]["rows"]]
        revised = [(r["dueUtc"], r["fold"], r["revision"]) for r in reports["fold-revised"]["rows"]]
        require(steady == [
            ("2024-11-03T05:30:00Z", 0, 1),
            ("2024-11-03T06:30:00Z", 1, 1),
        ], f"incorrect fold: {steady}")
        require(revised == [
            ("2024-11-03T05:30:00Z", 0, 1),
            ("2024-11-03T06:00:00Z", 0, 2),
        ], f"incorrect resolved UTC ownership: {revised}")
        save(self.out / "fold-preview.json", reports)

    def seed_and_stop_after_page(self):
        self.cli("init", "init", "--home", self.live, "--manual", self.plan["start"])
        with self.server("page-fault", self.live, "--halt-after-page") as (url, service):
            self.seed(url)
            self.fold_oracle(url)
            self.post(url, "/v1/advance", {"asOf": self.plan["first_sweep"]})
            self.interrupted(url, "/v1/tick", service, 71, params={"pageSize": 1, "pages": 1})

    def recover_page_and_stop_after_drain(self):
        with self.server("drain-fault", self.live, "--halt-after-drain") as (url, service):
            first = self.req(url, "/v1/status")
            require(first["window"]["rows"] == 1, "interrupted page must have persisted one row")
            self.post(url, "/v1/advance", {"asOf": self.plan["resumed_clock"]})
            progress = self.post(url, "/v1/tick", params={"pageSize": 1, "pages": 32})
            require(progress["window"]["asOf"] == self.plan["first_sweep"], "recovery changed frozen cutoff")
            require(progress["window"]["complete"], "open planner window did not finish")
            outcomes = self.req(url, "/v1/occurrences")["rows"]
            groups = {}
            for row in outcomes:
                groups.setdefault(row["state"], []).append(row)
            require(len(groups["SKIPPED_GAP"]) == 1 and len(groups["SKIPPED_LATE"]) == 3 and len(groups["READY"]) == 5,
                    "independent expected schedule counts do not match")
            tied = [row for row in groups["READY"] if row["scheduleId"] == "gap-shift"]
            require([row["nominalLocal"] for row in tied] == ["2024-03-10T02:30", "2024-03-10T03:30"]
                    and tied[0]["dueUtc"] == tied[1]["dueUtc"], "same-UTC gap candidate was lost")
            save(self.out / "resumed-occurrences.json", outcomes)

            normal = self.cli("worker-normal", "worker", "--home", self.live, "--name", "normal")[0]
            require(normal["status"] == "FIRED", "normal worker did not fire")
            self.cli("worker-abandoned", "worker", "--home", self.live, "--name", "abandoned",
                     "--fault", "AFTER_EFFECT", "--halt-after-process", expected=73)
            stale = self.req(url, "/v1/status")
            require(stale["activeClaims"] == 1 and stale["receiptsThrough"] == 1, "abandoned claim was not durable")
            self.interrupted(url, "/v1/drain", service, 72, body={"requestId": "demo-drain", "waitMillis": 100})

    def roundtrip(self):
        sample = self.out / "chronicle-v1.jsonl"
        copy = self.out / "roundtrip-v1.jsonl"
        directory = self.out / "fault-import"
        before = self.cli("before-export", "inspect", "--home", self.live)[0]
        require(before["drain"]["closed"] and before["activeClaims"] == 1, "drain commit did not survive process exit")
        self.cli("export", "export", "--home", self.live, "--file", sample)
        self.cli("import-fault", "restore", "--home", directory, "--file", sample, "--fault-before-publish", expected=1)
        require(not directory.exists(), "failed restore activated staged state")
        self.cli("restore", "restore", "--home", self.clone, "--file", sample)
        self.cli("re-export", "export", "--home", self.clone, "--file", copy)
        require(sample.read_bytes() == copy.read_bytes(), "real v1 restore is not byte-reproducible")
        blocked = self.cli("worker-blocked", "worker", "--home", self.clone, "--name", "blocked")[0]
        require(blocked["status"] == "idle", "closed drain allowed new claim")

    def resume_and_verify(self):
        with self.server("restored-service", self.clone) as (url, _):
            drain = self.post(url, "/v1/drain", {"requestId": "demo-drain", "waitMillis": 1000})
            require(drain["pending"] == 0 and drain["requestedEpoch"] == 1, "drain recovery did not close the witnessed attempt")
            recovered = self.req(url, "/v1/receipts")["rows"]
            require(len(recovered) == 2, "durable effect was not reconciled exactly once")
            resume = self.post(url, "/v1/resume", {"expectedEpoch": 1})
            require(resume == {"epoch": 2, "closed": False}, "unexpected resumed epoch")
            with self.process("worker-a", "worker", "--home", self.clone, "--name", "workerA", "--tasks", 2) as a:
                with self.process("worker-b", "worker", "--home", self.clone, "--name", "workerB", "--tasks", 2) as b:
                    require(a.wait(30) == 0 and b.wait(30) == 0, "split worker execution failed")
            receipt_page = self.req(url, "/v1/receipts", params={"limit": 2})
            rows = receipt_page["rows"]
            while receipt_page["more"]:
                receipt_page = self.req(url, "/v1/receipts", params={
                    "limit": 2, "after": receipt_page["next"], "through": receipt_page["through"],
                })
                rows.extend(receipt_page["rows"])
            require(len(rows) == 5 and len({row["receiptId"] for row in rows}) == 5, "execution receipts are not unique")
            require(rows[1] == recovered[1], "late evidence received a new ID or actual time")
            status = self.req(url, "/v1/status")
            require(status["counts"]["FIRED"] == 5 and status["counts"]["READY"] == 0 and status["activeClaims"] == 0,
                    "restored scheduler has residual work")

        effects = self.read_sql("effects.sqlite",
                                "SELECT occurrence_key,receipt_id,fired_at FROM effects ORDER BY occurrence_key")
        receipts = self.read_sql("journal.sqlite",
                                 "SELECT occurrence_key,receipt_id,fired_at FROM receipts ORDER BY occurrence_key")
        require(effects == receipts and len(effects) == 5, "effect ledger does not reconcile with journal")
        attempts = self.read_sql("journal.sqlite", "SELECT worker, count(*) FROM attempts GROUP BY worker ORDER BY worker")
        require({worker for worker, _ in attempts} == {"abandoned", "normal", "workerA", "workerB"}, "missing worker process")
        report = {"originalFaults": {"page": 71, "drain": 72, "worker": 73, "effectChild": 74},
                  "state": status, "receipts": rows, "journalEqualsEffects": effects == receipts, "attempts": attempts}
        save(self.out / "summary.json", report)
        print(json.dumps(report, ensure_ascii=False))

    def read_sql(self, name, query):
        with sqlite3.connect(f"file:{self.clone / name}?mode=ro", uri=True) as database:
            return database.execute(query).fetchall()

    def run(self):
        self.seed_and_stop_after_page()
        self.recover_page_and_stop_after_drain()
        self.roundtrip()
        self.resume_and_verify()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bin", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    output = args.out.resolve()
    output.mkdir(parents=True)
    Demo(args.bin.resolve(), output).run()


if __name__ == "__main__":
    main()
