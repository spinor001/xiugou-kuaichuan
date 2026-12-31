"""Choose a responsive IPv4 DHT router before handing a magnet to aria2."""
import os
import queue
import secrets
import socket
import sys
import threading

ROUTERS = ("router.bittorrent.com:6881", "router.utorrent.com:6881",
           "dht.transmissionbt.com:6881", "dht.libtorrent.org:25401")
TRACKERS = ("https://tracker.nekomi.cn/announce", "https://t1.hloli.org/announce",
            "https://tracker.aburaya.live/announce")


def ping(endpoint, responses):
    # A BEP 5 ping carries a temporary node ID, never a torrent's info hash.
    host, port = endpoint.rsplit(":", 1)
    transaction = b"1:t4:" + secrets.token_bytes(4)
    message = b"d1:ad2:id20:" + secrets.token_bytes(20) + b"e1:q4:ping" + transaction + b"1:y1:qe"
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(2)
            sock.connect((host, int(port)))
            sock.send(message)
            reply = sock.recv(2048)
            if transaction in reply and b"1:y1:r" in reply and b"2:id20:" in reply:
                responses.put(endpoint)
    except OSError:
        pass


def choose(routers):
    responses = queue.Queue()
    for endpoint in routers:
        threading.Thread(target=ping, args=(endpoint, responses), daemon=True).start()
    try:
        return responses.get(timeout=2.5)
    except queue.Empty:
        return None


if __name__ == "__main__":
    # Run separately so a DNS stall never holds up the UI, queue or pause button.
    _, routers, engine, *args = sys.argv
    choices = routers.split(",")
    endpoint = choose(choices)
    print("DOG_DHT " + ("ok" if endpoint else "timeout"), flush=True)
    # A failed probe does not rule out delayed responses or cached routing entries.
    router = endpoint or secrets.choice(choices)
    os.execv(engine, [engine, "--dht-entry-point=" + router, *args])
