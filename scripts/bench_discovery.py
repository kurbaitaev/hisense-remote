"""Times server discovery with a fake network (no packet leaves the machine).
Run from a repo root:  PYTHONPATH=. python bench_discovery.py
Fakes: SSDP socket (TV answers at 50 ms or never), mDNS (silent), ARP table (8 IPs),
probe_roku = dead host that waits out its timeout (or a live TV at one IP)."""
import asyncio, time, statistics as st, sys
import server.discovery as d, server.roku_ssdp as ss

class FakeSock:
    reply = False
    def __init__(s, *a): s.t = None; s.to = 0.4
    def setsockopt(s, *a): pass
    def settimeout(s, x): s.to = x
    def sendto(s, *a): s.t = s.t or time.monotonic()
    def recvfrom(s, n):
        if FakeSock.reply and not getattr(s, "done", 0):
            time.sleep(0.05); s.done = 1
            return (b"HTTP/1.1 200 OK\r\nLOCATION: http://10.9.9.9:8060/\r\n\r\n", ("10.9.9.9", 1900))
        time.sleep(s.to); raise TimeoutError
    def close(s): pass
class NS:
    socket = FakeSock; AF_INET = SOCK_DGRAM = IPPROTO_UDP = SOL_SOCKET = SO_REUSEADDR = IPPROTO_IP = IP_MULTICAST_TTL = 0
ss.socket = NS
class Z:
    def close(s): pass
class B:
    def __init__(s, *a): pass
    def cancel(s): pass
d.Zeroconf = Z; d.ServiceBrowser = B
local = [["10.9.9.2"]]
d._get_local_ips = lambda: local[0]
ss.ips_from_arp_table = lambda: ["10.9.9.%d" % i for i in range(3, 11)]
saved = [None]; d._load_saved_roku_host = lambda: saved[0]
live = [None]; calls = [0]
async def probe(h, timeout=3.0):
    calls[0] += 1
    if h == live[0]: await asyncio.sleep(0.02); return True
    await asyncio.sleep(timeout); return False
d.probe_roku = probe
async def desc(ip): return {"ip": ip}
d._describe_roku = desc

async def timed(name, fn, n=3):
    v = []; res = None
    for _ in range(n):
        calls[0] = 0; t = time.perf_counter(); res = await fn(); v.append(time.perf_counter() - t)
    found = res["tvs"] if isinstance(res, dict) else res
    print(f"{name:55s} median {st.median(v):6.2f}s  probes {calls[0]:5d}  found {[x['ip'] for x in found]}", flush=True)

async def main():
    roku = lambda: d.discover_tvs(platform="roku", timeout=4.0)          # /remote and /go
    FakeSock.reply = True
    await timed("TV answers SSDP (page load, no saved TV)", roku)
    FakeSock.reply = False
    await timed("No TV on the network (page load)", roku)
    live[0] = "10.9.9.77"
    await timed("Multicast blocked, TV only found by sweep", roku)
    live[0] = None
    saved[0] = "10.9.9.50"
    await timed("Saved TV off, no TV (/api/scan diagnostics)", lambda: d.discover_tvs_with_diagnostics(platform="roku", timeout=5.0))
    saved[0] = None
    local[0] = []
    await timed("Route detection failed (no local IP), no TV", roku, n=1)
asyncio.run(main())
