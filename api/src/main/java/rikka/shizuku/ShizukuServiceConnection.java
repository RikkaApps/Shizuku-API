package rikka.shizuku;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;

import androidx.annotation.Nullable;

import java.util.HashSet;
import java.util.Set;

import moe.shizuku.server.IShizukuServiceConnection;

class ShizukuServiceConnection extends IShizukuServiceConnection.Stub {

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private final Set<ServiceConnection> connections = new HashSet<>();
    private final ComponentName componentName;
    private IBinder binder;
    private final IBinder.DeathRecipient deathRecipient = this::died;

    public ShizukuServiceConnection(Shizuku.UserServiceArgs args) {
        this.componentName = args.componentName;
    }

    private boolean dead = false;

    public synchronized void addConnection(@Nullable ServiceConnection conn) {
        if (conn != null) {
            connections.add(conn);
        }
    }

    public synchronized void removeConnection(@Nullable ServiceConnection conn) {
        if (conn != null) {
            connections.remove(conn);
        }
    }

    public synchronized void clearConnections() {
        connections.clear();
    }

    @Override
    public void connected(IBinder binder) {
        if (binder == null) {
            return;
        }

        final Set<ServiceConnection> snapshot;
        final IBinder oldBinder;
        synchronized (this) {
            snapshot = new HashSet<>(connections);
            oldBinder = this.binder;
            this.binder = binder;
            // A connection that was bound again after its service died: the death of this
            // service has to be reported too.
            dead = false;
        }
        MAIN_HANDLER.post(() -> {
            for (ServiceConnection conn : snapshot) {
                conn.onServiceConnected(componentName, binder);
            }
        });

        // The server says "connected" again at every bind, with the binder there already is. Linked
        // once for each binder, or its death is reported as many times as it was linked.
        if (oldBinder == binder) {
            return;
        }
        if (oldBinder != null) {
            try {
                oldBinder.unlinkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        try {
            binder.linkToDeath(deathRecipient, 0);
        } catch (RemoteException e) {
            // Dead before it could be linked, so nothing else will report it.
            died();
        }
    }

    @Override
    public void died() {
        final Set<ServiceConnection> snapshot;
        final IBinder oldBinder;
        synchronized (this) {
            oldBinder = this.binder;
            this.binder = null;
            if (dead) return;
            dead = true;
            snapshot = new HashSet<>(connections);
            connections.clear();
        }
        // Out of the cache now and not after the callbacks: a bind from onServiceDisconnected, the
        // usual way to reconnect, would otherwise get this dead connection back, and the death
        // of the service it then connects would never be reported.
        ShizukuServiceConnections.remove(this);
        if (oldBinder != null) {
            try {
                oldBinder.unlinkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }

        MAIN_HANDLER.post(() -> {
            for (ServiceConnection conn : snapshot) {
                conn.onServiceDisconnected(componentName);
            }
        });
    }
}
