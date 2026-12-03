"""
Writes or reads numbered records through the coordinator, for the M5 checks. Runs on the bench client (python3, no
packages needed). The coordinator's address comes from MARGOSHA_URL, which the bench client's setup writes.

    python3 keys.py write 20000          writes checks-0 ... checks-19999 into the table m5keys
    python3 keys.py read 20000           reads them once and counts the answers
    python3 keys.py read 20000 --during-migration
                                         waits until a migration starts (up to an hour), then reads them again and
                                         again until it ends, one line per pass

Every pass prints: the time (UTC), how many records answered 200, how many 404 (not found) and how many other errors.
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

URL = os.environ["MARGOSHA_URL"]
TABLE = "m5keys"
THREADS = 8


def call(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(URL + path, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, b""
    except OSError:
        return 0, b""


def write(count):
    status, _ = call("POST", "/tables", {"name": TABLE, "partitionKey": "id"})
    print(f"register {TABLE}: {status} (409 means it is already there)", flush=True)
    keys = [f"checks-{number}" for number in range(count)]
    answers = []
    with ThreadPoolExecutor(THREADS) as pool:
        for answer in pool.map(lambda key: call("POST", f"/tables/{TABLE}/records", {"id": key, "note": "m5"})[0], keys):
            answers.append(answer)
            if len(answers) % 2000 == 0:
                print(f"{datetime.now(timezone.utc):%H:%M:%S} {len(answers)} of {count} sent", flush=True)
    print(f"written: {answers.count(201)}, already there: {answers.count(409)}, other: {len(answers) - answers.count(201) - answers.count(409)}")


def read_once(count, progress=False):
    keys = [f"checks-{number}" for number in range(count)]
    answers = []
    with ThreadPoolExecutor(THREADS) as pool:
        for answer in pool.map(lambda key: call("GET", f"/tables/{TABLE}/records/{key}")[0], keys):
            answers.append(answer)
            if progress and len(answers) % 5000 == 0:
                print(f"{datetime.now(timezone.utc):%H:%M:%S} {len(answers)} of {count} read", flush=True)
    found, missing = answers.count(200), answers.count(404)
    print(f"{datetime.now(timezone.utc):%H:%M:%S} found {found}, not found {missing}, other errors {len(answers) - found - missing}",
          flush=True)
    return missing


def migration_running():
    status, body = call("GET", "/migration")
    return status == 200 and json.loads(body).get("running") is True


def main():
    mode, count = sys.argv[1], int(sys.argv[2])
    if mode == "write":
        write(count)
        return
    if "--during-migration" not in sys.argv:
        read_once(count, progress=True)
        return
    print(f"{datetime.now(timezone.utc):%H:%M:%S} waiting for a migration to start (up to an hour)", flush=True)
    waited = 0
    while not migration_running():
        if waited >= 3600:
            print("no migration started within an hour")
            return
        time.sleep(2)
        waited += 2
    print(f"{datetime.now(timezone.utc):%H:%M:%S} the migration runs, reading", flush=True)
    passes = 0
    missing = 0
    while True:
        running = migration_running()
        missing += read_once(count)
        passes += 1
        if not running:
            break
        time.sleep(1)
    print(f"{passes} passes, not found in all passes: {missing}")


if __name__ == "__main__":
    main()
