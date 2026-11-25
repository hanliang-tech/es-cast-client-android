package eskit.sdk.support.messenger.client.utils;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.text.TextUtils;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

public class NetUtils {

    public static final class Route {
        public final String interfaceName;
        public final String ip;
        public final int prefixLength;
        public final Network network;

        Route(String interfaceName, String ip, int prefixLength, Network network) {
            this.interfaceName = interfaceName;
            this.ip = ip;
            this.prefixLength = prefixLength;
            this.network = network;
        }
    }

    public static String getIp() {
        Route route = resolveFromInterfaces();
        return route == null ? "" : route.ip;
    }

    public static Route resolveWifiRoute(Context context) {
        Route route = resolveFromConnectivity(context);
        return route != null ? route : resolveFromInterfaces();
    }

    private static Route resolveFromConnectivity(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null;
        ConnectivityManager manager = (ConnectivityManager) context.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return null;
        Network[] networks;
        try {
            networks = manager.getAllNetworks();
        } catch (Exception e) {
            return null;
        }
        if (networks == null || networks.length == 0) return null;

        Network active = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? manager.getActiveNetwork() : null;
        Route internetRoute = null;
        Route fallback = null;
        for (Network network : networks) {
            Route route = routeFrom(manager, network);
            if (route == null) continue;
            if (active != null && active.equals(network)) return route;
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            boolean internet = capabilities != null
                    && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            if (internet && internetRoute == null) internetRoute = route;
            if (fallback == null) fallback = route;
        }
        return internetRoute != null ? internetRoute : fallback;
    }

    private static Route routeFrom(ConnectivityManager manager, Network network) {
        if (network == null) return null;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return null;
        }
        LinkProperties properties = manager.getLinkProperties(network);
        if (properties == null || isVirtualInterface(properties.getInterfaceName())) return null;
        List<LinkAddress> addresses = properties.getLinkAddresses();
        if (addresses == null) return null;
        for (LinkAddress linkAddress : addresses) {
            InetAddress address = linkAddress.getAddress();
            if (!(address instanceof Inet4Address)) continue;
            if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
            String ip = address.getHostAddress();
            if (TextUtils.isEmpty(ip)) continue;
            int prefix = linkAddress.getPrefixLength();
            if (prefix <= 0 || prefix > 32) prefix = 24;
            return new Route(properties.getInterfaceName(), ip, prefix, network);
        }
        return null;
    }

    private static Route resolveFromInterfaces() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            Route preferred = null;
            Route fallback = null;
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface item = interfaces.nextElement();
                if (!item.isUp() || item.isLoopback() || isVirtualInterface(item.getName())) continue;
                for (InterfaceAddress itemAddress : item.getInterfaceAddresses()) {
                    InetAddress address = itemAddress.getAddress();
                    if (!(address instanceof Inet4Address)) continue;
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                    String ip = address.getHostAddress();
                    if (TextUtils.isEmpty(ip)) continue;
                    int prefix = 24;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                        short value = itemAddress.getNetworkPrefixLength();
                        if (value > 0 && value <= 32) prefix = value;
                    }
                    Route route = new Route(item.getName(), ip, prefix, null);
                    String name = item.getName().toLowerCase(Locale.ROOT);
                    if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                        if (preferred == null) preferred = route;
                    } else if (fallback == null) {
                        fallback = route;
                    }
                }
            }
            return preferred != null ? preferred : fallback;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isVirtualInterface(String name) {
        if (TextUtils.isEmpty(name)) return false;
        String value = name.toLowerCase(Locale.ROOT);
        return value.startsWith("p2p")
                || value.contains("p2p")
                || value.startsWith("wifi-aware")
                || value.startsWith("aware")
                || value.startsWith("ap")
                || value.startsWith("swlan")
                || value.startsWith("dummy")
                || value.startsWith("rmnet")
                || value.startsWith("vmnet")
                || value.startsWith("vnic")
                || value.startsWith("vboxnet")
                || value.startsWith("virtual")
                || value.startsWith("ppp");
    }

}
