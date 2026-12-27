package com.tvremote.free;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Same discovery path as open-source Roku remotes (SSDP roku:ecp + HTTP :8060).
 * MulticastLock required on Android (RoMote / matthewdowney pattern).
 */
@CapacitorPlugin(name = "RokuDiscover")
public class RokuDiscoverPlugin extends Plugin {
    private static final String TAG = "RokuDiscover";
    private static final String MSEARCH =
            "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\n" +
            "ST: roku:ecp\r\n" +
            "\r\n";

    @PluginMethod
    public void scan(PluginCall call) {
        getBridge().execute(new Runnable() {
            @Override
            public void run() {
                WifiManager wifi = (WifiManager) getContext().getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                WifiManager.MulticastLock lock = null;
                if (wifi != null) {
                    lock = wifi.createMulticastLock("roku-ssdp");
                    lock.setReferenceCounted(true);
                    lock.acquire();
                }
                ExecutorService side = Executors.newCachedThreadPool();
                try {
                    // SSDP and the subnet HTTP sweep run at the same time. quick (default):
                    // once SSDP has answered and gone quiet for 0.5 s, resolve with what it
                    // has; listening and the sweep carry on, and any TV found later is sent
                    // as a "tvFound" event. quick=false waits for both before resolving.
                    boolean quick = call.getBoolean("quick", true);
                    CountDownLatch settled = new CountDownLatch(1);
                    AtomicReference<List<JSObject>> early = new AtomicReference<>();
                    Future<List<JSObject>> sweep = side.submit(() -> subnetScan());
                    Future<List<JSObject>> ssdp = side.submit(() -> {
                        try {
                            return ssdpDiscover(3500, quick ? found -> {
                                early.set(found);
                                settled.countDown();
                            } : null);
                        } finally {
                            settled.countDown();
                        }
                    });
                    settled.await(10, TimeUnit.SECONDS);
                    List<JSObject> quickHits = early.get();

                    List<JSObject> first;
                    if (quickHits == null || quickHits.isEmpty()) {
                        first = merge(ssdp.get(10, TimeUnit.SECONDS), sweep.get(15, TimeUnit.SECONDS));
                        quickHits = null;
                    } else {
                        first = merge(quickHits, sweep.isDone() ? sweep.get() : new ArrayList<>());
                    }
                    withNames(side, first);
                    JSArray arr = new JSArray();
                    Set<String> known = new HashSet<>();
                    for (JSObject t : first) {
                        arr.put(t);
                        known.add(t.getString("ip"));
                    }
                    JSObject ret = new JSObject();
                    ret.put("tvs", arr);
                    call.resolve(ret);

                    if (quickHits != null) {
                        // Background: everything SSDP and the sweep found after we resolved.
                        try {
                            List<JSObject> late = new ArrayList<>();
                            for (JSObject t : merge(ssdp.get(10, TimeUnit.SECONDS), sweep.get(15, TimeUnit.SECONDS))) {
                                if (!known.contains(t.getString("ip"))) late.add(t);
                            }
                            withNames(side, late);
                            for (JSObject t : late) notifyListeners("tvFound", t);
                        } catch (Exception e) {
                            Log.w(TAG, "late scan results failed", e);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "scan failed", e);
                    call.reject("scan failed: " + e.getMessage());
                } finally {
                    side.shutdownNow();
                    if (lock != null && lock.isHeld()) lock.release();
                }
            }
        });
    }

    @PluginMethod
    public void probe(PluginCall call) {
        String ip = call.getString("ip");
        if (ip == null || ip.isEmpty()) {
            call.reject("ip required");
            return;
        }
        getBridge().execute(() -> {
            String name = fetchName(ip);
            JSObject ret = new JSObject();
            ret.put("ok", name != null);
            ret.put("ip", ip);
            if (name != null) ret.put("name", name);
            call.resolve(ret);
        });
    }

    private interface Settled {
        void on(List<JSObject> found);
    }

    /** SSDP items win over sweep items for the same IP. */
    private static List<JSObject> merge(List<JSObject> ssdp, List<JSObject> swept) {
        Map<String, JSObject> byIp = new LinkedHashMap<>();
        for (JSObject t : ssdp) byIp.put(t.getString("ip"), t);
        for (JSObject t : swept) byIp.putIfAbsent(t.getString("ip"), t);
        return new ArrayList<>(byIp.values());
    }

    /** The sweep already read each TV's name; only SSDP hits need it, all at once. */
    private void withNames(ExecutorService side, List<JSObject> tvs) throws Exception {
        List<Future<?>> names = new ArrayList<>();
        for (JSObject t : tvs) {
            if ("http".equals(t.getString("via"))) continue;
            names.add(side.submit(() -> {
                String name = fetchName(t.getString("ip"));
                if (name != null) t.put("name", name);
            }));
        }
        for (Future<?> f : names) f.get(5, TimeUnit.SECONDS);
    }

    /**
     * Listens until the deadline. When onSettled is set, it gets the TVs found so far
     * once SSDP has answered and gone quiet for 0.5 s (at least 0.6 s in).
     */
    private List<JSObject> ssdpDiscover(int timeoutMs, Settled onSettled) {
        List<JSObject> found = new ArrayList<>();
        try {
            DatagramSocket socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(0));
            // Short receive timeout when stopping early, so the quiet check runs often.
            socket.setSoTimeout(onSettled != null ? 100 : 300);
            socket.setBroadcast(true);

            byte[] data = MSEARCH.getBytes(StandardCharsets.UTF_8);
            InetAddress group = InetAddress.getByName("239.255.255.250");

            long deadline = System.currentTimeMillis() + timeoutMs;
            long nextResend = System.currentTimeMillis();
            byte[] buf = new byte[16384];
            long start = System.currentTimeMillis();
            long lastNewAt = start;
            boolean didSettle = false;

            while (System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (onSettled != null && !didSettle && !found.isEmpty()
                        && now - lastNewAt >= 500 && now - start >= 600) {
                    didSettle = true;
                    onSettled.on(new ArrayList<>(found));
                }
                if (System.currentTimeMillis() >= nextResend) {
                    for (int i = 0; i < 2; i++) {
                        socket.send(new DatagramPacket(data, data.length, group, 1900));
                        Thread.sleep(40);
                    }
                    nextResend = System.currentTimeMillis() + 1000;
                }
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    String ip = parseLocationIp(text);
                    if (ip == null && pkt.getAddress() != null) {
                        String sender = pkt.getAddress().getHostAddress();
                        if (isPrivateIPv4(sender)
                                && (text.toUpperCase().contains("ROKU")
                                || text.toLowerCase().contains("roku:ecp"))) {
                            ip = sender;
                        }
                    }
                    if (ip == null) continue;
                    boolean exists = false;
                    for (JSObject o : found) {
                        if (ip.equals(o.getString("ip"))) { exists = true; break; }
                    }
                    if (!exists) {
                        JSObject o = new JSObject();
                        o.put("ip", ip);
                        o.put("name", "Roku TV");
                        o.put("via", "ssdp");
                        found.add(o);
                        lastNewAt = System.currentTimeMillis();
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
            socket.close();
        } catch (Exception e) {
            Log.w(TAG, "ssdp error", e);
        }
        return found;
    }

    private String parseLocationIp(String response) {
        for (String line : response.split("\\r?\\n")) {
            if (line.regionMatches(true, 0, "LOCATION:", 0, 9)) {
                String value = line.substring(9).trim();
                Matcher m = Pattern.compile("https?://(\\d+\\.\\d+\\.\\d+\\.\\d+)").matcher(value);
                if (m.find()) {
                    String ip = m.group(1);
                    if (isPrivateIPv4(ip)) return ip;
                }
            }
        }
        return null;
    }

    private boolean isPrivateIPv4(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            if (a == 10) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
        } catch (NumberFormatException ignored) {
        }
        return false;
    }

    private String localPrefix() {
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a.isLoopbackAddress() || !(a instanceof java.net.Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (ip != null && isPrivateIPv4(ip)) {
                        String[] p = ip.split("\\.");
                        if (p.length == 4) return p[0] + "." + p[1] + "." + p[2];
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private List<JSObject> subnetScan() {
        List<JSObject> found = Collections.synchronizedList(new ArrayList<>());
        String pre = localPrefix();
        if (pre == null) return found;

        int[] hot = {100, 101, 102, 150, 151, 152, 153, 154, 155, 160, 10, 20, 50, 2, 3, 4, 5, 1, 254, 200};
        List<Integer> order = new ArrayList<>();
        for (int n : hot) order.add(n);
        for (int i = 1; i < 255; i++) if (!order.contains(i)) order.add(i);

        ExecutorService pool = Executors.newFixedThreadPool(40);
        for (int n : order) {
            final String ip = pre + "." + n;
            pool.execute(() -> {
                String name = fetchName(ip);
                if (name != null) {
                    JSObject o = new JSObject();
                    o.put("ip", ip);
                    o.put("name", name);
                    o.put("via", "http");
                    found.add(o);
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(12, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return found;
    }

    private String fetchName(String ip) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":8060/query/device-info");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(400);
            conn.setReadTimeout(400);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            br.close();
            String text = sb.toString();
            if (!text.contains("device-info") && !text.toLowerCase().contains("roku")) return null;
            Matcher m = Pattern.compile("<friendly-device-name>([^<]+)").matcher(text);
            if (m.find()) return m.group(1).trim();
            m = Pattern.compile("<model-name>([^<]+)").matcher(text);
            if (m.find()) return m.group(1).trim();
            return "Roku TV";
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
