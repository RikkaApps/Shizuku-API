package rikka.shizuku.server.util;


import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class ParcelFileDescriptorUtil {

    public static ParcelFileDescriptor pipeFrom(InputStream inputStream) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor readSide = pipe[0];
        ParcelFileDescriptor writeSide = pipe[1];

        try {
            new TransferThread(inputStream, new ParcelFileDescriptor.AutoCloseOutputStream(writeSide))
                    .start();
        } catch (Throwable t) {
            try { readSide.close(); } catch (IOException ignored) {}
            try { writeSide.close(); } catch (IOException ignored) {}
            throw t;
        }

        return readSide;
    }

    public static ParcelFileDescriptor pipeTo(OutputStream outputStream) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor readSide = pipe[0];
        ParcelFileDescriptor writeSide = pipe[1];

        try {
            new TransferThread(new ParcelFileDescriptor.AutoCloseInputStream(readSide), outputStream)
                    .start();
        } catch (Throwable t) {
            try { readSide.close(); } catch (IOException ignored) {}
            try { writeSide.close(); } catch (IOException ignored) {}
            throw t;
        }

        return writeSide;
    }

    public static class TransferThread extends Thread {
        final InputStream mIn;
        final OutputStream mOut;

        public TransferThread(InputStream in, OutputStream out) {
            super("ParcelFileDescriptor Transfer Thread");
            mIn = in;
            mOut = out;
            setDaemon(true);
        }

        @Override
        public void run() {
            byte[] buf = new byte[8192];
            int len;

            try {
                while ((len = mIn.read(buf)) != -1) {
                    if (len > 0) {
                        mOut.write(buf, 0, len);
                        mOut.flush();
                    }
                }
            } catch (IOException e) {
                Log.e("TransferThread", Log.getStackTraceString(e));
            } finally {
                try {
                    mIn.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                try {
                    mOut.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
            }
        }
    }
}
