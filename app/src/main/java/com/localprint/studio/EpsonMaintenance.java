package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** L3150 head cleaning and nozzle checks through the printer's ESC/P-R remote mode. */
final class EpsonMaintenance {
    enum Action { CLEAN_HEAD, NOZZLE_CHECK }

    private EpsonMaintenance() { }

    static boolean isSupportedModel(String model) {
        return "Epson L3150 Series".equalsIgnoreCase(model) || "Epson L3150".equalsIgnoreCase(model);
    }

    static void send(Action action, EpsonDirectPrint.Connector connector) throws IOException {
        byte[] command = buildJob(action);
        boolean started = false;
        try (Socket socket = connector.connect()) {
            OutputStream output = socket.getOutputStream();
            started = true;
            output.write(command);
            output.flush();
            socket.shutdownOutput();
        } catch (IOException failure) {
            if (started) {
                throw new IOException("无法确认打印机是否收到维护命令。请查看设备状态后再重试。", failure);
            }
            throw failure;
        }
    }

    // Wire fields: Epson ESC/P-R driver 1.8.8, epsMakeMainteCmd (EPS_MNT_CLEANING/EPS_MNT_NOZZLE).
    static byte[] buildJob(Action action) throws IOException {
        Objects.requireNonNull(action);
        ByteArrayOutputStream job = new ByteArrayOutputStream(128);
        job.write(new byte[]{0, 0, 0, 27, 1});
        job.write("@EJL 1284.4\n@EJL     \n".getBytes(StandardCharsets.US_ASCII));
        reset(job);
        enter(job);
        if (action == Action.CLEAN_HEAD) {
            remote(job, "CH", 0, 0);
            leave(job);
        } else {
            remote(job, "JS", 0, 0, 0, 0);
            remote(job, "PP", 0, 1, 0xfe);
            remote(job, "EX", 0, 0, 0, 0, 0x33, 0xff, 1, 0);
            remote(job, "NC", 0, 0);
            leave(job);
            job.write(new byte[]{'\r', '\n', '\r', '\n'});
            enter(job);
            remote(job, "VI", 0, 0);
            remote(job, "LD");
            leave(job);
            job.write(0x0c); // Eject the printed nozzle-check sheet.
        }
        reset(job);
        enter(job);
        remote(job, "JE", 0);
        leave(job);
        return job.toByteArray();
    }

    private static void reset(ByteArrayOutputStream job) throws IOException {
        job.write(new byte[]{27, '@', 27, '@'});
    }

    private static void enter(ByteArrayOutputStream job) throws IOException {
        job.write(new byte[]{27, '(', 'R', 8, 0, 0, 'R', 'E', 'M', 'O', 'T', 'E', '1'});
    }

    private static void leave(ByteArrayOutputStream job) throws IOException {
        job.write(new byte[]{27, 0, 0, 0});
    }

    private static void remote(ByteArrayOutputStream job, String name, int... parameters) throws IOException {
        job.write(name.getBytes(StandardCharsets.US_ASCII));
        job.write(parameters.length);
        job.write(0);
        for (int parameter : parameters) job.write(parameter);
    }
}
