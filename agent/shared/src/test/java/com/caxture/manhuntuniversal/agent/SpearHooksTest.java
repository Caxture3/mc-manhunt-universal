package com.caxture.manhuntuniversal.agent;

import java.lang.invoke.*;
import java.util.function.Predicate;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class SpearHooksTest {
    @BeforeEach void start() { SpearHooks.enable(true); }
    @AfterEach void stop() { SpearHooks.enable(false); }

    @Test void oldestBoxExpiresAndTeleportsNeverReintroducePreTeleportPositions() {
        Object target = new Object();
        SpearHooks.moving(target,"old");
        SpearHooks.moving(target,"intermediate");
        SpearHooks.nextTick();
        SpearHooks.moving(target,"new");
        SpearHooks.nextTick();
        assertEquals("old",SpearHooks.previous(target));
        SpearHooks.nextTick();
        assertEquals("new",SpearHooks.previous(target));
        SpearHooks.forget(target);
        SpearHooks.moving(target,"before teleport");
        assertNull(SpearHooks.previous(target));
        SpearHooks.nextTick();
        SpearHooks.moving(target,"after teleport");
        assertEquals("after teleport",SpearHooks.previous(target));
        SpearHooks.enable(false);
        assertNull(SpearHooks.previous(target));
    }

    private int remembered;
    private void remember(Object other) { remembered++; }

    @Test void onlySuccessfulContactLocksAndDisabledUsesVanillaTiming() throws Throwable {
        MethodHandle remember = MethodHandles.lookup().findVirtual(getClass(),"remember",
                MethodType.methodType(void.class,Object.class));
        Object target = new Object();
        SpearHooks.before(this,target,true,remember);
        assertFalse(SpearHooks.after(false,this,target,true,remember));
        assertEquals(0,remembered);
        assertTrue(SpearHooks.after(true,this,target,true,remember));
        assertEquals(1,remembered);
        SpearHooks.before(this,target,false,remember);
        assertEquals(2,remembered);
        assertFalse(SpearHooks.sync(true,false));
        assertTrue(SpearHooks.sync(true,true));
        assertFalse(SpearHooks.sync(false,true));
        SpearHooks.enable(false);
        assertTrue(SpearHooks.sync(true,false));
        SpearHooks.before(this,target,true,remember);
        assertEquals(3,remembered);
        SpearHooks.after(true,this,target,true,remember);
        assertEquals(3,remembered);
    }

    @Test void onlyPlayerSpearsUseTheSecondPass() {
        Predicate<Object> vanilla = target -> true;
        assertSame(vanilla,SpearHooks.mark(vanilla,false,true));
        assertSame(vanilla,SpearHooks.mark(vanilla,true,false));
        var primary = SpearHooks.mark(vanilla,true,true);
        assertNotSame(vanilla,primary);
        SpearHooks.moving(this,"old");
        assertEquals("live",SpearHooks.box(this,"live",primary));
        SpearHooks.enable(false);
        assertSame(vanilla,SpearHooks.mark(vanilla,true,true));
    }
}
