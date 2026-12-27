# Local mocks: Roku device-info HTTP (127.0.0.1), SSDP unicast responder, and N silent "dead hosts".
import asyncio, sys, json, time
cfg = json.loads(sys.argv[1])
# cfg: {"tvs":[{"port":18061,"http_delay":0,"ssdp_delay":0.05,"name":"Hisense A"}], "ssdp_port":19000, "dead_base":20000, "dead_n":253}
XML = "<?xml version='1.0'?><device-info><model-name>Hisense</model-name><friendly-device-name>{}</friendly-device-name></device-info>"
async def tv_http(tv):
    async def h(r, w):
        try:
            await r.readuntil(b"\r\n\r\n")
            await asyncio.sleep(tv.get("http_delay", 0))
            body = XML.format(tv["name"]).encode()
            w.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nConnection: close\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            await w.drain()
        except Exception: pass
        finally: w.close()
    await asyncio.start_server(h, "127.0.0.1", tv["port"])
class SSDP(asyncio.DatagramProtocol):
    def connection_made(self, t): self.t = t
    def datagram_received(self, data, addr):
        for tv in cfg["tvs"]:
            if tv.get("ssdp_delay") is None: continue
            msg = ("HTTP/1.1 200 OK\r\nST: roku:ecp\r\nLOCATION: http://127.0.0.1:%d/\r\nUSN: uuid:roku:ecp:%d\r\n\r\n" % (tv["port"], tv["port"])).encode()
            asyncio.get_running_loop().call_later(tv["ssdp_delay"], self.t.sendto, msg, addr)
async def dead(port):
    async def h(r, w):
        await asyncio.sleep(3600)
    await asyncio.start_server(h, "127.0.0.1", port, backlog=64)
async def main():
    for tv in cfg["tvs"]: await tv_http(tv)
    await asyncio.get_running_loop().create_datagram_endpoint(SSDP, local_addr=("127.0.0.1", cfg["ssdp_port"]))
    for i in range(cfg["dead_n"]): await dead(cfg["dead_base"] + i)
    print("ready", flush=True)
    await asyncio.sleep(3600)
asyncio.run(main())
