package com.caxture.manhuntuniversal.fabric.render;

import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class TrackingCompassAnimationTest {
    @BeforeAll static void bootstrap() {
        MinecraftItemTestBootstrap.initialize();
    }

    @Test void movingBoundTargetsReplaceTheVisibleStackWithoutMutatingEitherStack() {
        var previous = compass("runner", "00000000-0000-0000-0000-000000000001", 1);
        var current = previous.copy();
        current.set(DataComponents.LODESTONE_TRACKER, target(2));
        assertTrue(TrackingCompassAnimation.onlyLodestoneChanged(previous, current));
        assertEquals(target(1), previous.get(DataComponents.LODESTONE_TRACKER));
        assertEquals(target(2), current.get(DataComponents.LODESTONE_TRACKER));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(previous, previous.copy()));

        var hunter = compass("hunter", "00000000-0000-0000-0000-000000000001", 1);
        var movedHunter = hunter.copy();
        movedHunter.set(DataComponents.LODESTONE_TRACKER, target(2));
        assertTrue(TrackingCompassAnimation.onlyLodestoneChanged(hunter, movedHunter));
    }

    @Test void normalCompassesAndOtherInventoryChangesRetainTheirAnimation() {
        var previous = compass("hunter", "00000000-0000-0000-0000-000000000001", 1);
        var changed = previous.copy();
        changed.set(DataComponents.LODESTONE_TRACKER, target(2));
        changed.set(DataComponents.CUSTOM_NAME, Component.literal("A different compass"));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(previous, changed));
        changed = previous.copy();
        changed.set(DataComponents.LODESTONE_TRACKER, target(2));
        changed.setCount(2);
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(previous, changed));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(previous,
                compass("hunter", "00000000-0000-0000-0000-000000000002", 2)));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(previous,
                compass("runner", "00000000-0000-0000-0000-000000000001", 2)));

        var ordinary = new ItemStack(Items.COMPASS);
        ordinary.set(DataComponents.LODESTONE_TRACKER, target(1));
        var movedOrdinary = ordinary.copy();
        movedOrdinary.set(DataComponents.LODESTONE_TRACKER, target(2));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(ordinary, movedOrdinary));
        assertFalse(TrackingCompassAnimation.onlyLodestoneChanged(ItemStack.EMPTY, previous));
    }

    @Test void losingOrRegainingATargetKeepsTheSameBoundCompassInHand() {
        var previous = compass("hunter", "00000000-0000-0000-0000-000000000001", 1);
        var paused = previous.copy();
        paused.set(DataComponents.LODESTONE_TRACKER, new LodestoneTracker(Optional.empty(), false));
        assertTrue(TrackingCompassAnimation.onlyLodestoneChanged(previous, paused));
        assertTrue(TrackingCompassAnimation.onlyLodestoneChanged(paused, previous));
        var removed = previous.copy();
        removed.remove(DataComponents.LODESTONE_TRACKER);
        assertTrue(TrackingCompassAnimation.onlyLodestoneChanged(previous, removed));
    }

    private static ItemStack compass(String kind, String session, int x) {
        var persistent = new CompoundTag();
        persistent.putByte("randomanhunt:tracking_compass", (byte) 1);
        persistent.putString("randomanhunt:tracking_session", session);
        persistent.putString("randomanhunt:tracking_kind", kind);
        var custom = new CompoundTag();
        custom.put("PublicBukkitValues", persistent);
        var item = new ItemStack(Items.COMPASS);
        item.set(DataComponents.CUSTOM_DATA, CustomData.of(custom));
        item.set(DataComponents.LODESTONE_TRACKER, target(x));
        return item;
    }

    private static LodestoneTracker target(int x) {
        return new LodestoneTracker(Optional.of(GlobalPos.of(Level.OVERWORLD, new BlockPos(x, 70, 0))), false);
    }
}
