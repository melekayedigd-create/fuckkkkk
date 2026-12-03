package com.myriam.sayobridge;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/**
 * Sayo Bridge v2.
 * Connects to the HC-05 exactly like "Serial Bluetooth Terminal" does
 * (secure RFCOMM socket on the SPP UUID), reads every byte it sends and
 * forwards 'D' / 'U' to the Geode mod on 127.0.0.1:port over UDP.
 *
 * Bytes from the Arduino:
 *   'D' = pressed, 'U' = released, 'P' = heartbeat (link alive, ignored by the mod)
 * Bytes to the mod:
 *   'D', 'U', and 'H' once when the HC-05 connects.
 */
public class BridgeService extends Service {

    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_PORT = "port";

    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String CHANNEL_ID = "sayo_bridge";
    private static final int NOTIF_ID = 1;

    // ------------------------------------------------------------------ state

    public interface Listener {
        void onUpdate();
    }

    public static volatile Listener listener;
    public static volatile String status = "Stopped";
    public static volatile boolean connected = false;
    public static volatile boolean buttonDown = false;
    public static volatile long bytesReceived = 0;
    public static volatile long lastHeartbeatMs = 0;

    private static final StringBuilder RAW = new StringBuilder();   // last bytes received
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();

    private static volatile Thread worker;
    private static volatile BluetoothSocket socket;
    private static volatile String runningAddress;

    // ------------------------------------------------------------------ log helpers

    public static void log(String line) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (LOG) {
            LOG.addLast(t + "  " + line);
            while (LOG.size() > 50) LOG.removeFirst();
        }
        notifyUi();
    }

    public static String getLog() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOG) {
            for (String s : LOG) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    public static String getRaw() {
        synchronized (RAW) {
            return RAW.toString();
        }
    }

    private static void addRaw(byte b) {
        synchronized (RAW) {
            char c = (b >= 32 && b < 127) ? (char) b : '·';
            RAW.append(c);
            if (RAW.length() > 60) RAW.delete(0, RAW.length() - 60);
        }
    }

    private static void notifyUi() {
        Listener l = listener;
        if (l != null) l.onUpdate();
    }

    // ------------------------------------------------------------------ service

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String address = intent.getStringExtra(EXTRA_ADDRESS);
        int port = intent.getIntExtra(EXTRA_PORT, 47800);

        startInForeground();

        Thread w = worker;
        if (w != null && w.isAlive() && address != null && address.equals(runningAddress)) {
            log("Already running — keeping the current connection");
            return START_NOT_STICKY;
        }
        stopWorker();

        runningAddress = address;
        log("Start → " + address + "  (port " + port + ")");
        Thread t = new Thread(() -> runLoop(address, port), "sayo-bridge");
        worker = t;
        t.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopWorker();
        runningAddress = null;
        setStatus("Stopped");
        log("Stopped");
        super.onDestroy();
    }

    private static void stopWorker() {
        Thread w = worker;
        worker = null;
        BluetoothSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
        if (w != null) w.interrupt();
        connected = false;
    }

    private static boolean alive() {
        return Thread.currentThread() == worker;
    }

    // ------------------------------------------------------------------ main loop

    @SuppressLint("MissingPermission")
    private void runLoop(String address, int port) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            setStatus("This tablet has no Bluetooth");
            return;
        }

        DatagramSocket udp;
        DatagramPacket packet;
        byte[] one = new byte[1];
        try {
            udp = new DatagramSocket();
            packet = new DatagramPacket(one, 1, InetAddress.getByName("127.0.0.1"), port);
        } catch (Exception e) {
            setStatus("Network error: " + e.getMessage());
            return;
        }

        int attempt = 0;
        while (alive()) {
            attempt++;
            BluetoothSocket s = null;
            try {
                if (!adapter.isEnabled()) {
                    setStatus("Bluetooth is off — turn it on");
                    sleep(2000);
                    continue;
                }
                BluetoothDevice device = adapter.getRemoteDevice(address);
                boolean insecure = (attempt % 2 == 0);   // alternate secure / insecure
                setStatus("Connecting… (attempt " + attempt + ")");
                log("Attempt " + attempt + (insecure ? " (insecure)" : " (secure)"));

                s = insecure
                        ? device.createInsecureRfcommSocketToServiceRecord(SPP)
                        : device.createRfcommSocketToServiceRecord(SPP);
                socket = s;
                long t0 = System.currentTimeMillis();
                s.connect();
                log("CONNECTED in " + (System.currentTimeMillis() - t0) + " ms");

                connected = true;
                attempt = 0;
                setStatus("Connected ✔  → Geometry Dash port " + port);
                one[0] = 'H';
                udp.send(packet);

                InputStream in = s.getInputStream();
                byte[] buf = new byte[256];
                while (alive()) {
                    int n = in.read(buf);
                    if (n < 0) throw new Exception("HC-05 closed the link");
                    for (int i = 0; i < n; i++) {
                        byte b = buf[i];
                        bytesReceived++;
                        addRaw(b);
                        if (b == 'D' || b == 'U') {
                            one[0] = b;
                            udp.send(packet);
                            buttonDown = (b == 'D');
                        } else if (b == 'P') {
                            lastHeartbeatMs = System.currentTimeMillis();
                        }
                    }
                    notifyUi();
                }
            } catch (Exception e) {
                if (alive()) {
                    String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                    log((connected ? "Link lost: " : "Failed: ") + msg);
                    setStatus("Not connected — retrying in 3 s");
                }
            } finally {
                connected = false;
                if (buttonDown) {
                    buttonDown = false;
                    try { one[0] = 'U'; udp.send(packet); } catch (Exception ignored) { }
                }
                if (s != null) {
                    try { s.close(); } catch (Exception ignored) { }
                }
                if (socket == s) socket = null;
                notifyUi();
            }
            sleep(3000);
        }
        udp.close();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private void setStatus(String s) {
        status = s;
        notifyUi();
        updateNotification(s);
    }

    // ------------------------------------------------------------------ notification

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "Sayo Bridge", NotificationManager.IMPORTANCE_LOW));
            }
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return b.setContentTitle("Sayo Bridge")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    private void startInForeground() {
        Notification n = buildNotification("Starting…");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(String text) {
        if (worker == null) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        try { nm.notify(NOTIF_ID, buildNotification(text)); } catch (Exception ignored) { }
    }
}
