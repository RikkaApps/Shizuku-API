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
    /**
     * Linked to [binder] alone: one shared by every binder reported the death of one replaced
     * since, when it came late, as that of the service connected now.
     */
    private IBinder.DeathRecipient deathRecipient;

    public ShizukuServiceConnection(Shizuku.UserServiceArgs args) {
        this.componentName = args.componentName;
    }

    private boolean dead = false;

    public synchronized void addConnection(@Nullable ServiceConnection conn) {
        if (conn != null) {
            connections.add(conn);
        }
    }

    /** Removes [conn], and returns whether none is left. */
    public synchronized boolean removeConnection(@Nullable ServiceConnection conn) {
        if (conn != null) {
            connections.remove(conn);
        }
        return connections.isEmpty();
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
        final IBinder.DeathRecipient oldRecipient;
        IBinder.DeathRecipient recipient = null;
        synchronized (this) {
            snapshot = new HashSet<>(connections);
            oldBinder = this.binder;
            oldRecipient = deathRecipient;
            this.binder = binder;
            if (oldBinder != binder) {
                recipient = () -> diedOf(binder);
                deathRecipient = recipient;
            }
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
        if (oldBinder != null && oldRecipient != null) {
            try {
                oldBinder.unlinkToDeath(oldRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        try {
            binder.linkToDeath(recipient, 0);
        } catch (RemoteException e) {
            // Dead before it could be linked, so nothing else will report it.
            diedOf(binder);
        }
    }

    /** The death of [of]: reported only while it is the service connected. */
    private void diedOf(IBinder of) {
        died(of);
    }

    @Override
    public void died() {
        died(null);
    }

    /** The service died: [expected], when given, is the binder that did. */
    private void died(@Nullable IBinder expected) {
        final Set<ServiceConnection> snapshot;
        final IBinder oldBinder;
        final IBinder.DeathRecipient oldRecipient;
        synchronized (this) {
            // Checked under the lock the binder is replaced under: a late death of one replaced
            // since is not the death of the one connected now.
            if (expected != null && this.binder != expected) return;
            oldBinder = this.binder;
            oldRecipient = deathRecipient;
            this.binder = null;
            deathRecipient = null;
            if (dead) return;
            dead = true;
            snapshot = new HashSet<>(connections);
            connections.clear();
        }
        // Out of the cache now and not after the callbacks: a bind from onServiceDisconnected, the
        // usual way to reconnect, would otherwise get this dead connection back, and the death
        // of the service it then connects would never be reported.
        ShizukuServiceConnections.remove(this);
        if (oldBinder != null && oldRecipient != null) {
            try {
                oldBinder.unlinkToDeath(oldRecipient, 0);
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
