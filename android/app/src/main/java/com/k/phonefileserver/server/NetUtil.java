package com.k.phonefileserver.server;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Finds IPv4 addresses the PC could use to reach this phone (WiFi, hotspot, USB tethering, ethernet). */
public final class NetUtil {

    public static final class Addr {
        public final String iface;
        public final String ip;
        /** Best-effort guess from the interface name: wifi, hotspot, usb, ethernet, other. */
        public final String kind;

        Addr(String iface, String ip, String kind) {
            this.iface = iface;
            this.ip = ip;
            this.kind = kind;
        }
    }

    private NetUtil() {
    }

    public static List<Addr> list() {
        List<Addr> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                String lower = name.toLowerCase(Locale.ROOT);
                // Mobile-data and tunnel interfaces are not reachable from a PC.
                if (lower.startsWith("rmnet") || lower.startsWith("ccmni") || lower.startsWith("v4-")
                        || lower.startsWith("clat") || lower.startsWith("tun") || lower.startsWith("dummy")
                        || lower.startsWith("ppp")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    out.add(new Addr(name, a.getHostAddress(), kind(lower)));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String kind(String n) {
        if (n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap")) return "hotspot";
        if (n.startsWith("wlan") || n.startsWith("wifi")) return "wifi";
        if (n.startsWith("rndis") || n.startsWith("usb")) return "usb";
        if (n.startsWith("eth")) return "ethernet";
        return "other";
    }
}
