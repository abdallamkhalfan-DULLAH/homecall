package com.homecall;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Runs on the TV, also while other apps are on screen. */
public class SpeakerService extends Service {
    private ServerSocket server;
    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("call", "Home Call", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Home Call is listening").build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(1, n);
        }
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homecall:listen");
        wake.acquire();
        wifi = getApplicationContext().getSystemService(WifiManager.class)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "homecall");
        wifi.acquire();
        advertise();
        new Thread(this::listen).start();
    }

    private void advertise() {
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("HomeCall");
        info.setServiceType(Link.TYPE);
        info.setPort(Link.PORT);
        registration = new NsdManager.RegistrationListener() {
            public void onRegistrationFailed(NsdServiceInfo i, int e) { Log.w("HomeCall", "register failed " + e); }
            public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
            public void onServiceRegistered(NsdServiceInfo i) { }
            public void onServiceUnregistered(NsdServiceInfo i) { }
        };
        nsd = getSystemService(NsdManager.class);
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
    }

    private void listen() {
        try {
            server = new ServerSocket(Link.PORT);
        } catch (Exception e) {
            Log.e("HomeCall", "cannot listen", e);
            stopSelf();
            return;
        }
        SecureRandom random = new SecureRandom();
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                s.setSoTimeout(15000);
                DataInputStream in = new DataInputStream(s.getInputStream());
                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                byte[] nonce = new byte[16];
                random.nextBytes(nonce);
                out.write(nonce);
                out.flush();
                int length = in.readInt();
                if (length < 0 || length > Link.MAX_BYTES) continue;
                byte[] audio = new byte[length];
                in.readFully(audio);
                byte[] signature = new byte[32];
                in.readFully(signature);
                String code = MainActivity.prefs(this).getString("tvCode", "");
                if (code.isEmpty() || !MessageDigest.isEqual(signature, Link.sign(code, nonce, audio))) {
                    Thread.sleep(2000); // slows down guessing
                    out.write(0);
                    continue;
                }
                play(audio);
                out.write(1);
            } catch (Exception e) {
                Log.w("HomeCall", "call failed", e);
            }
        }
    }

    private void play(byte[] voice) throws InterruptedException {
        AudioManager am = getSystemService(AudioManager.class);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        // Asks YouTube, Netflix and others to pause while we speak.
        AudioFocusRequest focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).build();
        am.requestAudioFocus(focus);
        int before = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int loud = (int) Math.ceil(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.8);
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(before, loud), 0);
            byte[] chime = chime();
            byte[] all = new byte[chime.length + voice.length];
            System.arraycopy(chime, 0, all, 0, chime.length);
            System.arraycopy(voice, 0, all, chime.length, voice.length);
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(Link.RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(all.length).build();
            track.write(all, 0, all.length);
            track.play();
            Thread.sleep(all.length * 1000L / (Link.RATE * 2) + 400);
            track.release();
        } finally {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, before, 0);
            am.abandonAudioFocusRequest(focus);
        }
    }

    private static byte[] chime() {
        int samples = Link.RATE;
        byte[] out = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            double freq = i < samples / 2 ? 660 : 880;
            double fade = 1 - (i % (samples / 2)) / (samples / 2.0);
            int v = (int) (Math.sin(2 * Math.PI * freq * i / Link.RATE) * fade * 16000);
            out[2 * i] = (byte) v;
            out[2 * i + 1] = (byte) (v >> 8);
        }
        return out;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        if (nsd != null) nsd.unregisterService(registration);
        if (wake.isHeld()) wake.release();
        if (wifi.isHeld()) wifi.release();
        super.onDestroy();
    }
}
