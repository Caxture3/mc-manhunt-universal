package com.caxture.manhuntuniversal.protocol;

import java.util.Arrays;
import java.util.List;

/** Independent, optional server-to-client channel. Unrecognized messages keep vanilla rendering. */
public enum LocatorBarStyle {
    HIDDEN("hidden", 0), COLOR("color", 1), HEAD("head", 2);

    public static final String CHANNEL = "manhuntuniversal:locator_style";
    public static final List<String> OPTIONS = Arrays.stream(values()).map(LocatorBarStyle::id).toList();
    private final String id;
    private final byte code;

    LocatorBarStyle(String id, int code) {
        this.id = id;
        this.code = (byte) code;
    }

    public String id() { return id; }
    public byte code() { return code; }
    public boolean enabled() { return this != HIDDEN; }

    public static LocatorBarStyle parse(Object id) {
        for (var style : values()) if (style.id.equals(id)) return style;
        throw new IllegalArgumentException("Expected one of " + OPTIONS);
    }

    public static LocatorBarStyle decode(byte code) {
        for (var style : values()) if (style.code == code) return style;
        return COLOR;
    }
}
