package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.AacpReports;
import com.hyper.podsrx.protocol.MotionCodec;
import android.util.Log;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/** Observes bytes after the ROM reads them and writes app commands to that same socket. */
final class NativeAacpHost {
    private static final String TAG = "HyperPods-X";
    private static final List<byte[]> MOTION_SETUP = MotionCodec.INSTANCE.rtBuddySetup();
    private final Context context;
    private final Method port;
    private final Method supportsL2cap;
    private Method disconnectDevice;
    private Method connectDevice;
    private String address;
    private IBinder subscriber;
    private Link link;
    private long sequence;
    private volatile boolean closed;
    /** Hub-owned head tracking: decodes poses here when the app is not forwarding. */
    private MotionHost motion;
    /** Which RTBuddy setup step the hub-owned subscription has queued; -1 = not tracking. */
    private int setupStep = -1;
    private int motionService = 0;

    private static final class Link {
        final BluetoothSocket socket;
        final long id;
        final AacpReports reports = new AacpReports();
        InputStream source;
        InputStream wrapper;
        Handler owner;
        boolean restartQueued;
        boolean confirmed;

        Link(BluetoothSocket socket, long id) {
            this.socket = socket;
            this.id = id;
        }
    }

    private NativeAacpHost(Context context, String address) throws ReflectiveOperationException {
        this.context = context;
        this.address = address;
        port = BluetoothSocket.class.getDeclaredMethod("getPort");
        port.setAccessible(true);
        Class<?> storage = Class.forName("com.xiaomi.bluetooth.modules.airlibrary.db.AirLocalStorage",
            false, context.getClassLoader());
        supportsL2cap = storage.getDeclaredMethod("isFeatureSupport", Context.class, BluetoothDevice.class, String.class);
    }

    static NativeAacpHost install(HyperPodsModule module, Context context, String address) throws ReflectiveOperationException {
        NativeAacpHost host = new NativeAacpHost(context, address);
        try {
            host.installAirCoreReader(module, context.getClassLoader());
            Compatibility.installed("Native AACP readback");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Compatibility.failed("Native AACP readback", error);
            DiagnosticLog.w(TAG, "AirCore reader unavailable; observing socket streams", error);
            module.hook(BluetoothSocket.class.getMethod("getInputStream")).intercept(chain -> {
                InputStream source = (InputStream) chain.proceed();
                BluetoothSocket socket = (BluetoothSocket) chain.getThisObject();
                host.observe(socket, false);
                return host.wrap(socket, source);
            });
        }
        module.hook(BluetoothSocket.class.getMethod("close")).intercept(chain -> {
            try {
                return chain.proceed();
            } finally {
                host.forget((BluetoothSocket) chain.getThisObject());
            }
        });
        return host;
    }

    private void installAirCoreReader(HyperPodsModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> transport = Class.forName("a2.b", false, loader);
        disconnectDevice = transport.getDeclaredMethod("c", BluetoothDevice.class);
        connectDevice = transport.getDeclaredMethod("b", BluetoothDevice.class, int.class);
        Method dispatch = transport.getDeclaredMethod("f", BluetoothDevice.class, byte[].class);
        Class<?> info = Class.forName("c2.e", false, loader);
        Method socketFor = info.getDeclaredMethod("h");
        Method received = info.getDeclaredMethod("r", BluetoothDevice.class, byte[].class);
        module.hook(dispatch).intercept(chain -> {
            synchronized (this) {
                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                if (link != null && link.owner == null && link.socket.getRemoteDevice().equals(device)) {
                    link.owner = (Handler) chain.getThisObject();
                }
            }
            return chain.proceed();
        });
        // This callback carries the exact SDU and socket, including when the ROM reader predates a module reload.
        module.hook(received).intercept(chain -> {
            if (!closed && ReloadLifecycle.isActive()) {
                BluetoothSocket socket = (BluetoothSocket) socketFor.invoke(chain.getThisObject());
                byte[] bytes = (byte[]) chain.getArg(1);
                if (socket != null && bytes != null && bytes.length > 0) received(socket, bytes, 0, bytes.length);
            }
            return chain.proceed();
        });
    }

    synchronized void bind(String target) {
        if (address.equalsIgnoreCase(target)) return;
        forgetLink();
        address = target;
    }

    synchronized void subscribe(IBinder callback) {
        subscriber = callback;
        if (callback == null || link == null) return;
        send(true, null);
        for (byte[] report : link.reports.snapshot()) send(true, report);
    }

    int route(String target) throws ReflectiveOperationException {
        if (!canConsiderDirect(target)) return HubWire.AACP_WAIT;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        if (manager == null || manager.getAdapter() == null) return HubWire.AACP_WAIT;
        BluetoothDevice device = manager.getAdapter().getRemoteDevice(target);
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) return HubWire.AACP_WAIT;
        // Retain the ROM's original model and cloud configuration decision.
        boolean supported = (boolean) supportsL2cap.invoke(null, context, device, "ConnectL2cap");
        return !supported && canConsiderDirect(target) ? HubWire.AACP_DIRECT : HubWire.AACP_WAIT;
    }

    private synchronized boolean canConsiderDirect(String target) {
        if (link != null && !link.socket.isConnected()) forgetLink();
        return !closed && !target.isEmpty() && address.equalsIgnoreCase(target) && subscriber != null && link == null;
    }

    synchronized boolean hasSocket(String target) {
        return !closed && address.equalsIgnoreCase(target) && link != null && link.socket.isConnected();
    }

    synchronized boolean rememberModel(String model) {
        String type = switch (model == null ? "" : model) {
            case "A3531", "A3532", "A3533", "A3439", "A3440", "A3441" -> "1B20";
            case "A3063", "A3064", "A3065" -> "2720";
            default -> null;
        };
        if (type == null || address.isEmpty()) return false;
        String key = address + "-type";
        SharedPreferences models = context.getSharedPreferences("AirpodsModel", Context.MODE_PRIVATE | 4);
        if (!type.equals(models.getString(key, ""))) {
            models.edit().putString(key, type).apply();
            DiagnosticLog.i(TAG, "Stored ROM AirPods model " + type);
        }
        return true;
    }

    boolean write(HubBundles.AacpPacket request) throws IOException {
        byte[] packet = request.packet();
        if (packet == null || packet.length > HubWire.MAX_AACP_PACKET ||
            (!Aacp.INSTANCE.hasDataHeader(packet) && MOTION_SETUP.stream().noneMatch(setup -> Arrays.equals(setup, packet)))) {
            return false;
        }
        BluetoothSocket socket;
        synchronized (this) {
            if (subscriber == null || !hasSocket(request.address()) || link.id != request.session()) return false;
            socket = link.socket;
        }
        OutputStream output = socket.getOutputStream();
        synchronized (output) {
            output.write(packet);
            output.flush();
        }
        return true;
    }

    synchronized boolean restart(HubBundles.AacpPacket request) {
        if (subscriber == null || !hasSocket(request.address()) || link.id != request.session() || link.owner == null) return false;
        Link expected = link;
        IBinder client = subscriber;
        if (expected.restartQueued) return true;
        expected.restartQueued = expected.owner.post(() -> {
            synchronized (this) {
                if (closed || link != expected || subscriber != client || !expected.socket.isConnected()) {
                    expected.restartQueued = false;
                    return;
                }
            }
            BluetoothDevice device = expected.socket.getRemoteDevice();
            try {
                // Execute both operations on AirCore's transport looper and keep A2DP/HFP on their existing links.
                disconnectDevice.invoke(expected.owner, device);
                connectDevice.invoke(expected.owner, device, Aacp.PSM);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "AirCore AACP readback failed", error);
            } finally {
                synchronized (this) { expected.restartQueued = false; }
            }
        });
        return expected.restartQueued;
    }

    private synchronized void observe(BluetoothSocket socket, boolean connecting) {
        if (link != null && link.socket == socket) return;
        if (closed || !ReloadLifecycle.isActive() || address.isEmpty() || (!connecting && !socket.isConnected())) return;
        try {
            if (socket.getConnectionType() != BluetoothSocket.TYPE_L2CAP || socket.getRemoteDevice() == null
                || !address.equalsIgnoreCase(socket.getRemoteDevice().getAddress()) || (int) port.invoke(socket) != Aacp.PSM) return;
            forgetLink();
            link = new Link(socket, ++sequence);
            send(true, null);
            linkEstablished();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Native AACP socket unavailable", error);
        }
    }

    private synchronized void received(BluetoothSocket socket, byte[] buffer, int offset, int count) {
        // Also discover a socket whose stream was obtained before a module reload.
        if (link == null || link.socket != socket) observe(socket, false);
        if (link == null || link.socket != socket || count > HubWire.MAX_AACP_PACKET) return;
        List<byte[]> reports = link.reports.feed(Arrays.copyOfRange(buffer, offset, offset + count));
        if (reports.isEmpty()) return;
        if (!link.confirmed) {
            link.confirmed = true;
            DiagnosticLog.i(TAG, "Attached to HyperOS native AACP");
        }
        for (byte[] report : reports) {
            if (motion != null && motion.onAacpReport(report) && setupStep >= 0
                && motion.ownsTracking() && motionStalled()) {
                // Hub-owned session: re-send the subscription periodically when the earbuds
                // stopped reporting (service changed after reconnect).
                if (setupStep == MOTION_SETUP.size()) writeMotionSetup();
            }
            send(true, report);
        }
    }

    /** True when a hub-owned subscription produced no pose yet (earbuds still negotiating). */
    private boolean motionStalled() {
        return motion.poses() == 0;
    }
    private void writeMotionSetup() {
        try {
            byte[] packet = MOTION_SETUP.get(setupStep % MOTION_SETUP.size());
            if (!writeDirect(packet)) return;
            setupStep++;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub motion setup failed", error);
        }
    }

    /** Writes one raw packet to the earbuds' socket, bypassing the app subscriber path. */
    private synchronized boolean writeDirect(byte[] packet) {
        if (closed || link == null || !link.socket.isConnected()) return false;
        try {
            OutputStream output = link.socket.getOutputStream();
            synchronized (output) {
                output.write(packet);
                output.flush();
            }
            return true;
        } catch (IOException error) {
            DiagnosticLog.w(TAG, "Hub motion write failed", error);
            return false;
        }
    }

    /** Wires the hub-owned motion engine; called from the hub installer. */
    synchronized void attachMotion(MotionHost host) {
        motion = host;
    }

    private final Handler motionHandler = new Handler(Looper.getMainLooper());

    /**
     * Called when the spatial route became ready: run the RTBuddy handshake (four setup frames
     * 150ms apart, mirroring the app), then open the pose session. The earbuds only start
     * streaming motion once every step has landed.
     */
    synchronized void motionRouteReady() {
        if (closed || motion == null || !motion.ownsTracking()) return;
        // Record the intent first: the AACP socket may not exist yet (the app died during a
        // reconnect). linkEstablished() re-checks this intent when the socket comes up.
        motionWanted = true;
        if (setupStep >= 0) return; // handshake already running or done
        if (!socketLive()) {
            HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "takeover deferred: no AACP socket yet");
            return;
        }
        // The earbuds keep the previous owner's subscription running after that process dies:
        // every report still reaches this relay. Adopt the live stream as-is instead of
        // resetting it with a fresh handshake (which used to cost the first seconds).
        if (motion.sincePose() < 500 && motion.poses() > 0) {
            HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "reports already flowing, adopting stream");
            setupStep = MOTION_SETUP.size();
            motion.startForwarding(address);
            motionHandler.postDelayed(this::watchMotion, MOTION_STALE_MS);
            return;
        }
        setupStep = 0;
        motionServiceIndex = 0;
        motionHandler.post(this::advanceMotionSetup);
    }

    private boolean socketLive() {
        return !closed && link != null && link.socket.isConnected();
    }

    /** The hub wants head tracking and is waiting for a socket to drive it. */
    private boolean motionWanted;

    /** Called whenever a fresh AACP socket is observed: resume a deferred takeover. */
    private synchronized void linkEstablished() {
        if (!motionWanted || setupStep >= 0 || !socketLive()) return;
        if (motion == null || !motion.ownsTracking()) { motionWanted = false; return; }
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "socket up, resuming takeover");
        setupStep = 0;
        motionServiceIndex = 0;
        motionHandler.post(this::advanceMotionSetup);
    }

    /** Called when the AACP socket goes away: abandon this handshake, keep the intent. */
    private synchronized void linkLost() {
        motionHandler.removeCallbacksAndMessages(null);
        if (setupStep >= 0) {
            setupStep = -1;
            HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "socket lost during takeover (will resume)");
        }
        if (motion != null) motion.stopForwardingNow();
    }

    private int setupRetries;

    private synchronized void advanceMotionSetup() {
        if (closed || setupStep < 0 || setupStep >= MOTION_SETUP.size()) return;
        if (!writeDirect(MOTION_SETUP.get(setupStep))) {
            // The socket can drop between the route check and the write (reconnect in flight).
            // Back off and retry a few times; linkLost() clears the state if it is really gone.
            if (++setupRetries > 5) {
                HyperPodsModule.frameworkLog(Log.WARN, "HyperPods-Motion", "setup step " + setupStep + " write failed, giving up");
                setupStep = -1;
                return;
            }
            HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "setup step " + setupStep + " write failed, retry " + setupRetries);
            motionHandler.postDelayed(this::advanceMotionSetup, 400);
            return;
        }
        setupRetries = 0;
        setupStep++;
        if (setupStep < MOTION_SETUP.size()) {
            motionHandler.postDelayed(this::advanceMotionSetup, 150);
            return;
        }
        // Setup frames done: ask for the service descriptors, then subscribe to the fused
        // motion service. The earbuds only stream poses after the subscription lands.
        // devmotion6 was service id 16 on the verified AirPods Pro 3; 15/14/6 are the
        // fallbacks the app tries, so walk them the same way if 16 stays silent.
        motionHandler.postDelayed(() -> { synchronized(this) { if (setupStep >= 0) writeDirect(MotionCodec.INSTANCE.descriptorRequest(++motionSequence)); } }, 800);
        motionHandler.postDelayed(this::subscribeMotion, 2000);
    }

    private int motionSequence = 256;
    private int motionServiceIndex;

    /** Subscribes to the fused motion service; advances to the next candidate when no pose arrives. */
    private synchronized void subscribeMotion() {
        if (closed || setupStep < 0) return;
        int service = MOTION_SERVICES[motionServiceIndex];
        writeDirect(MotionCodec.INSTANCE.subscription(service, 20000, ++motionSequence));
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "subscribed service " + service);
        int before = motion == null ? 0 : motion.poses();
        motionHandler.postDelayed(() -> {
            synchronized (this) {
                if (closed || setupStep < 0) return;
                boolean arrived = motion != null && motion.poses() > before;
                if (arrived) {
                    HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "poses flowing from service " + service);
                    if (motion != null) motion.startForwarding(address);
                    motionHandler.postDelayed(this::watchMotion, MOTION_STALE_MS);
                    return;
                }
                writeDirect(MotionCodec.INSTANCE.subscription(service, 0, ++motionSequence));
                if (motionServiceIndex + 1 < MOTION_SERVICES.length) {
                    motionServiceIndex++;
                    motionHandler.postDelayed(this::subscribeMotion, 300);
                } else {
                    HyperPodsModule.frameworkLog(Log.WARN, "HyperPods-Motion", "no motion service answered");
                    setupStep = -1;
                }
            }
        }, 4000);
    }

    private static final int[] MOTION_SERVICES = {16, 15, 14, 6};

    /**
     * The earbuds stop streaming when they sleep (back in the case) without the AACP socket
     * always going away, so linkLost() cannot be the only trigger. While a hub session is
     * live, a silent stream means the subscription was dropped on the earbud side: redo it.
     */
    private static final long MOTION_STALE_MS = 3000;

    private synchronized void watchMotion() {
        if (closed || setupStep < 0 || !motionWanted) return;
        if (motion == null || !motion.ownsTracking()) return;
        if (!socketLive()) return; // linkLost()/linkEstablished() own this case
        if (motion.sincePose() < MOTION_STALE_MS) {
            motionHandler.postDelayed(this::watchMotion, MOTION_STALE_MS);
            return;
        }
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "pose stream stalled, resubscribing");
        if (motion != null) motion.stopForwardingNow();
        setupStep = 0;
        motionServiceIndex = 0;
        motionHandler.post(this::advanceMotionSetup);
    }

    /** Called when tracking must stop (app took over, mode changed, earbuds gone). */
    synchronized void motionRouteLost() {
        motionWanted = false;
        setupStep = -1;
        motionHandler.removeCallbacksAndMessages(null);
        if (motion != null) motion.stopForwardingNow();
    }

    private synchronized InputStream wrap(BluetoothSocket socket, InputStream source) {
        if (link == null || link.socket != socket) return source;
        if (link.source == source && link.wrapper != null) return link.wrapper;
        link.source = source;
        link.wrapper = new AacpInputStream(source, socket, this);
        return link.wrapper;
    }

    private synchronized void forget(BluetoothSocket socket) {
        if (link != null && link.socket == socket) forgetLink();
    }

    private void forgetLink() {
        if (link == null) return;
        send(false, null);
        link = null;
        linkLost();
    }

    private void send(boolean connected, byte[] packet) {
        if (subscriber == null) return;
        try {
            HubHost.send(subscriber, HubWire.ON_AACP,
                new HubBundles.AacpPacket(link.id, address, connected, packet).toBundle());
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Native AACP relay unavailable", error);
        }
    }

    synchronized void close() {
        closed = true;
        forgetLink();
        subscriber = null;
    }

    private static final class AacpInputStream extends InputStream {
        private final InputStream source;
        private final BluetoothSocket socket;
        private final NativeAacpHost owner;

        AacpInputStream(InputStream source, BluetoothSocket socket, NativeAacpHost owner) {
            this.source = source;
            this.socket = socket;
            this.owner = owner;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                int count = source.read(buffer, offset, length);
                if (count > 0) owner.received(socket, buffer, offset, count);
                else if (count < 0) owner.forget(socket);
                return count;
            } catch (IOException error) {
                owner.forget(socket);
                throw error;
            }
        }

        @Override public void close() throws IOException {
            try { source.close(); }
            finally { owner.forget(socket); }
        }

        @Override public int available() throws IOException { return source.available(); }
    }
}
