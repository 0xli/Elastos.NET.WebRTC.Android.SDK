package org.elastos.carrier.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class KeptOfferTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();
    private static final long T = 1_000_000L;
    private File dir;

    @Before
    public void setUp() {
        dir = tmp.getRoot();
    }

    private KeptOffer restarted() {
        return new KeptOffer(dir);
    }

    @Test
    public void aRestartedAppFindsTheOfferAndItsCandidates() {
        KeptOffer k = new KeptOffer(dir);
        k.keep("b", "ID-1", T, "offer \u4f60");
        k.add("b", "id-1", "c1");
        k.add("b", "ID-1", "c2");
        KeptOffer.Call call = restarted().load("id-1", T + 20_000);
        assertNotNull(call);
        assertEquals("b", call.peer);
        assertEquals(T, call.receivedAtMs);
        assertEquals(Arrays.asList("offer \u4f60", "c1", "c2"), call.messages);
    }

    @Test
    public void onlyTheKeptCallAndItsPeerCount() {
        KeptOffer k = new KeptOffer(dir);
        k.keep("b", "ID-1", T, "offer");
        k.add("c", "ID-1", "x");
        k.add("b", "ID-2", "x");
        assertNull(restarted().load("ID-2", T));
        assertEquals(1, restarted().load("ID-1", T).messages.size());
    }

    @Test
    public void afterTheRingWindowItIsGoneFromTheDisk() {
        new KeptOffer(dir).keep("b", "ID-1", T, "offer");
        assertNull(restarted().load("ID-1", T + 60_000));
        assertEquals(0, dir.list().length);
    }

    @Test
    public void aClockSetBackDropsIt() {
        new KeptOffer(dir).keep("b", "ID-1", T, "offer");
        assertNull(restarted().load("ID-1", T - 1));
    }

    @Test
    public void clearedMeansGone() {
        KeptOffer k = new KeptOffer(dir);
        k.keep("b", "ID-1", T, "offer");
        k.clear();
        k.add("b", "ID-1", "late");
        assertNull(restarted().load("ID-1", T));
        assertEquals(0, dir.list().length);
    }

    @Test
    public void aDamagedFileIsNoCall() throws Exception {
        try (FileOutputStream out = new FileOutputStream(new File(dir, "ringing-call"))) {
            out.write(new byte[] {0, 0, 0, 1, 0, 9, 1});
        }
        assertNull(restarted().load("ID-1", T));
    }
}
