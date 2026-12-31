package io.github.spinor001.xiugou;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real loopback HTTP requests using the Android transfer implementation on a local JDK. */
public final class TransferTest {
    static final int MIB = 1 << 20;
    static final String MODIFIED = "Thu, 01 Jan 2026 00:00:00 GMT";
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static final class Source implements AutoCloseable {
        final HttpServer server;
        final ExecutorService pool = Executors.newCachedThreadPool();
        final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger(), full = new AtomicInteger();
        final AtomicInteger missingIfRange = new AtomicInteger(), first = new AtomicInteger();
        final AtomicLong sent = new AtomicLong();
        final AtomicBoolean fail = new AtomicBoolean(), truncate = new AtomicBoolean();
        final AtomicBoolean throttle = new AtomicBoolean();
        volatile long limitedAt, retriedAt;
        final int size;
        final String url;
        volatile int version = 1, delay;
        volatile boolean noRange, malformed, modified, noValidator;

        Source(int mib) throws IOException {
            size = mib * MIB;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 256);
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/test";
            server.createContext("/test", this::handle);
            server.setExecutor(pool);
            server.start();
        }

        static byte data(int p, int version) {
            return (byte)(p * 31 ^ p >>> 8 ^ p >>> 19 ^ version);
        }

        void handle(HttpExchange x) throws IOException {
            boolean counted = false;
            try {
                int v = version;
                String tag = modified ? MODIFIED : "\"" + v + "\"";
                if (!noValidator) x.getResponseHeaders().set(modified ? "Last-Modified" : "ETag", tag);
                String range = x.getRequestHeaders().getFirst("Range");
                boolean partial = !noRange && range != null;
                int lo = 0, hi = size - 1;
                if (partial) {
                    String[] pair = range.substring(6).split("-");
                    lo = Integer.parseInt(pair[0]);
                    hi = Integer.parseInt(pair[1]);
                    if (hi != 0) {
                        if (!noValidator && !tag.equals(x.getRequestHeaders().getFirst("If-Range")))
                            missingIfRange.incrementAndGet();
                        if (lo == 0) first.incrementAndGet();
                        counted = true;
                        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                        if (delay != 0) Thread.sleep(delay);
                        if (lo == 0 && throttle.compareAndSet(true, false)) {
                            limitedAt = System.nanoTime();
                            x.getResponseHeaders().set("Retry-After", "1");
                            x.sendResponseHeaders(429, -1);
                            return;
                        }
                        if (lo == 0 && limitedAt != 0) retriedAt = System.nanoTime();
                        if (hi == size - 1 && fail.compareAndSet(true, false)) {
                            Thread.sleep(200); // fail only after other ranges have been served
                            x.sendResponseHeaders(503, -1);
                            return;
                        }
                    }
                    int start = malformed && hi != 0 ? lo + 1 : lo;
                    x.getResponseHeaders().set("Content-Range", "bytes "+start+"-"+hi+"/"+size);
                } else full.incrementAndGet();
                x.sendResponseHeaders(partial ? 206 : 200, hi - lo + 1);
                if (hi == size - 1 && partial && truncate.compareAndSet(true, false)) hi -= 16384;
                OutputStream out = x.getResponseBody();
                byte[] buf = new byte[32768];
                for (int pos = lo; pos <= hi; pos += buf.length) {
                    int n = Math.min(buf.length, hi + 1 - pos);
                    for (int i = 0; i < n; i++) buf[i] = data(pos + i, v);
                    out.write(buf, 0, n);
                    sent.addAndGet(n);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                x.close();
                if (counted) active.decrementAndGet();
            }
        }

        void verify(File file) throws IOException {
            check(file.length() == size, "length");
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[65536];
                int pos = 0, n;
                while ((n = in.read(buf)) != -1) {
                    for (int i = 0; i < n; i++, pos++)
                        if (buf[i] != data(pos, version)) throw new AssertionError("wrong byte at " + pos);
                }
            }
            check(missingIfRange.get() == 0, "missing If-Range");
        }

        public void close() {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    static void retry(File file, boolean truncate) throws Exception {
        try (Source s = new Source(8)) {
            (truncate ? s.truncate : s.fail).set(true);
            Transfer t = new Transfer();
            t.download(s.url, file, 8);
            s.verify(file);
            System.out.println((truncate ? "Truncated stream" : "HTTP 503") + " last range: sent=" + s.sent
                + ", full GETs=" + s.full + ", file=" + file.length());
            check(s.full.get() == 0 && s.sent.get() == s.size + 1, "successful ranges were downloaded again");
            check(t.done.get() == s.size, "retry progress");
            check(t.retries == 1, "retry counter");
        }
    }

    static void throttleAndRepair(File file) throws Exception {
        try (Source s = new Source(4)) {
            Transfer tx = new Transfer();
            s.throttle.set(true);
            tx.download(s.url, file, 4);
            s.verify(file);
            check(tx.retries == 1 && s.retriedAt-s.limitedAt >= TimeUnit.SECONDS.toNanos(1), "Retry-After");
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                out.seek(64);
                out.write(~Source.data(64, s.version));
            }
            s.sent.set(0);
            new Transfer().download(s.url, file, 1);
            s.verify(file);
            check(s.sent.get() == MIB/2 + 1, "repair only damaged block");
            System.out.println("HTTP 429 Retry-After respected, repaired one damaged block, sent=" + s.sent);
        }
    }

    static void resume(File file, boolean change, boolean unverified) throws Exception {
        try (Source s = new Source(8)) {
            s.modified = !change;
            s.noValidator = unverified;
            s.delay = 90;
            Transfer old = new Transfer();
            FutureTask<Boolean> run = new FutureTask<>(() -> {
                try { old.download(s.url, file, 4); return false; }
                catch (IOException e) { return old.cancelled; }
            });
            new Thread(run).start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (old.done.get() < 2*MIB && !run.isDone() && System.nanoTime() < deadline) Thread.sleep(5);
            old.cancel();
            check(run.get(10, TimeUnit.SECONDS), "pause");
            check(old.done.get() >= 2*MIB && old.done.get() < s.size, "pause progress");
            if (change) s.version++;
            s.first.set(0);
            s.delay = 0;
            Transfer next = new Transfer();
            next.download(s.url, file, 4);
            s.verify(file);
            check(next.done.get() == s.size, "resume progress");
            check(next.restoredBytes == (change || unverified ? 0 : old.done.get()), "restored byte count");
            check((s.first.get() == 0) == (!change && !unverified), "resume or restart decision");
            System.out.println("Pause at " + old.done + ", change=" + change + ", no validator="
                + unverified + ", re-requested first block=" + s.first);
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("xiugou-http").toFile();
        File file = new File(dir, "payload");
        try {
            retry(file, false);
            retry(file, true);
            throttleAndRepair(file);
            resume(file, false, false);
            resume(file, true, false);
            resume(file, false, true);
            for (boolean malformed : new boolean[]{false, true}) {
                try (Source s = new Source(2)) {
                    s.noRange = !malformed;
                    s.malformed = malformed;
                    new Transfer().download(s.url, file, 8);
                    s.verify(file);
                    check(s.full.get() == 1, "range fallback");
                }
            }
            try (Source s = new Source(160)) {
                s.delay = 200;
                new Transfer().download(s.url, file, 128);
                s.verify(file);
                System.out.println("160 MiB loopback, concurrent server requests=" + s.peak);
                check(s.peak.get() == 128, "expected 128 active requests");
                check(s.sent.get() == s.size + 1, "unexpected duplicate traffic");
            }
        } finally {
            for (File f : dir.listFiles()) Files.deleteIfExists(f.toPath());
            Files.deleteIfExists(dir.toPath());
        }
    }
}
