package com.caxture.manhuntuniversal.config;

import com.caxture.manhuntuniversal.protocol.LocatorBarStyle;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

public final class ConfigurationValues {
    private final EnumMap<IntConfigKey, Integer> integers;
    private final EnumMap<BooleanConfigKey, Boolean> booleans;
    private final EnumMap<DecimalConfigKey, Double> decimals;
    public static final String LOCATOR_KEY = "bar-locator-style";
    private final LocatorBarStyle locatorStyle;
    private final PlayerStartPositions startPositions;

    private ConfigurationValues(
            Map<IntConfigKey, Integer> integers,
            Map<BooleanConfigKey, Boolean> booleans,
            Map<DecimalConfigKey, Double> decimals, PlayerStartPositions startPositions, LocatorBarStyle locatorStyle
    ) {
        this.integers = new EnumMap<>(integers);
        this.booleans = new EnumMap<>(booleans);
        this.decimals = new EnumMap<>(decimals);
        this.locatorStyle = Objects.requireNonNull(locatorStyle);
        this.startPositions = Objects.requireNonNull(startPositions);
    }

    public static ConfigurationValues defaults() {
        EnumMap<IntConfigKey, Integer> integers = new EnumMap<>(IntConfigKey.class);
        for (IntConfigKey key : IntConfigKey.values()) {
            integers.put(key, key.defaultValue());
        }
        EnumMap<BooleanConfigKey, Boolean> booleans = new EnumMap<>(BooleanConfigKey.class);
        for (BooleanConfigKey key : BooleanConfigKey.values()) {
            booleans.put(key, key.defaultValue());
        }
        EnumMap<DecimalConfigKey, Double> decimals = new EnumMap<>(DecimalConfigKey.class);
        for (DecimalConfigKey key : DecimalConfigKey.values()) {
            decimals.put(key, key.defaultValue());
        }
        return new ConfigurationValues(integers, booleans, decimals, PlayerStartPositions.defaults(), LocatorBarStyle.HEAD);
    }

    public static ConfigurationValues fromRaw(Map<String, Object> raw, Consumer<String> warning) {
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(warning, "warning");
        ConfigurationValues defaults = defaults();
        EnumMap<IntConfigKey, Integer> integers = new EnumMap<>(IntConfigKey.class);
        EnumMap<BooleanConfigKey, Boolean> booleans = new EnumMap<>(BooleanConfigKey.class);
        EnumMap<DecimalConfigKey, Double> decimals = new EnumMap<>(DecimalConfigKey.class);

        for (IntConfigKey key : IntConfigKey.values()) {
            Object candidate = raw.get(key.configKey());
            if (isIntegerNumber(candidate)
                    && ((Number) candidate).longValue() >= Integer.MIN_VALUE
                    && ((Number) candidate).longValue() <= Integer.MAX_VALUE
                    && key.valid(((Number) candidate).intValue())) {
                integers.put(key, ((Number) candidate).intValue());
            } else {
                integers.put(key, defaults.get(key));
                warning.accept(key.configKey());
            }
        }
        for (BooleanConfigKey key : BooleanConfigKey.values()) {
            Object candidate = raw.get(key.configKey());
            if (candidate instanceof Boolean value) {
                booleans.put(key, value);
            } else {
                booleans.put(key, defaults.get(key));
                warning.accept(key.configKey());
            }
        }
        for (DecimalConfigKey key : DecimalConfigKey.values()) {
            Object candidate = raw.get(key.configKey());
            if (candidate instanceof Number value && key.valid(value.doubleValue())) {
                decimals.put(key, value.doubleValue());
            } else {
                decimals.put(key, defaults.get(key));
                warning.accept(key.configKey());
            }
        }
        PlayerStartPositions positions;
        try { positions = raw.get(PlayerStartPositions.KEY) instanceof Map<?,?> map ? PlayerStartPositions.fromMap(map) : PlayerStartPositions.defaults(); }
        catch(RuntimeException error){positions=PlayerStartPositions.defaults();warning.accept(PlayerStartPositions.KEY);}
        LocatorBarStyle style = defaults.locatorStyle;
        if (raw.containsKey(LOCATOR_KEY)) {
            try {
                style = LocatorBarStyle.parse(raw.get(LOCATOR_KEY));
            } catch (IllegalArgumentException invalid) {
                warning.accept(LOCATOR_KEY);
            }
        }
        return new ConfigurationValues(integers, booleans, decimals, positions, style);
    }

    private static boolean isIntegerNumber(Object candidate) {
        return candidate instanceof Byte
                || candidate instanceof Short
                || candidate instanceof Integer
                || candidate instanceof Long;
    }

    public int get(IntConfigKey key) {
        return integers.get(Objects.requireNonNull(key, "key"));
    }

    public boolean get(BooleanConfigKey key) {
        return booleans.get(Objects.requireNonNull(key, "key"));
    }

    public double get(DecimalConfigKey key) {
        return decimals.get(Objects.requireNonNull(key, "key"));
    }

    public ConfigurationValues with(IntConfigKey key, int value) {
        Objects.requireNonNull(key, "key");
        if (!key.valid(value)) {
            throw new IllegalArgumentException("Value outside range for " + key.configKey());
        }
        EnumMap<IntConfigKey, Integer> updated = new EnumMap<>(integers);
        updated.put(key, value);
        return new ConfigurationValues(updated, booleans, decimals, startPositions, locatorStyle);
    }

    public ConfigurationValues with(BooleanConfigKey key, boolean value) {
        Objects.requireNonNull(key, "key");
        EnumMap<BooleanConfigKey, Boolean> updated = new EnumMap<>(booleans);
        updated.put(key, value);
        return new ConfigurationValues(integers, updated, decimals, startPositions, locatorStyle);
    }

    public ConfigurationValues with(DecimalConfigKey key, double value) {
        Objects.requireNonNull(key, "key");
        if (!key.valid(value)) {
            throw new IllegalArgumentException("Value outside range for " + key.configKey());
        }
        EnumMap<DecimalConfigKey, Double> updated = new EnumMap<>(decimals);
        updated.put(key, value);
        return new ConfigurationValues(integers, booleans, updated, startPositions, locatorStyle);
    }

    public PlayerStartPositions playerStartPositions(){return startPositions;}
    public ConfigurationValues with(PlayerStartPositions positions){return new ConfigurationValues(integers,booleans,decimals,positions,locatorStyle);}

    public LocatorBarStyle locatorStyle() { return locatorStyle; }

    public ConfigurationValues with(LocatorBarStyle style) {
        return new ConfigurationValues(integers, booleans, decimals, startPositions, style);
    }

    public TrackingSettings trackingSettings() {
        return new TrackingSettings(
                get(IntConfigKey.TRACKING_RETARGET_DISTANCE_BLOCKS),
                get(IntConfigKey.TRACKING_RETARGET_COOLDOWN_SECONDS),
                get(IntConfigKey.TRACKING_SEARCH_RADIUS_BLOCKS));
    }

    public RunnerStructureUnlockTimes runnerStructureUnlockTimes() {
        return new RunnerStructureUnlockTimes(
                get(IntConfigKey.RUNNER_STRUCTURE_TRACKER_UNLOCK_TIME_VILLAGE),
                get(IntConfigKey.RUNNER_STRUCTURE_TRACKER_UNLOCK_TIME_BASTION_REMNANT),
                get(IntConfigKey.RUNNER_STRUCTURE_TRACKER_UNLOCK_TIME_NETHER_FORTRESS),
                get(IntConfigKey.RUNNER_STRUCTURE_TRACKER_UNLOCK_TIME_TRIAL_CHAMBERS));
    }
}
