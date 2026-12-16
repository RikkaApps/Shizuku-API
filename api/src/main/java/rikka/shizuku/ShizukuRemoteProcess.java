package rikka.shizuku;

import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.ArraySet;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import moe.shizuku.server.IRemoteProcess;

public class ShizukuRemoteProcess extends Process implements Parcelable {

    private static final Set<ShizukuRemoteProcess> CACHE = Collections.synchronizedSet(new ArraySet<>());

    private static final String TAG = "ShizukuRemoteProcess";

    /**
     * Never cleared, also not when the remote process dies: a call on a dead binder fails with a
     * RemoteException that every method here handles, while a field cleared from a binder thread
     * failed with a NullPointerException in whichever method was running.
     */
    private final IRemoteProcess remote;
    private OutputStream os;
    private InputStream is;
    private InputStream es;

    ShizukuRemoteProcess(IRemoteProcess remote) {
        this.remote = remote;

        // The reference to the binder object must be hold. Added before the death is listened for,
        // or a process that dies in between would be removed first and then stay in here.
        CACHE.add(this);

        try {
            this.remote.asBinder().linkToDeath((IBinder.DeathRecipient) () -> {
                Log.v(TAG, "remote process is dead");

                CACHE.remove(ShizukuRemoteProcess.this);
            }, 0);
        } catch (RemoteException e) {
            Log.e(TAG, "linkToDeath", e);
            CACHE.remove(this);
        }
    }

    @Override
    public synchronized OutputStream getOutputStream() {
        if (os == null) {
            try {
                os = new ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return os;
    }

    @Override
    public synchronized InputStream getInputStream() {
        if (is == null) {
            try {
                is = new ParcelFileDescriptor.AutoCloseInputStream(remote.getInputStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return is;
    }

    @Override
    public synchronized InputStream getErrorStream() {
        if (es == null) {
            try {
                es = new ParcelFileDescriptor.AutoCloseInputStream(remote.getErrorStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return es;
    }

    @Override
    public int waitFor() throws InterruptedException {
        try {
            int code = remote.waitFor();
            CACHE.remove(this);
            return code;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public int exitValue() {
        try {
            return remote.exitValue();
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void destroy() {
        CACHE.remove(this);
        try {
            remote.destroy();
        } catch (DeadObjectException e) {
            // The server is gone, and the process with it.
            Log.v(TAG, "destroy: remote process is already dead");
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    public boolean alive() {
        try {
            return remote.alive();
        } catch (DeadObjectException e) {
            return false;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    public boolean waitForTimeout(long timeout, TimeUnit unit) throws InterruptedException {
        try {
            boolean exited = remote.waitForTimeout(timeout, unit.toString());
            if (exited) {
                CACHE.remove(this);
            }
            return exited;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    public IBinder asBinder() {
        return remote.asBinder();
    }

    private ShizukuRemoteProcess(Parcel in) {
        remote = IRemoteProcess.Stub.asInterface(in.readStrongBinder());
    }

    public static final Creator<ShizukuRemoteProcess> CREATOR = new Creator<ShizukuRemoteProcess>() {
        @Override
        public ShizukuRemoteProcess createFromParcel(Parcel in) {
            return new ShizukuRemoteProcess(in);
        }

        @Override
        public ShizukuRemoteProcess[] newArray(int size) {
            return new ShizukuRemoteProcess[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeStrongBinder(remote.asBinder());
    }
}
