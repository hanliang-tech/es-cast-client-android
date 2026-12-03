package eskit.sdk.support.messenger.client.core;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import eskit.sdk.support.messenger.client.utils.NetUtils;
import eskit.sdk.support.messenger.client.Configs;

public abstract class AbstractUdpServer implements Runnable {

    private static final String TAG = "[-EsMessenger-]";

//    private static final String[] NET_FILTER = new String[]{"rmnet", "vmnet", "vnic", "vboxnet", "virtual", "ppp"};

    private DatagramChannel mChannel;
    private boolean mRunning;
    private ByteBuffer mBuffer;
    private int mPortSearchStart;
    private String mIp;
    private String mIpPrefix;
    private int mPrefixLength = 24;
    private Context mContext;
    private Network mRouteNetwork;
    private Network mBoundNetwork;
    private WifiManager.MulticastLock mMulticastLock;
    private ConnectivityManager mConnectivity;

    private final CountDownLatch mServerStartLatch = new CountDownLatch(1);

    private String bindLocalAddress(DatagramChannel channel) throws IOException {
        if (!Configs.localhost && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && mConnectivity != null) {
            for (Network network : mConnectivity.getAllNetworks()) {
                NetworkCapabilities capabilities = mConnectivity.getNetworkCapabilities(network);
                if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                LinkProperties properties = mConnectivity.getLinkProperties(network);
                if (properties == null) continue;
                for (LinkAddress address : properties.getLinkAddresses()) {
                    if (!(address.getAddress() instanceof Inet4Address)) continue;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                        network.bindSocket(channel.socket());
                    }
                    channel.socket().bind(new InetSocketAddress(address.getAddress(), 0));
                    return address.getAddress().getHostAddress();
                }
            }
        }
        channel.socket().bind(null);
        return NetUtils.getIp();
    }

    public void start(Context context) {
        mConnectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        mContext = context.getApplicationContext();
        refreshRoute();
        onCreateUdpServer(new UdpServerConfig());
        acquireMulticastLock(context);
        new Thread(this).start();
    }

    public void refreshRoute() {
        NetUtils.Route route = NetUtils.resolveWifiRoute(mContext);
        if (route == null || TextUtils.isEmpty(route.ip) || !route.ip.contains(".")) {
            mIp = "";
            mIpPrefix = "";
            mPrefixLength = 24;
            bindToNetwork(null);
            Log.w(TAG, "udp route empty");
            return;
        }
        mIp = route.ip;
        mPrefixLength = route.prefixLength;
        int dot = mIp.lastIndexOf('.');
        mIpPrefix = dot >= 0 ? mIp.substring(0, dot + 1) : "";
        bindToNetwork(route.network);
        Log.d(TAG, "udp route " + route.interfaceName + " " + mIp + "/" + mPrefixLength);
    }

    private void bindToNetwork(Network network) {
        mRouteNetwork = network;
        if (network == null) {
            mBoundNetwork = null;
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1 || mChannel == null) return;
        if (network.equals(mBoundNetwork)) return;
        try {
            network.bindSocket(mChannel.socket());
            mBoundNetwork = network;
            Log.d(TAG, "udp socket bound to " + mIp);
        } catch (Exception e) {
            Log.w(TAG, "udp bind network failed: " + e);
        }
    }

    public void stop() {
        if (isRunning()) {
            if (mChannel != null) {
                try {
                    mChannel.close();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
        mChannel = null;
        mRunning = false;
        releaseMulticastLock();
    }

    private boolean hasMulticastPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return context.checkSelfPermission(Manifest.permission.CHANGE_WIFI_MULTICAST_STATE) == PackageManager.PERMISSION_GRANTED;
        } else {
            return context.getPackageManager().checkPermission(Manifest.permission.CHANGE_WIFI_MULTICAST_STATE, context.getPackageName()) == PackageManager.PERMISSION_GRANTED;
        }
    }

    private void acquireMulticastLock(Context context) {
        if (!hasMulticastPermission(context)) {
            Log.w(TAG, "Permission CHANGE_WIFI_MULTICAST_STATE not granted");
            return;
        }
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            mMulticastLock = wifi.createMulticastLock("eskit_udp_discovery");
            mMulticastLock.setReferenceCounted(true);
            mMulticastLock.acquire();
            Log.d(TAG, "MulticastLock acquired");
        }
    }

    private void releaseMulticastLock() {
        if (mMulticastLock != null && mMulticastLock.isHeld()) {
            mMulticastLock.release();
            Log.d(TAG, "MulticastLock released");
        }
    }

    public void send(String ip, int port, byte[] data) throws IOException, InterruptedException {
        if (mChannel == null) return;
        ByteBuffer buffer = ByteBuffer.wrap(data);
        InetSocketAddress address = new InetSocketAddress(ip, port);
        if (mChannel.send(buffer, address) > 0) return;
        Thread.sleep(2);
        if (mChannel.send(buffer, address) > 0) return;
        Log.w(TAG, "udp send skipped, buffer full: " + ip + ":" + port);
    }

    public String getLocalIp() {
        return mIp;
    }

    public String getLocalIpPrefix() {
        return mIpPrefix;
    }

    public int getPrefixLength() {
        return mPrefixLength;
    }

    public List<String> getSearchTargets() {
        List<String> targets = new ArrayList<>();
        int ip = ipv4ToInt(mIp);
        if (ip == 0) return targets;
        int prefix = mPrefixLength;
        if (prefix < 24 || prefix > 30) prefix = 24;
        int mask = prefix == 32 ? -1 : (int) (0xFFFFFFFFL << (32 - prefix));
        int network = ip & mask;
        int broadcast = network | ~mask;
        targets.add(intToIpv4(broadcast));
        for (int host = network + 1; host < broadcast; host++) {
            if (host == ip) continue;
            targets.add(intToIpv4(host));
        }
        return targets;
    }

    private static int ipv4ToInt(String ip) {
        if (TextUtils.isEmpty(ip)) return 0;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return 0;
        int value = 0;
        try {
            for (String part : parts) {
                int octet = Integer.parseInt(part);
                if (octet < 0 || octet > 255) return 0;
                value = (value << 8) | octet;
            }
        } catch (Exception e) {
            return 0;
        }
        return value;
    }

    private static String intToIpv4(int value) {
        return ((value >>> 24) & 0xFF) + "."
                + ((value >>> 16) & 0xFF) + "."
                + ((value >>> 8) & 0xFF) + "."
                + (value & 0xFF);
    }

    public int getPort() {
        return mChannel == null ? -1 : mChannel.socket().getLocalPort();
    }

    public int getSearchPort() {
        return mPortSearchStart;
    }

    public boolean isRunning() {
        return mRunning;
    }

    protected void onCreateUdpServer(UdpServerConfig config) {
        mBuffer = ByteBuffer.allocate(config.getBufferSize());
        mPortSearchStart = config.getPortSearchStart();
    }

    protected abstract void onReceiveData(DatagramPacket packet) throws Exception;

    protected abstract void onReceiveData(InetSocketAddress remote, byte[] data) throws Exception;

    @Override
    public void run() {
        try {
            mChannel = DatagramChannel.open();
//            mChannel.socket().setReuseAddress(true);
            mIp = bindLocalAddress(mChannel);
            if (mIp != null && mIp.contains(".")) {
                mIpPrefix = mIp.substring(0, mIp.lastIndexOf('.') + 1);
            }
            mChannel.socket().setBroadcast(true);
            bindToNetwork(mRouteNetwork);
            mChannel.configureBlocking(false);

            int defaultSendBufferSize = mChannel.socket().getSendBufferSize();
            int defaultReceiveBufferSize = mChannel.socket().getReceiveBufferSize();
            // 设置发送缓冲区1024K
            int bufferSize = 1048576;
            mChannel.socket().setSendBufferSize(bufferSize);
            mChannel.socket().setReceiveBufferSize(bufferSize);

            Log.d(TAG, "send " + defaultSendBufferSize + " -> " + mChannel.socket().getSendBufferSize());
            Log.d(TAG, "receive " + defaultReceiveBufferSize + " -> " + mChannel.socket().getReceiveBufferSize());

            mRunning = true;
            Log.d(TAG, "start listen on port " + getPort());

            // 创建Selector 阻塞接收 降低CPU占用
            Selector selector = Selector.open();
            mChannel.register(selector, SelectionKey.OP_READ);

            mServerStartLatch.countDown();

            while (isRunning()) {
//                Log.d(TAG, "blocking...");
                int count = selector.select(100);
                if (count == 0) continue;
//                while (true) {
//                    mBuffer.clear();
//                    InetSocketAddress remote = (InetSocketAddress) mChannel.receive(mBuffer);
//                    if (remote == null) break;
//                    mBuffer.flip();
//                    byte[] data = new byte[mBuffer.remaining()];
//                    mBuffer.get(data);
//                    onReceiveData(remote, data);
//                }
//                selector.selectedKeys().clear();

                Iterator<SelectionKey> iterator = selector.selectedKeys().iterator();
                while (iterator.hasNext()) {
                    SelectionKey key = iterator.next();
                    iterator.remove();
                    if (key.isReadable()) {
                        DatagramChannel channel = (DatagramChannel) key.channel();
                        while (true) {
                            mBuffer.clear();
                            InetSocketAddress remote = (InetSocketAddress) channel.receive(mBuffer);
                            if (remote == null) break;
                            mBuffer.flip();
                            byte[] data = new byte[mBuffer.remaining()];
                            mBuffer.get(data);
                            onReceiveData(remote, data);
                        }
                    }
                }


            }
        } catch (Exception e) {
            Log.w(TAG, "exit: " + e);
        } finally {
            mServerStartLatch.countDown();
        }
    }

    protected String toString(DatagramPacket packet) {
        return new String(packet.getData(), 0, packet.getLength());
    }

    public CountDownLatch getLock() {
        return mServerStartLatch;
    }
}
