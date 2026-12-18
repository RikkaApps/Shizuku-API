package rikka.shizuku;

import androidx.annotation.NonNull;

import java.util.HashMap;
import java.util.Map;

class ShizukuServiceConnections {

    /** Guarded by this class. */
    private static final Map<String, ShizukuServiceConnection> CACHE = new HashMap<>();

    @NonNull
    static synchronized ShizukuServiceConnection get(Shizuku.UserServiceArgs args) {
        String key = args.tag != null ? args.tag : args.componentName.getClassName();
        ShizukuServiceConnection connection = CACHE.get(key);

        if (connection == null) {
            connection = new ShizukuServiceConnection(args);
            CACHE.put(key, connection);
        }
        return connection;
    }

    static synchronized void remove(ShizukuServiceConnection connection) {
        CACHE.values().removeIf(cached -> cached == connection);
    }
}
