package rikka.shizuku.server.util;

import android.os.Handler;
import android.os.Looper;


public class HandlerUtil {

    private static Handler mainHandler;

    public static void setMainHandler(Handler mainHandler) {
        HandlerUtil.mainHandler = mainHandler;
    }

    public static Handler getMainHandler() {
        if (mainHandler == null) {
            throw new IllegalStateException("Please call setMainHandler first");
        }
        return HandlerUtil.mainHandler;
    }
}
