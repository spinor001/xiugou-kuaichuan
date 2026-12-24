"""Use the running local service and report one new task's speed."""
import json
import os
import re
import sys
import time
import urllib.request

base = "http://127.0.0.1:" + os.getenv("DOG_PORT", "17668")
with urllib.request.urlopen(base + "/") as response:
    token = re.search(r"'X-Token':'(\w+)'", response.read().decode())[1]


def api(**data):
    req = urllib.request.Request(base + "/api", json.dumps(data).encode(), {"X-Token": token})
    with urllib.request.urlopen(req) as response:
        return json.load(response)


count = int(sys.argv[2]) if len(sys.argv) > 2 else 16
if count not in (1, 4, 8, 16, 32, 64, 128):
    sys.exit("Concurrency must be 1, 4, 8, 16, 32, 64 or 128")
job_id = api(op="add", urls=sys.argv[1], mode="auto", count=count)["ids"][0]
while True:
    job = next(j for j in api(op="list")["jobs"] if j["id"] == job_id)
    print(job["state"], job["done"], job["size"], job["peers"], job["speed"], flush=True)
    if job["state"] == "finished":
        print(f'{job["size"]} bytes, {job["elapsed"]:.3f} s, {job["size"]/job["elapsed"]/1e6:.3f} MB/s')
        if job["kind"] == "X":
            print(f'Transfer: {job["seconds"]:.3f} s, {job["size"]/job["seconds"]/1e6:.3f} MB/s')
        break
    if job["state"] in ("paused", "failed"):
        sys.exit(job["error"] or "Paused")
    time.sleep(1)
