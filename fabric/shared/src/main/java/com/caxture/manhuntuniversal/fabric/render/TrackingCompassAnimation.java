package com.caxture.manhuntuniversal.fabric.render;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.component.DataComponents;
import com.caxture.manhuntuniversal.protocol.ProtocolNamespace;
import java.util.Objects;
import java.util.UUID;

/** Decides whether a bound compass can update its target without being re-equipped. */
public final class TrackingCompassAnimation {
    private TrackingCompassAnimation() {}

    public static boolean onlyLodestoneChanged(ItemStack previous, ItemStack current) {
        if (previous.isEmpty() || current.isEmpty()
                || !previous.is(Items.COMPASS) || !current.is(Items.COMPASS)
                || previous.getCount() != current.getCount()
                || Objects.equals(previous.get(DataComponents.LODESTONE_TRACKER), current.get(DataComponents.LODESTONE_TRACKER))) {
            return false;
        }
        var custom = previous.get(DataComponents.CUSTOM_DATA);
        if (custom == null) return false;
        var binding = custom.copyTag().getCompoundOrEmpty("PublicBukkitValues");
        if (binding.getByteOr(ProtocolNamespace.NAMESPACE + ":tracking_compass", (byte) 0) != 1) return false;
        String kind = binding.getStringOr(ProtocolNamespace.NAMESPACE + ":tracking_kind", "");
        if (!kind.equals("runner") && !kind.equals("hunter")) return false;
        try {
            UUID.fromString(binding.getStringOr(ProtocolNamespace.NAMESPACE + ":tracking_session", ""));
        } catch (IllegalArgumentException invalidSession) {
            return false;
        }
        ItemStack previousWithoutTarget = previous.copy();
        ItemStack currentWithoutTarget = current.copy();
        previousWithoutTarget.remove(DataComponents.LODESTONE_TRACKER);
        currentWithoutTarget.remove(DataComponents.LODESTONE_TRACKER);
        return ItemStack.isSameItemSameComponents(previousWithoutTarget, currentWithoutTarget);
    }
}
