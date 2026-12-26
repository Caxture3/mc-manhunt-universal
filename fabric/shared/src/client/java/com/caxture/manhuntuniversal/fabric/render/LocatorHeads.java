// Player markers adapted from Kart-Modding/HeadTracker (719a2c7), Copyright (c) 2026 Kartonekk.
// MIT license, see META-INF/licenses/HeadTracker-LICENSE.txt.
package com.caxture.manhuntuniversal.fabric.render;

import com.caxture.manhuntuniversal.protocol.LocatorBarStyle;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.world.waypoints.TrackedWaypoint;

public final class LocatorHeads {
    private static LocatorBarStyle style = LocatorBarStyle.COLOR;

    private LocatorHeads() {}

    public static void update(LocatorBarStyle value) {
        style = value;
    }

    public static PlayerInfo player(TrackedWaypoint waypoint, int width, int height) {
        if (style != LocatorBarStyle.HEAD || width != 9 || height != 9) return null;
        var connection = Minecraft.getInstance().getConnection();
        var id = waypoint.id().left().orElse(null);
        return connection == null || id == null ? null : connection.getPlayerInfo(id);
    }
}
