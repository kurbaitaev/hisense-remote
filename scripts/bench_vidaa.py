"""VIDAA (Hisense MQTT) server bench against a local mock broker on 127.0.0.1 only.
Run from a repo root: PYTHONPATH=. python bench_vidaa.py
1) /api/connect to a TV that opens TCP but never acks MQTT: paho threads left behind.
2) While /api/state or /api/volume waits on a silent TV (5 s timeout), how long an
   unrelated request (/api/agent/status) waits."""
import asyncio, time, threading, socket, collections, os, statistics as st
import httpx
import server.main as M, server.tv_client as T
mode = {"ack": False, "answer": False}; n = collections.Counter()
def serve(s):
    while True:
        c, _ = s.accept(); n["accepted"] += 1
        def h(c):
            try:
                while True:
                    d = c.recv(4096)
                    if not d: return
                    if mode["ack"]:
                        if d[0] >> 4 == 1: c.sendall(b"\x20\x02\x00\x00")          # CONNACK
                        if d[0] >> 4 == 8: c.sendall(b"\x90\x03" + d[2:4] + b"\x00")  # SUBACK
                        if d[0] >> 4 == 12: c.sendall(b"\xd0\x00")                  # PINGRESP
            except OSError: pass
        threading.Thread(target=h, args=(c,), daemon=True).start()
s = socket.socket(); s.bind(("127.0.0.1", 0)); s.listen(50); T.MQTT_PORT = s.getsockname()[1]
threading.Thread(target=serve, args=(s,), daemon=True).start()
paho = lambda: sum(t.name.startswith("paho") for t in threading.enumerate())
_Orig = M.VidaaTvClient
M.VidaaTvClient = lambda host, use_ssl=True: _Orig(host, use_ssl=False, timeout=1.0)
async def detect(req): return {"host": "127.0.0.1", "platform": "vidaa", "use_ssl": False}
M.detect_tv = detect
M.save_config = lambda data: None
async def main():
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=M.app), base_url="http://t", timeout=60) as cl:
        before = paho()
        for i in range(3):
            r = await cl.post("/api/connect", json={"host": "127.0.0.1"})
            print("connect to silent TV ->", r.status_code)
        await asyncio.sleep(2)
        print("paho threads left after 3 failed connects:", paho() - before)
        mode["ack"] = True
        v = _Orig("127.0.0.1", use_ssl=False); v.connect()          # 5 s reply timeout, TV never answers
        M.vidaa_client = v; M.config.update(host="127.0.0.1", platform="vidaa")
        for path in ("/api/state", "/api/volume"):
            waits = []
            for i in range(3):
                a = time.perf_counter()
                async def other():
                    await asyncio.sleep(0.05); await cl.get("/api/agent/status"); return time.perf_counter() - a - 0.05  # from when it was due to start
                r, o = await asyncio.gather(cl.get(path), other())
                waits.append(o)
            print(f"{path}: {r.status_code} took {time.perf_counter()-a:.2f}s; unrelated request waited median {st.median(waits)*1000:.0f} ms")
asyncio.run(main()); os._exit(0)
