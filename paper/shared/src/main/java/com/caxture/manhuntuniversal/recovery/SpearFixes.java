package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.logging.Level;

/** Shares the embedded agent loader but never starts recovery recording or opens a world store. */
public final class SpearFixes implements Listener {
    private final JavaPlugin plugin;
    private final ConfigurationService config;
    private boolean loading, active;
    private volatile boolean closed;
    private Method enable, tick, forget, handle;

    public SpearFixes(JavaPlugin plugin, ConfigurationService config) {
        this.plugin = plugin;
        this.config = config;
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        refresh();
    }

    public void refresh() {
        if (closed || loading) return;
        boolean requested = config.get(BooleanConfigKey.FIX_SPEAR_BUGS);
        if (requested == active) return;
        if (enable != null) {
            try {
                enable.invoke(null,requested);
                active = requested;
                plugin.getLogger().info("Spear fixes " + (active ? "enabled" : "disabled"));
            } catch (ReflectiveOperationException error) { failed(error); }
            return;
        }
        loading = true;
        String version = Bukkit.getMinecraftVersion(), product = plugin.getPluginMeta().getVersion();
        ClassLoader server = Bukkit.getServer().getClass().getClassLoader();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                EmbeddedAgent.attach();
                Class.forName("com.caxture.manhuntuniversal.agent.RecoveryAgent",true,ClassLoader.getSystemClassLoader())
                        .getMethod("installSpears",String.class,String.class,ClassLoader.class)
                        .invoke(null,version,product,server);
                var hooks = Class.forName("com.caxture.manhuntuniversal.agent.SpearHooks",true,null);
                if (!closed) Bukkit.getScheduler().runTask(plugin, () -> bind(hooks, server));
            } catch (Exception | LinkageError error) {
                if (!closed) Bukkit.getScheduler().runTask(plugin, () -> failed(error));
            }
        });
    }

    private void bind(Class<?> hooks, ClassLoader server) {
        loading = false;
        try {
            handle = Class.forName("org.bukkit.craftbukkit.entity.CraftEntity",false,server).getMethod("getHandle");
            tick = hooks.getMethod("nextTick");
            forget = hooks.getMethod("forget",Object.class);
            enable = hooks.getMethod("enable",boolean.class);
            refresh();
        } catch (ReflectiveOperationException error) { failed(error); }
    }

    private void failed(Throwable error) {
        loading = false;
        if (active) deactivate();
        plugin.getLogger().log(Level.WARNING,"Spear fixes unavailable. Check the Paper version and embedded agent. "
                + "If dynamic loading is disabled, start with -javaagent:plugins/<ManhuntUniversal Paper jar>.",error);
    }

    @EventHandler public void tick(ServerTickStartEvent event) {
        if (!active) return;
        try { tick.invoke(null); }
        catch (ReflectiveOperationException error) { failed(error); }
    }

    private void invalidate(Entity entity) {
        if (!active) return;
        try { forget.invoke(null,handle.invoke(entity)); }
        catch (ReflectiveOperationException error) { failed(error); }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void added(EntityAddToWorldEvent event) { invalidate(event.getEntity()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(EntityTeleportEvent event) { invalidate(event.getEntity()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) { invalidate(event.getPlayer()); }

    private void deactivate() {
        active = false;
        try { enable.invoke(null,false); }
        catch (ReflectiveOperationException error) { plugin.getLogger().log(Level.WARNING,"Cannot disable spear fixes",error); }
    }

    public void close() {
        closed = true;
        if (active) deactivate();
    }
}
