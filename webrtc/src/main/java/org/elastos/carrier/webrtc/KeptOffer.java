package org.elastos.carrier.webrtc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The offer of the call that is ringing now, with its candidates, in one private file.
 * The caller sends them once, so an app that is closed while it rings and started again
 * takes them from here. One call at most, for its ring window; removed as soon as the
 * call is answered, declined or ended. No Android in here.
 */
final class KeptOffer {
    private static final int VERSION = 1;
    private static final int MAX_MESSAGES = 32;
    private static final int MAX_BYTES = 128 * 1024;

    static final class Call {
        final String peer;
        final String callId;
        final long receivedAtMs;
        /** The offer first, then the messages that followed it. */
        final List<String> messages;

        Call(String peer, String callId, long receivedAtMs, List<String> messages) {
            this.peer = peer;
            this.callId = callId;
            this.receivedAtMs = receivedAtMs;
            this.messages = messages;
        }
    }

    private final File file;
    private Call call;

    KeptOffer(File dir) {
        file = new File(dir, "ringing-call");
    }

    synchronized void keep(String peer, String callId, long nowMs, String offer) {
        clear();
        if (isEmpty(peer) || isEmpty(callId)) return;
        write(new Call(peer, callId, nowMs, Collections.singletonList(offer)));
    }

    /** A message that belongs to the kept offer. */
    synchronized void add(String peer, String callId, String message) {
        if (call == null || !call.peer.equals(peer) || !call.callId.equalsIgnoreCase(callId)
                || call.messages.size() >= MAX_MESSAGES) return;
        List<String> messages = new ArrayList<>(call.messages);
        messages.add(message);
        write(new Call(call.peer, call.callId, call.receivedAtMs, messages));
    }

    /** The kept call if it has this id and can still be ringing, else null. */
    synchronized Call load(String callId, long nowMs) {
        Call kept = call != null ? call : read();
        if (kept == null) return null;
        long age = nowMs - kept.receivedAtMs;
        if (age < 0 || age >= CallPeerRule.RING_WINDOW_MS) {
            clear();
            return null;
        }
        return kept.callId.equalsIgnoreCase(callId) ? kept : null;
    }

    synchronized void clear() {
        call = null;
        if (file.exists() && !file.delete()) file.deleteOnExit();
    }

    private void write(Call next) {
        File tmp = new File(file.getPath() + ".tmp");
        try {
            int bytes = 0;
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                out.writeInt(VERSION);
                out.writeUTF(next.peer);
                out.writeUTF(next.callId);
                out.writeLong(next.receivedAtMs);
                out.writeInt(next.messages.size());
                for (String message : next.messages) {
                    byte[] b = message.getBytes(StandardCharsets.UTF_8);
                    bytes += b.length;
                    if (bytes > MAX_BYTES) throw new IOException("too large");
                    out.writeInt(b.length);
                    out.write(b);
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("rename failed");
            call = next;
        } catch (IOException e) {
            // Without the file the call works as before; only a restart can't take it up.
            tmp.delete();
        }
    }

    private Call read() {
        if (!file.isFile() || file.length() > 2L * MAX_BYTES) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            if (in.readInt() != VERSION) return null;
            String peer = in.readUTF();
            String callId = in.readUTF();
            long at = in.readLong();
            int n = in.readInt();
            if (n < 1 || n > MAX_MESSAGES) return null;
            List<String> messages = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int len = in.readInt();
                if (len < 0 || len > MAX_BYTES) return null;
                byte[] b = new byte[len];
                in.readFully(b);
                messages.add(new String(b, StandardCharsets.UTF_8));
            }
            return new Call(peer, callId, at, messages);
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
