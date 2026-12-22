package rikka.rish;

import android.annotation.SuppressLint;
import android.os.IBinder;
import android.util.Log;

public class RishConfig {

    private static final String TAG = "RISHConfig";

    static final int TRANSACTION_createHost = 0;
    static final int TRANSACTION_setWindowSize = 1;
    static final int TRANSACTION_getExitCode = 2;

    private static IBinder binder;
    private static String interfaceToken;
    private static int transactionCodeStart;
    private static String libraryPath;

    static IBinder getBinder() {
        return binder;
    }

    static String getInterfaceToken() {
        return interfaceToken;
    }

    static int getTransactionCode(int code) {
        return transactionCodeStart + code;
    }

    public static void setLibraryPath(String path) {
        libraryPath = path;
    }

    private static boolean libraryLoaded;

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private static synchronized void loadLibrary() {
        if (libraryLoaded) {
            return;
        }
        if (libraryPath == null) {
            System.loadLibrary("rish");
        } else {
            try {
                System.load(libraryPath + "/librish.so");
            } catch (LinkageError e) {
                try {
                    System.loadLibrary("rish");
                } catch (LinkageError ignored) {
                    // The first says what is wrong with the library.
                    throw e;
                }
            }
        }
        libraryLoaded = true;
    }

    /**
     * Before a session: makes sure the library is there, trying once more if it could not be
     * loaded when the server started.
     *
     * @throws IllegalStateException if it can't be loaded, which the client is told
     */
    static void requireLibrary() {
        try {
            loadLibrary();
        } catch (LinkageError e) {
            Log.e(TAG, "librish.so can't be loaded", e);
            throw new IllegalStateException("rish can't run on this device: " + e.getMessage());
        }
    }

    public static void init(String interfaceToken, int transactionCodeStart) {
        Log.d(TAG, "init (server) " + interfaceToken + " " + transactionCodeStart);
        RishConfig.interfaceToken = interfaceToken;
        RishConfig.transactionCodeStart = transactionCodeStart;
        try {
            // Now, while the files the server was started from are there: an update of the app
            // takes them away.
            loadLibrary();
        } catch (LinkageError e) {
            // Only rish needs it: without it the server ran for no app at all.
            Log.e(TAG, "librish.so can't be loaded, rish will not work", e);
        }
    }

    public static void init(IBinder binder, String interfaceToken, int transactionCodeStart) {
        Log.d(TAG, "init (client) " + binder + " " + interfaceToken + " " + transactionCodeStart);
        RishConfig.binder = binder;
        RishConfig.interfaceToken = interfaceToken;
        RishConfig.transactionCodeStart = transactionCodeStart;
        loadLibrary();
    }
}
