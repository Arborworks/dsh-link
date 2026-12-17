package dev.danielstephenson.arbor.dshlink;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Data shared by all of one tenant's servers, through dsh-api (contract section 5). Other mods get it with
 * {@code context.services().lookup(SharedStore.class)} and list {@code dsh-link} in {@code depends} (or
 * {@code optional-depends}). Every method returns at once; the future completes on a background thread, so
 * to touch the world from it, hop back to the server thread with the scheduler (or a tick listener).
 *
 * <p>Namespaces are {@code homes}, {@code warps}, {@code profiles} and {@code mod:<modid>}; values are JSON
 * objects (maps of strings, numbers, booleans, lists, maps) of at most 16 KiB. A future fails with
 * {@link StoreException} when the store is unavailable, the namespace is refused or a version check fails
 * ({@link VersionConflict}).
 */
public interface SharedStore {
    /** A stored value with its version (for compare-and-set) and last-update time (ISO-8601). */
    record Versioned(Map<String, Object> value, long version, String updatedAt) {}

    /** A key and its version, from {@link #list}. */
    record KeyInfo(String key, long version) {}

    /** True once dsh-api accepted this server and the tenant enabled shared data. */
    boolean available();

    /** The value, or empty if the key does not exist. */
    CompletableFuture<Optional<Versioned>> get(String namespace, String key);

    /**
     * Stores {@code value}; with {@code ifVersion} non-null only if the stored version is still that one
     * (null means "no check"), else the future fails with {@link VersionConflict}.
     */
    CompletableFuture<Versioned> put(String namespace, String key, Map<String, Object> value, Long ifVersion);

    /** True if something was deleted. */
    CompletableFuture<Boolean> delete(String namespace, String key);

    /** Keys of a namespace that start with {@code prefix} (empty for all), at most {@code limit}. */
    CompletableFuture<List<KeyInfo>> list(String namespace, String prefix, int limit);

    /**
     * A store call failed; {@link #code()} is the API's error code ({@code http_<status>} if it gave none), or one
     * of dsh-link's own: {@code unavailable}, {@code bad_namespace}, {@code opted_out}.
     */
    class StoreException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String code;

        public StoreException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** The {@code if_version} did not match (HTTP 409). */
    class VersionConflict extends StoreException {
        private static final long serialVersionUID = 1L;

        public VersionConflict(String message) {
            super("version_conflict", message);
        }
    }
}
