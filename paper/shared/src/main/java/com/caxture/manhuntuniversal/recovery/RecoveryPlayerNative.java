package com.caxture.manhuntuniversal.recovery;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Paper Mojang names shared by both supported versions. Never retain a world or a player handle. */
final class RecoveryPlayerNative {
    private static final String VEHICLE = "ManhuntUniversalVehicle";
    private static final NamespacedKey[] MENU = {
            NamespacedKey.fromString("randomanhunt:recovery_grid_0"),
            NamespacedKey.fromString("randomanhunt:recovery_grid_1"),
            NamespacedKey.fromString("randomanhunt:recovery_grid_2"),
            NamespacedKey.fromString("randomanhunt:recovery_grid_3"),
            NamespacedKey.fromString("randomanhunt:recovery_cursor")
    };
    private static final int CURSOR = 4;
    private final Class<?> player = type("server.level.ServerPlayer");
    private final Field inventoryMenu = field(type("world.entity.player.Player"), "inventoryMenu");
    private final Class<?> reporter = type("util.ProblemReporter");
    private final Class<?> tag = type("nbt.CompoundTag");
    private final Class<?> nbt = type("nbt.NbtIo");
    private final Class<?> budget = type("nbt.NbtAccounter");
    private final Method create = method(type("world.level.storage.TagValueOutput"), "createWithContext",
            reporter, type("core.HolderLookup$Provider"));
    private final Method save = method(player, "saveWithoutId", type("world.level.storage.ValueOutput"));
    private final Method write = method(nbt, "writeCompressed", tag, OutputStream.class);
    private final Method read = method(nbt, "readCompressed", InputStream.class, budget);
    private final Method statsJson = declared(type("stats.ServerStatsCounter"), "toJson");
    private final Method asData = declared(type("server.PlayerAdvancements"), "asData");
    private final Field codec = field(type("server.PlayerAdvancements"), "codec");
    private final Method encode = method(typeOf("com.mojang.serialization.Codec"), "encodeStart",
            typeOf("com.mojang.serialization.DynamicOps"), Object.class);
    private final Method getOrThrow = method(typeOf("com.mojang.serialization.DataResult"), "getOrThrow");
    private final Object jsonOps = constant(typeOf("com.mojang.serialization.JsonOps"), "INSTANCE");
    private final Object discarding = constant(reporter, "DISCARDING");

    Path directory(String resource) {
        Class<?> levelResource = type("world.level.storage.LevelResource");
        return ((Path) invoke(method(type("server.MinecraftServer"), "getWorldPath", levelResource),
                call(Bukkit.getServer(), "getServer"), constant(levelResource, resource))).toAbsolutePath().normalize();
    }

    // Same encoders as PlayerDataStorage, ServerStatsCounter and PlayerAdvancements.save(),
    // writing only to memory. A checkpoint must not run a synchronous player-file save.
    void capture(Player p, Map<String, byte[]> out) {
        Object handle = call(p, "getHandle");
        Object output = invoke(create, null, discarding, call(handle, "registryAccess"));
        invoke(save, handle, output);
        Object data = call(output, "buildResult");
        saveMenu(p, handle, data);
        if (p.getVehicle() != null) {
            invoke(method(tag, "putString", String.class, String.class), data, VEHICLE, p.getVehicle().getUniqueId().toString());
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        invoke(write, null, data, bytes);
        Object progress = call(handle, "getAdvancements");
        Object result = invoke(encode, value(codec, progress), jsonOps, invoke(asData, progress));
        out.put("players/data/" + p.getUniqueId(), bytes.toByteArray());
        out.put("players/advancements/" + p.getUniqueId(), json(invoke(getOrThrow, result)));
        out.put("players/stats/" + p.getUniqueId(), json(invoke(statsJson, call(handle, "getStats"))));
    }

    /** The persistent personal 2x2 grid can sit behind a different open container. Never copy its result. */
    private CraftingInventory personalGrid(Object handle) {
        var view = (InventoryView) call(value(inventoryMenu, handle), "getBukkitView");
        return (CraftingInventory) view.getTopInventory();
    }

    // Only the detached tag receives these one-use keys. They also survive an offline restore.
    private void saveMenu(Player p, Object handle, Object data) {
        var grid = personalGrid(handle).getMatrix();
        if (grid.length != CURSOR) throw new IllegalStateException("Unexpected personal crafting grid");
        Object values = null;
        for (int i = 0; i < MENU.length; i++) {
            ItemStack stack = i == CURSOR ? p.getItemOnCursor() : grid[i];
            if (stack == null || stack.isEmpty()) continue;
            if (values == null) values = invoke(method(tag, "getCompoundOrEmpty", String.class), data, "BukkitValues");
            invoke(method(tag, "putByteArray", String.class, byte[].class), values, MENU[i].toString(), stack.serializeAsBytes());
        }
        if (values != null) invoke(method(tag, "put", String.class, type("nbt.Tag")), data, "BukkitValues", values);
    }

    static boolean hasMenu(Player p) {
        for (var key : MENU) if (p.getPersistentDataContainer().has(key,PersistentDataType.BYTE_ARRAY)) return true;
        return false;
    }

    void restoreMenu(Player p) {
        var pdc = p.getPersistentDataContainer();
        ItemStack[] items = new ItemStack[MENU.length];
        boolean present = false;
        for (int i = 0; i < MENU.length; i++) {
            byte[] bytes = pdc.get(MENU[i], PersistentDataType.BYTE_ARRAY);
            if (bytes != null) {
                items[i] = ItemStack.deserializeBytes(bytes);
                present = true;
            }
        }
        if (!present) return;
        var grid = personalGrid(call(p, "getHandle"));
        var matrix = grid.getMatrix();
        for (int i = 0; i < MENU.length; i++) {
            if (items[i] == null) continue;
            ItemStack current = i == CURSOR ? p.getItemOnCursor() : matrix[i];
            if (current != null && !current.isEmpty()) throw new IllegalStateException("Occupied recovery menu slot " + i);
            if (i != CURSOR) matrix[i] = items[i];
        }
        // Consume before setMatrix invokes crafting listeners. Closing the menu later returns
        // the actual inputs and held item through vanilla's single normal path.
        for (var key : MENU) pdc.remove(key);
        grid.setMatrix(matrix);
        if (items[CURSOR] != null) p.setItemOnCursor(items[CURSOR]);
        p.updateInventory();
    }

    void clearMenu(Player p) {
        for (var key : MENU) p.getPersistentDataContainer().remove(key);
        p.setItemOnCursor(null);
        personalGrid(call(p, "getHandle")).setMatrix(new ItemStack[CURSOR]);
    }

    private static byte[] json(Object element) {
        return ((JsonElement) element).toString().getBytes(StandardCharsets.UTF_8);
    }

    record Destination(UUID worldId, String dimension, double x, double y, double z,
                       float yaw, float pitch, GameMode mode) {
        Location location() {
            World world = worldId == null ? null : Bukkit.getWorld(worldId);
            if (world == null) {
                world = Bukkit.getWorlds().stream().filter(w -> w.getKey().toString().equals(dimension))
                        .findFirst().orElseThrow(() -> new IllegalStateException("Missing player world " + dimension));
            }
            return new Location(world, x, y, z, yaw, pitch);
        }
    }

    private Object decode(byte[] bytes) {
        Object accounting = invoke(method(budget, "create", long.class), null, 128L << 20);
        return invoke(read, null, new ByteArrayInputStream(bytes), accounting);
    }

    Destination inspect(UUID id, byte[] bytes) {
        Object data = decode(bytes);
        int[] uuid = (int[]) optional(data, "getIntArray", "UUID").orElse(null);
        if (uuid != null && (uuid.length != 4 || !id.equals(new UUID(pair(uuid, 0), pair(uuid, 2))))) {
            throw new IllegalArgumentException("Player NBT UUID mismatch " + id);
        }
        Long high = (Long) optional(data, "getLong", "WorldUUIDMost").orElse(null);
        Long low = (Long) optional(data, "getLong", "WorldUUIDLeast").orElse(null);
        UUID world = high == null || low == null ? null : new UUID(high, low);
        String dimension = (String) optional(data, "getString", "Dimension").orElse(null);
        Object pos = optional(data, "getList", "Pos").orElseThrow();
        Object rotation = optional(data, "getList", "Rotation").orElseThrow();
        int mode = optional(data, "getInt", "playerGameType").map(Integer.class::cast).orElse(0);
        float yaw = (float) number(rotation, 0), pitch = (float) number(rotation, 1);
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) throw new IllegalArgumentException("Invalid rotation");
        return new Destination(world, dimension, number(pos, 0), number(pos, 1), number(pos, 2),
                yaw, pitch, switch (mode) {
                    case 0 -> GameMode.SURVIVAL;
                    case 1 -> GameMode.CREATIVE;
                    case 2 -> GameMode.ADVENTURE;
                    case 3 -> GameMode.SPECTATOR;
                    default -> throw new IllegalArgumentException("Invalid game mode for " + id);
                });
    }

    private static long pair(int[] uuid, int offset) {
        return ((long) uuid[offset] << 32) | Integer.toUnsignedLong(uuid[offset + 1]);
    }

    private static Optional<?> optional(Object data, String getter, String key) {
        return (Optional<?>) invoke(method(data.getClass(), getter, String.class), data, key);
    }

    private static double number(Object list, int index) {
        double n = (double) invoke(method(list.getClass(), "getDoubleOr", int.class, double.class),
                list, index, Double.NaN);
        if (!Double.isFinite(n)) throw new IllegalArgumentException("Invalid player position");
        return n;
    }

    void clearRecipes(Player p) {
        Object recipes = call(call(p, "getHandle"), "getRecipeBook");
        for (String name : new String[]{"known", "highlight"}) {
            ((Set<?>) value(field(type("stats.ServerRecipeBook"), name), recipes)).clear();
        }
    }

    /** Load the checked snapshot directly. A dimension-change hook may have saved the temporary position to disk. */
    Runnable load(Player p, byte[] bytes) {
        Object handle = call(p, "getHandle");
        Object data = decode(bytes);
        Object version = invoke(method(type("nbt.NbtUtils"), "getDataVersion", tag), null, data);
        Class<?> fix = type("util.datafix.DataFixTypes");
        Object updated = invoke(method(fix, "updateToCurrentVersion", typeOf("com.mojang.datafixers.DataFixer"),
                        tag, int.class), constant(fix, "PLAYER"),
                call(call(Bukkit.getServer(), "getServer"), "getFixerUpper"), data, version);
        Object input = invoke(method(type("world.level.storage.TagValueInput"), "create",
                        reporter, type("core.HolderLookup$Provider"), tag),
                null, discarding, call(handle, "registryAccess"), updated);
        invoke(method(player, "load", type("world.level.storage.ValueInput")), handle, input);
        restoreMenu(p);
        return () -> restoreVehicle(p, handle, updated, input);
    }

    /** Paper normally reads RootVehicle separately during login. Prefer a restored world entity
     * over spawning a second copy. Never synthesize a vehicle from only a UUID. */
    private void restoreVehicle(Player p, Object handle, Object data, Object input) {
        if (!p.isOnline() || p.isInsideVehicle()) return;
        Object saved = optional(data, "getCompound", "RootVehicle").orElse(null);
        UUID attach = optional(data, "getString", VEHICLE).map(String.class::cast).map(UUID::fromString).orElse(null);
        if (saved != null) attach = uuid(saved, "Attach");
        if (attach == null) return;
        // Entity sections can still be pending immediately after a dimension transfer.
        p.getLocation().getChunk().getEntities();
        var existing = Bukkit.getEntity(attach);
        if (existing != null) {
            if (existing.getWorld() == p.getWorld() && existing.isValid()) existing.addPassenger(p);
            return;
        }
        if (saved == null) return;
        Object root = optional(saved, "getCompound", "Entity").orElse(null);
        if (root == null) return;
        UUID rootId = uuid(root, "UUID");
        if (rootId == null || Bukkit.getEntity(rootId) != null) return;
        invoke(method(player, "loadAndSpawnParentVehicle", type("world.level.storage.ValueInput")), handle, input);
    }

    private static UUID uuid(Object data, String key) {
        int[] parts = (int[]) optional(data, "getIntArray", key).orElse(null);
        return parts == null || parts.length != 4 ? null : new UUID(pair(parts, 0), pair(parts, 2));
    }

    @SuppressWarnings("unchecked")
    void synchronize(Player p, byte[] savedStats) {
        Object server = call(Bukkit.getServer(), "getServer");
        Object handle = call(p, "getHandle");
        Object counter = call(handle, "getStats");
        Map<?, ?> stats = (Map<?, ?>) value(field(type("stats.StatsCounter"), "stats"), counter);
        Set<Object> dirty = (Set<Object>) value(field(type("stats.ServerStatsCounter"), "dirty"), counter);
        dirty.addAll(stats.keySet()); // removed statistics must also be sent back as zero
        stats.clear();
        if (savedStats != null) {
            JsonElement json = JsonParser.parseString(new String(savedStats, StandardCharsets.UTF_8));
            invoke(method(counter.getClass(), "parse", typeOf("com.mojang.datafixers.DataFixer"), JsonElement.class),
                    counter, call(server, "getFixerUpper"), json);
        }
        call(counter, "markAllDirty");
        invoke(method(counter.getClass(), "sendStats", player), counter, handle);
        Object progress = call(handle, "getAdvancements");
        invoke(method(progress.getClass(), "reload", type("server.ServerAdvancementManager")),
                progress, call(server, "getAdvancements"));
        invoke(method(progress.getClass(), "flushDirty", player, boolean.class), progress, handle, false);
        Object recipes = call(handle, "getRecipeBook");
        invoke(method(recipes.getClass(), "sendInitialRecipeBook", player), recipes, handle);
        call(handle, "resetSentInfo");
        call(handle, "onUpdateAbilities");
        invoke(method(type("server.players.PlayerList"), "sendAllPlayerInfo", player),
                call(server, "getPlayerList"), handle);
        p.getActivePotionEffects().forEach(effect -> p.sendPotionEffectChange(p, effect));
        p.sendHealthUpdate();
        p.updateInventory();
    }

    private static Class<?> type(String name) { return typeOf("net.minecraft." + name); }

    private static Class<?> typeOf(String name) {
        try { return Class.forName(name, false, RecoveryPlayerNative.class.getClassLoader()); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    private static Object call(Object target, String name) {
        return invoke(method(target.getClass(), name), target);
    }

    private static Object invoke(Method method, Object target, Object... args) {
        try { return method.invoke(target, args); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(method.toString(), e); }
    }

    private static Method method(Class<?> type, String name, Class<?>... args) {
        try { return type.getMethod(name, args); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(type.getName() + "." + name, e); }
    }

    private static Method declared(Class<?> type, String name) {
        try {
            Method result = type.getDeclaredMethod(name);
            result.setAccessible(true);
            return result;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    private static Field field(Class<?> type, String name) {
        try {
            Field result = type.getDeclaredField(name);
            result.setAccessible(true);
            return result;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    private static Object value(Field field, Object target) {
        try { return field.get(target); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(field.toString(), e); }
    }

    private static Object constant(Class<?> type, String name) { return value(field(type, name), null); }
}
