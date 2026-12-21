package moe.shizuku.server;

interface IRemoteProcess {

    ParcelFileDescriptor getOutputStream();

    ParcelFileDescriptor getInputStream();

    ParcelFileDescriptor getErrorStream();

    int waitFor();

    int exitValue();

    void destroy();

    boolean alive();

    boolean waitForTimeout(long timeout, String unit);

    /**
     * Has [callback] called, one way and with its first transaction code, once the process has
     * ended. False when that will not happen, as from a server that does not know this call.
     */
    boolean notifyExit(IBinder callback);
}
