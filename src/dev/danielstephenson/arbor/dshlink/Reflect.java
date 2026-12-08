package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.Events;
import dev.danielstephenson.arbor.api.Server;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Optional Arbor API methods (added after this mod's compile-time API) are found by name at run time, so
 * one dsh-link jar works with an older and a newer Arbor. A missing method means the fallback is used.
 */
final class Reflect {
    private Reflect() {}

    /** {@code events.<method>(Consumer)} if the loader has it; true if registered. */
    static boolean listen(Events events, String method, Consumer<Object> listener) {
        try {
            Method m = Events.class.getMethod(method, Consumer.class);
            m.invoke(events, listener);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** A no-argument public method's result, if the object has it. */
    static Optional<Object> call(Object target, String method) {
        if (target == null) {
            return Optional.empty();
        }
        try {
            Method m = target.getClass().getMethod(method);
            m.setAccessible(true);
            return Optional.ofNullable(m.invoke(target));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** {@code server.stats()} if the loader has it (Arbor's stats addition; names of its accessors are probed). */
    static Optional<Object> stats(Server server) {
        try {
            return Optional.ofNullable(Server.class.getMethod("stats").invoke(server));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Optional.empty();
        }
    }

    static boolean hasStats() {
        try {
            Server.class.getMethod("stats");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    static Optional<Double> number(Object target, String... names) {
        for (String n : names) {
            Optional<Object> v = call(target, n);
            if (v.isPresent() && v.get() instanceof Number num) {
                return Optional.of(num.doubleValue());
            }
        }
        return Optional.empty();
    }
}
