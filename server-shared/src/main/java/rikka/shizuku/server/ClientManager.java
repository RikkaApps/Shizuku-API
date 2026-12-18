package rikka.shizuku.server;

import android.os.IBinder;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import moe.shizuku.server.IShizukuApplication;
import rikka.shizuku.server.util.Logger;

public class ClientManager<ConfigMgr extends ConfigManager> {

    protected static final Logger LOGGER = new Logger("UserServiceRecord");

    private final ConfigMgr configManager;
    private final Map<Long, ClientRecord> clientRecords = new ConcurrentHashMap<>();

    public ClientManager(ConfigMgr configManager) {
        this.configManager = configManager;
    }

    public ConfigMgr getConfigManager() {
        return configManager;
    }

    private static long key(int uid, int pid) {
        return (((long) uid) << 32) | (pid & 0xffffffffL);
    }

    public List<ClientRecord> findClients(int uid) {
        List<ClientRecord> res = new ArrayList<>();
        for (ClientRecord clientRecord : clientRecords.values()) {
            if (clientRecord.uid == uid) {
                res.add(clientRecord);
            }
        }
        return res;
    }

    public ClientRecord findClient(int uid, int pid) {
        return clientRecords.get(key(uid, pid));
    }

    public ClientRecord requireClient(int callingUid, int callingPid) {
        return requireClient(callingUid, callingPid, false);
    }

    public ClientRecord requireClient(int callingUid, int callingPid, boolean requiresPermission) {
        ClientRecord clientRecord = findClient(callingUid, callingPid);
        if (clientRecord == null) {
            LOGGER.w("Caller (uid %d, pid %d) is not an attached client", callingUid, callingPid);
            throw new IllegalStateException("Not an attached client");
        }
        if (requiresPermission && !clientRecord.allowed) {
            throw new SecurityException("Caller has no permission");
        }
        return clientRecord;
    }

    public ClientRecord addClient(int uid, int pid, IShizukuApplication client, String packageName, int apiVersion) {
        ClientRecord clientRecord = new ClientRecord(uid, pid, client, packageName, apiVersion);

        ConfigPackageEntry entry = configManager.find(uid);
        if (entry != null && entry.isAllowed()) {
            clientRecord.allowed = true;
        }

        long clientKey = key(uid, pid);
        IBinder binder = client.asBinder();
        IBinder.DeathRecipient deathRecipient = () -> clientRecords.remove(clientKey, clientRecord);
        clientRecord.deathRecipient = deathRecipient;
        try {
            binder.linkToDeath(deathRecipient, 0);
        } catch (RemoteException e) {
            LOGGER.w(e, "addClient: linkToDeath failed");
            return null;
        }

        clientRecords.put(clientKey, clientRecord);

        // Read again now that the record can be found: an answer given since the first read went
        // to the records there were then, and this one was not among them. Under the lock the
        // config is changed with: an answer given between the read and the write here would be
        // overwritten by the state before it.
        synchronized (configManager) {
            entry = configManager.find(uid);
            if (entry != null) {
                clientRecord.allowed = entry.isAllowed();
            }
        }
        if (!binder.isBinderAlive()) {
            // It may have died before the record was there for its death to remove.
            clientRecords.remove(clientKey, clientRecord);
        }
        return clientRecord;
    }
}


