package com.caxture.manhuntuniversal.api.tracking;
import com.caxture.manhuntuniversal.api.WorldPosition;
import java.util.*;
import com.caxture.manhuntuniversal.api.locating.StructureBounds;
public record LocateResult(Status status, Optional<WorldPosition> position, String source, String detail,
                           Optional<StructureBounds> bounds) {
    public LocateResult(Status status, Optional<WorldPosition> position, String source, String detail) {
        this(status, position, source, detail, Optional.empty());
    }
    public OptionalDouble distanceFrom(WorldPosition origin) {
        if (position.isEmpty() || !position.get().worldId().equals(origin.worldId())) return OptionalDouble.empty();
        var p = position.get();
        return OptionalDouble.of(Math.hypot(Math.hypot(origin.x()-p.x(), origin.z()-p.z()), origin.y()-p.y()));
    }
    public static LocateResult found(WorldPosition position, String source, StructureBounds bounds) {
        return new LocateResult(Status.FOUND, Optional.of(position), source, "", Optional.of(bounds));
    }
    public enum Status { FOUND, NOT_FOUND, USE_CORE, FAILED }
    public LocateResult { Objects.requireNonNull(status); Objects.requireNonNull(position); Objects.requireNonNull(source); Objects.requireNonNull(detail);
        if (bounds.isPresent() && (position.isEmpty() || !position.get().worldId().equals(bounds.get().worldId())))
            throw new IllegalArgumentException("Structure bounds require a matching world");
        if ((status == Status.FOUND) != position.isPresent()) throw new IllegalArgumentException("Only FOUND carries a position"); }
    public static LocateResult found(WorldPosition position, String source) { return new LocateResult(Status.FOUND, Optional.of(position), source, ""); }
    public static LocateResult notFound(String detail) { return new LocateResult(Status.NOT_FOUND, Optional.empty(), "", detail); }
    public static LocateResult core() { return new LocateResult(Status.USE_CORE, Optional.empty(), "core", ""); }
    public static LocateResult failed(String detail) { return new LocateResult(Status.FAILED, Optional.empty(), "", detail); }
}
