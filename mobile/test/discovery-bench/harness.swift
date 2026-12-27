// Timing harness: origin/main RokuDiscoverPlugin.scan() vs the proposed version.
// Same primitives as the app (SSDP recv loop w/ 300 ms SO_RCVTIMEO, 48-wide URLSession subnet scan,
// fetchName with timeout+0.3 wait); only the target addresses point at local mocks.
import Foundation
#if canImport(Darwin)
import Darwin
#endif

let args = CommandLine.arguments
let mode = args[1]                       // old | new
let ssdpPort = UInt16(args[2])!          // mock SSDP responder (stands in for 239.255.255.250:1900)
let deadBase = Int(args[3])!             // first silent port
let tvSpec = args[4]                     // "idx:port,idx:port" subnet index -> live TV port
let quiet = Double(ProcessInfo.processInfo.environment["QUIET"] ?? "0.5")!
let minWait = Double(ProcessInfo.processInfo.environment["MINWAIT"] ?? "0.6")!
var hostFor: [Int: String] = [:]
for n in 1..<255 { hostFor[n] = "127.0.0.1:\(deadBase + n - 1)" }
for p in tvSpec.split(separator: ",") where !p.isEmpty {
    let kv = p.split(separator: ":"); hostFor[Int(kv[0])!] = "127.0.0.1:\(kv[1])"
}

func fetchName(ip: String, timeout: TimeInterval = 0.6) -> String? {
    guard let url = URL(string: "http://\(ip)/query/device-info") else { return nil }
    var request = URLRequest(url: url, timeoutInterval: timeout)
    request.httpMethod = "GET"; request.cachePolicy = .reloadIgnoringLocalCacheData
    let sem = DispatchSemaphore(value: 0)
    var result: String?
    URLSession.shared.dataTask(with: request) { data, response, _ in
        defer { sem.signal() }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200, let data = data,
              let text = String(data: data, encoding: .utf8), text.contains("device-info") else { return }
        if let r = text.range(of: "<friendly-device-name>([^<]+)", options: .regularExpression) {
            result = String(text[r].dropFirst("<friendly-device-name>".count))
        } else { result = "Roku TV" }
    }.resume()
    _ = sem.wait(timeout: .now() + timeout + 0.3)
    return result
}

/// settle(found, lastNewAt): when it first says yes, onSettled gets the TVs so far (new version);
/// listening still runs to the deadline. Old passes nil.
func ssdpDiscover(timeout: TimeInterval, settle: (([[String: String]], Date) -> Bool)? = nil,
                  onSettled: (([[String: String]]) -> Void)? = nil) -> [[String: String]] {
    var found: [[String: String]] = []; var seen = Set<String>()
    let sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP); guard sock >= 0 else { return [] }
    defer { close(sock) }
    var tv = timeval(tv_sec: 0, tv_usec: settle == nil ? 300_000 : 100_000)
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout.size(ofValue: tv)))
    let msearch = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: roku:ecp\r\n\r\n"
    func sendMSearch() {
        var addr = sockaddr_in(); addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET); addr.sin_port = ssdpPort.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        msearch.withCString { ptr in withUnsafePointer(to: &addr) { ap in ap.withMemoryRebound(to: sockaddr.self, capacity: 1) { sap in
            _ = sendto(sock, ptr, strlen(ptr), 0, sap, socklen_t(MemoryLayout<sockaddr_in>.size)) } } }
    }
    for _ in 0..<3 { sendMSearch(); usleep(60_000) }
    let deadline = Date().addingTimeInterval(timeout)
    var nextResend = Date().addingTimeInterval(1.0)
    var lastNew = Date()
    var didSettle = false
    var buf = [UInt8](repeating: 0, count: 16384)
    while Date() < deadline {
        if !didSettle, let settle, settle(found, lastNew) { didSettle = true; onSettled?(found) }
        if Date() >= nextResend { sendMSearch(); nextResend = Date().addingTimeInterval(1.0) }
        let n = recv(sock, &buf, buf.count, 0)
        if n <= 0 { continue }
        let text = String(bytes: buf[0..<Int(n)], encoding: .utf8) ?? ""
        guard let r = text.range(of: "127\\.0\\.0\\.1:[0-9]+", options: .regularExpression) else { continue }
        let ip = String(text[r]); guard !seen.contains(ip) else { continue }
        seen.insert(ip); lastNew = Date()
        found.append(["ip": ip, "name": "Roku TV", "via": "ssdp"])
    }
    return found
}

func subnetScan(timeoutPerHost: TimeInterval) -> [[String: String]] {
    var found: [[String: String]] = []; let lock = NSLock()
    var order: [Int] = [100, 101, 102, 103, 150, 151, 152, 153, 154, 155, 160, 10, 11, 20, 50, 2, 3, 4, 5, 1, 254, 200, 110, 120]
    for i in 1..<255 where !order.contains(i) { order.append(i) }
    let group = DispatchGroup()
    let queue = DispatchQueue(label: "roku.http.scan", attributes: .concurrent)
    let sem = DispatchSemaphore(value: 48)
    for n in order {
        group.enter(); sem.wait()
        queue.async {
            defer { sem.signal(); group.leave() }
            let ip = hostFor[n]!
            if let name = fetchName(ip: ip, timeout: timeoutPerHost) {
                lock.lock(); found.append(["ip": ip, "name": name, "via": "http"]); lock.unlock()
            }
        }
    }
    _ = group.wait(timeout: .now() + 12)
    return found
}

// ---- origin/main scan(): SSDP (fixed 3.5 s) THEN subnet THEN a name fetch per TV, one by one.
func scanOld() -> [[String: String]] {
    var byIp: [String: [String: String]] = [:]
    for item in ssdpDiscover(timeout: 3.5) { if let ip = item["ip"] { byIp[ip] = item } }
    for item in subnetScan(timeoutPerHost: 0.35) { if let ip = item["ip"], byIp[ip] == nil { byIp[ip] = item } }
    var tvs = Array(byIp.values).map { item -> [String: String] in
        var copy = item
        if let name = fetchName(ip: copy["ip"] ?? "", timeout: 0.7) { copy["name"] = name }
        return copy
    }
    tvs.sort { ($0["ip"] ?? "") < ($1["ip"] ?? "") }
    return tvs
}

// ---- proposed scan() (mirrors RokuDiscoverPlugin.scan in this PR): SSDP and the sweep run at the same time.
// Resolve once SSDP has answered and gone quiet (no new TV for `quiet` s, at least `minWait` s in);
// keep listening + sweeping in the background and report later TVs as "tvFound" events.
// If SSDP stays silent (multicast blocked), wait for the sweep. Names only for SSDP hits, all at once.
func merge(_ a: [[String: String]], _ b: [[String: String]]) -> [[String: String]] {
    var byIp: [String: [String: String]] = [:]
    for i in a { byIp[i["ip"]!] = i }
    for i in b where byIp[i["ip"]!] == nil { byIp[i["ip"]!] = i }
    return Array(byIp.values)
}
func withNames(_ found: [[String: String]]) -> [[String: String]] {
    let lock = NSLock(); var tvs = found
    DispatchQueue.concurrentPerform(iterations: found.count) { i in
        let name: String? = found[i]["via"] == "http" ? nil : fetchName(ip: found[i]["ip"]!, timeout: 0.7)
        lock.lock(); if let name { tvs[i]["name"] = name }; lock.unlock()
    }
    return tvs.sorted { $0["ip"]! < $1["ip"]! }
}
func label(_ tvs: [[String: String]]) -> String { tvs.map { "\($0["ip"]!.split(separator: ":").last!)=\($0["name"]!)" }.joined(separator: ",") }
func scanNew(t0: Date) -> [[String: String]] {
    let start = Date(), lock = NSLock()
    var swept: [[String: String]] = [], ssdpAll: [[String: String]] = [], early: [[String: String]]?, sweepFinished = false
    let sweepDone = DispatchSemaphore(value: 0), ssdpDone = DispatchSemaphore(value: 0), settled = DispatchSemaphore(value: 0)
    DispatchQueue.global().async {
        let items = subnetScan(timeoutPerHost: 0.35)
        lock.lock(); swept = items; sweepFinished = true; lock.unlock(); sweepDone.signal()
    }
    DispatchQueue.global().async {
        let all = ssdpDiscover(timeout: 3.5, settle: { found, lastNew in
            !found.isEmpty && Date().timeIntervalSince(lastNew) >= quiet && Date().timeIntervalSince(start) >= minWait
        }, onSettled: { found in lock.lock(); early = found; lock.unlock(); settled.signal() })
        lock.lock(); ssdpAll = all; lock.unlock(); ssdpDone.signal(); settled.signal()
    }
    settled.wait()
    lock.lock(); let quickHits = early ?? []; lock.unlock()
    var first: [[String: String]]
    if quickHits.isEmpty { ssdpDone.wait(); sweepDone.wait(); lock.lock(); first = merge(ssdpAll, swept); lock.unlock() }
    else { lock.lock(); first = merge(quickHits, sweepFinished ? swept : []); lock.unlock() }
    let tvs = withNames(first)
    print(String(format: "new %.2fs %@", Date().timeIntervalSince(t0), label(tvs)))   // = call.resolve
    if !quickHits.isEmpty {
        ssdpDone.wait(); sweepDone.wait()
        let known = Set(tvs.map { $0["ip"]! })
        lock.lock(); let all = merge(ssdpAll, swept); lock.unlock()
        for tv in withNames(all.filter { !known.contains($0["ip"]!) }) {
            print(String(format: "    +tvFound event at %.2fs %@", Date().timeIntervalSince(t0), label([tv])))
        }
    }
    return tvs
}

let t0 = Date()
if mode == "old" {
    let tvs = scanOld()
    print(String(format: "old %.2fs %@", Date().timeIntervalSince(t0), label(tvs)))
} else {
    _ = scanNew(t0: t0)
}
