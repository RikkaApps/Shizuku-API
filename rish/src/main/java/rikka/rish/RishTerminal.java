package rikka.rish;

import android.os.Parcel;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class RishTerminal {

    private static final String TAG = "RishTerminal";

    /** What [waitForWindowSizeChange] answers when it cannot wait. */
    private static final long WAIT_FAILED = -1;

    public static int getFd(FileDescriptor[] fileDescriptor, int i) {
        if (fileDescriptor == null) {
            return -1;
        }
        return FileDescriptors.getFd(fileDescriptor[i]);
    }

    public static void closeFd(FileDescriptor[] fileDescriptor, int i) {
        if (fileDescriptor == null) {
            return;
        }
        FileDescriptors.closeSilently(fileDescriptor[i]);
    }

    private final String[] argv;
    private final byte tty;
    private FileDescriptor[] stdin;
    private FileDescriptor[] stdout;
    private FileDescriptor[] stderr;
    private int ttyFd = -1;
    private int exitCode;

    public RishTerminal(String[] argv) throws ErrnoException, RemoteException {
        this.argv = argv;
        this.tty = prepare();

        createHost();
    }

    private void createHost() throws ErrnoException, RemoteException {
        Log.d(TAG, "createHost");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();

        List<String> list = new ArrayList<>();
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            list.add(entry.getKey() + "=" + entry.getValue());
        }
        String[] env = list.toArray(new String[0]);

        String dir = new File("").getAbsolutePath();

        try {
            data.writeInterfaceToken(RishConfig.getInterfaceToken());
            data.writeByte(tty);
            stdin = Os.pipe();
            data.writeFileDescriptor(stdin[0]);
            stdout = Os.pipe();
            data.writeFileDescriptor(stdout[1]);
            if ((tty & RishConstants.ATTY_ERR) == 0) {
                stderr = Os.pipe();
                data.writeFileDescriptor(stderr[1]);
            }
            data.writeStringArray(argv);
            data.writeStringArray(env);
            data.writeString(dir);
            RishConfig.getBinder().transact(RishConfig.getTransactionCode(RishConfig.TRANSACTION_createHost), data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();

            closeFd(stdin, 0);
            closeFd(stdout, 1);
            closeFd(stderr, 1);
        }
    }

    public void start() {
        Log.d(TAG, "start");

        ttyFd = start(tty, getFd(stdin, 1), getFd(stdout, 0), getFd(stderr, 0));

        if (ttyFd != -1) {
            Thread thread = new Thread(() -> {
                while (true) {
                    Log.d(TAG, "waitForWindowSizeChange");

                    long size = waitForWindowSizeChange(ttyFd);
                    if (size == WAIT_FAILED) {
                        // It would fail the same way at once, over and over.
                        Log.w(TAG, "Cannot wait for window size changes");
                        return;
                    }
                    if (size == 0) {
                        continue;
                    }
                    try {
                        setWindowSize(size);
                    } catch (Throwable e) {
                        Log.w(TAG, Log.getStackTraceString(e));
                    }
                }
            }, "rish-window-size");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void setWindowSize(long size) throws RemoteException {
        Log.d(TAG, "setWindowSize");

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();

        try {
            data.writeInterfaceToken(RishConfig.getInterfaceToken());
            data.writeLong(size);
            RishConfig.getBinder().transact(RishConfig.getTransactionCode(RishConfig.TRANSACTION_setWindowSize), data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private int requestExitCode() throws RemoteException {
        Log.d(TAG, "requestExitCode");

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();

        try {
            data.writeInterfaceToken(RishConfig.getInterfaceToken());
            RishConfig.getBinder().transact(RishConfig.getTransactionCode(RishConfig.TRANSACTION_getExitCode), data, reply, 0);
            reply.readException();
            int code = reply.readInt();
            // A server started before the manager was updated has forgotten the process by now, or
            // not waited for it yet. It never reported a code, and that has always been a 0 here.
            return code == -1 || code == Integer.MAX_VALUE ? 0 : code;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public int waitFor() {
        Log.d(TAG, "waitFor");

        waitForProcessExit();
        try {
            exitCode = requestExitCode();
        } catch (Throwable e) {
            Log.w(TAG, Log.getStackTraceString(e));
            exitCode = -1;
        }
        return exitCode;
    }

    public int getExitCode() {
        return exitCode;
    }

    private static native byte prepare();

    private static native int start(byte tty, int stdin, int stdout, int stderr);

    private static native long waitForWindowSizeChange(int fd);

    private static native void waitForProcessExit();
}
