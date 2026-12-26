package com.homecall;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.Locale;

public class MainActivity extends Activity {
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("homecall", MODE_PRIVATE); }

    private LinearLayout page;
    private TextView status;
    private volatile String host = "";
    private volatile boolean recording;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(48, 48, 48, 48);
        setContentView(page);
        String role = prefs(this).getString("role", "");
        if (role.equals("tv")) showTv();
        else if (role.equals("phone")) showPhone();
        else showChoice();
    }

    private TextView text(String value, int size) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(size);
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, 24, 0, 24);
        page.addView(v);
        return v;
    }

    private Button button(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(22);
        b.setOnClickListener(v -> action.run());
        page.addView(b);
        return b;
    }

    private void showChoice() {
        page.removeAllViews();
        text("Home Call", 34);
        button("This is the TV", this::showTv).requestFocus();
        button("This is my phone", this::showPhone);
    }

    private void showTv() {
        page.removeAllViews();
        String code = prefs(this).getString("tvCode", "");
        if (code.isEmpty()) code = String.format(Locale.US, "%06d", new SecureRandom().nextInt(1000000));
        prefs(this).edit().putString("role", "tv").putString("tvCode", code).apply();
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 2);
        startForegroundService(new Intent(this, SpeakerService.class));
        text("Type this code on your phone, once", 24);
        text(code, 72);
        text("Listening. You can now open YouTube or anything else.", 22);
        button("Stop and reset", () -> {
            stopService(new Intent(this, SpeakerService.class));
            prefs(this).edit().clear().apply();
            showChoice();
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void showPhone() {
        page.removeAllViews();
        prefs(this).edit().putString("role", "phone").apply();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, 1);
        }
        host = prefs(this).getString("host", "");
        text("Home Call", 34);
        status = text("Looking for the TV…", 18);
        discover();
        if (prefs(this).getString("code", "").isEmpty()) {
            EditText input = new EditText(this);
            input.setHint("6-digit code from the TV");
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            page.addView(input);
            button("Pair", () -> send(input.getText().toString().trim(), new byte[0], true));
            return;
        }
        Button talk = button("HOLD TO TALK", () -> { });
        talk.setMinHeight(500);
        talk.setOnTouchListener((View v, MotionEvent e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) record();
            if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) recording = false;
            return true;
        });
        button("Ring", () -> send(prefs(this).getString("code", ""), new byte[0], false));
        button("Unpair", () -> {
            prefs(this).edit().remove("code").remove("host").apply();
            showPhone();
        });
    }

    private void say(String message) { runOnUiThread(() -> status.setText(message)); }

    private void send(String code, byte[] audio, boolean pairing) {
        if (host.isEmpty()) { say("TV not found. Check both are on the same Wi-Fi."); return; }
        say("Sending…");
        String target = host;
        new Thread(() -> {
            try {
                if (!Link.send(target, code, audio)) { say("Wrong code. Check the TV."); return; }
                prefs(this).edit().putString("host", target).putString("code", code).apply();
                if (pairing) runOnUiThread(this::showPhone);
                else say("Played on the TV");
            } catch (Exception e) {
                say("Could not reach the TV");
            }
        }).start();
    }

    private void record() {
        if (recording || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        recording = true;
        say("Speak now, release to send");
        new Thread(() -> {
            int min = AudioRecord.getMinBufferSize(Link.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Link.RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 4096) * 2);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            mic.startRecording();
            while (recording && data.size() < Link.MAX_BYTES) {
                int n = mic.read(buffer, 0, buffer.length);
                if (n <= 0) break;
                data.write(buffer, 0, Math.min(n, Link.MAX_BYTES - data.size()));
            }
            mic.stop();
            mic.release();
            recording = false;
            byte[] audio = data.toByteArray();
            runOnUiThread(() -> send(prefs(this).getString("code", ""), audio, false));
        }).start();
    }

    /** Finds the TV on the home Wi-Fi, also after its address changes. */
    private void discover() {
        if (discovery != null) return;
        nsd = getSystemService(NsdManager.class);
        discovery = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String t, int e) { say("Could not search for the TV"); }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onServiceLost(NsdServiceInfo i) { }
            public void onServiceFound(NsdServiceInfo found) {
                nsd.resolveService(found, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo i, int e) { }
                    public void onServiceResolved(NsdServiceInfo i) {
                        host = i.getHost().getHostAddress();
                        say("TV found");
                    }
                });
            }
        };
        nsd.discoverServices(Link.TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
    }

    @Override
    protected void onDestroy() {
        recording = false;
        if (discovery != null) nsd.stopServiceDiscovery(discovery);
        super.onDestroy();
    }
}
