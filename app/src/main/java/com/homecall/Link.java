package com.homecall;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The wire format. TV sends a nonce; phone sends length, audio, signature; TV answers 1 once played. */
final class Link {
    static final int PORT = 47800;
    static final int RATE = 16000;
    static final int MAX_BYTES = RATE * 2 * 20;
    static final String TYPE = "_homecall._tcp.";

    static byte[] sign(String code, byte[] nonce, byte[] audio) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(code.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update(nonce);
        mac.update(audio);
        return mac.doFinal();
    }

    /** Empty audio means "ring". Returns true when the TV played it. */
    static boolean send(String host, String code, byte[] audio) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, PORT), 4000);
            s.setSoTimeout(40000);
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            byte[] nonce = new byte[16];
            in.readFully(nonce);
            out.writeInt(audio.length);
            out.write(audio);
            out.write(sign(code, nonce, audio));
            out.flush();
            return in.read() == 1;
        }
    }
}
