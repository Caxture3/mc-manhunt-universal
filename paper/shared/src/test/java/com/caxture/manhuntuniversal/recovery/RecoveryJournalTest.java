package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.agent.Journal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryJournalTest {
    @AfterEach void reset() { Journal.recording(false); }

    @Test void settlementKeepsPendingWritesAndRotatesWithoutRetainingChunkObjects() {
        var level = new Object();
        Journal.recording(true);
        long lease = Journal.drain(new ArrayList<>(),new IdentityHashMap<>());
        Journal.writing(level,-1,0);
        Journal.watchWrites(true);
        assertTrue(Journal.stable(lease,Map.of()));
        for (int i=0; i<17000; i++) Journal.changed(new Object());
        Journal.writing(level,4,0);
        assertFalse(Journal.stable(lease,Map.of(level,Set.of(4L))));
        var before = new IdentityHashMap<Object,Set<Long>>();
        assertTrue(Journal.takeWrites(before,true));
        assertEquals(Set.of(0xffffffffL,4L),before.get(level));
        Journal.writing(level,5,0);
        var late = new IdentityHashMap<Object,Set<Long>>();
        assertTrue(Journal.takeWrites(late,false));
        assertEquals(Set.of(5L),late.get(level));
        assertFalse(Journal.takeWrites(new IdentityHashMap<>(),false));
    }

    @Test void overflowOrMissingContinuityRequiresFullComparison() {
        Journal.recording(false);
        Journal.watchWrites(true);
        assertFalse(Journal.takeWrites(new IdentityHashMap<>(),true));
        var level = new Object();
        for (int i=0; i<=65536; i++) Journal.writing(level,i,0);
        var writes = new IdentityHashMap<Object,Set<Long>>();
        assertFalse(Journal.takeWrites(writes,true));
        assertTrue(writes.isEmpty());
        assertTrue(Journal.takeWrites(writes,false));
    }
}
