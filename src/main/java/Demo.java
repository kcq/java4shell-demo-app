import io.javalin.Javalin;
import io.javalin.http.Context;
import java.lang.management.ManagementFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public class Demo {
    private static final String APP_VERSION = "1.5.0";

    private static final String INSTANCE_ID = UUID.randomUUID().toString();

    private static final int  TARGET_SIZE       = 4096;
    private static final byte SENTINEL          = (byte) 0x5a;
    private static final int  WARMUP_ITERATIONS = 200_000;

    private static final byte[] VALID_INPUT =
            "A".repeat(64).getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MALFORMED_INPUT =
            ("A".repeat(64) + "=").getBytes(StandardCharsets.US_ASCII);

    private static final int EXPECTED_CORRUPTION       = 62;
    private static final int EXPECTED_CORRUPTION_FIRST = 50;
    private static final int EXPECTED_CORRUPTION_LAST  = 111;
    private static final int SCAN_START                = 50;

    private static volatile int sink;
    private static volatile int warmupTriggerReproductions = -1;
    private static volatile int warmupDecodeReproductions  = -1;

    private static final AtomicLong calls             = new AtomicLong();
    private static final AtomicLong success           = new AtomicLong();
    private static final AtomicLong failed            = new AtomicLong();
    private static final AtomicLong corrupted         = new AtomicLong();
    private static final AtomicLong rejectedByJava    = new AtomicLong();
    private static final AtomicLong blockedByPatch    = new AtomicLong();
    private static final AtomicLong unknownRejections = new AtomicLong();

    private static final AtomicLong triggerCalls         = new AtomicLong();
    private static final AtomicLong triggerReproduced    = new AtomicLong();
    private static final AtomicLong triggerNotReproduced = new AtomicLong();

    private static volatile CpuInfo cpuInfo = new CpuInfo("unknown", false, false);

    public static void main(String[] args) {
        cpuInfo = requireExposedCpu();
        warmupSink();
        warmupTrigger();
        warmupUserDecode();

        // Sanity: run the trigger once from main() after warm-up. If this
        // does not reproduce, the JVM/CPU path is not vulnerable — the
        // handlers will also miss, and the diagnostic in /stats will show
        // warmup_*_reproductions = 0.
        byte[] sanityTarget = new byte[TARGET_SIZE];
        TriggerResult sanity = runTriggerOnce(sanityTarget);
        System.out.printf(
            "[sanity] main() trigger: reproduced=%s corruption=%d [%d..%d]%n",
            sanity.reproduced(), sanity.changed(), sanity.first(), sanity.last());

        Javalin.create(config -> {
            config.http.maxRequestSize = 1024 * 1024;
            config.http.prefer405over404 = true;
            config.routes.post("/decode",  Demo::decode);
            config.routes.get ("/stats",   Demo::stats);
            config.routes.post("/trigger", Demo::trigger);
        }).start(8080);
    }

    // ====================================================================
    // CPU probe
    // ====================================================================
    private static CpuInfo requireExposedCpu() {
        String arch = System.getProperty("os.arch", "unknown");
        boolean flagsAvailable = false;
        boolean avx512Exposed  = false;
        try {
            var flags = Files.readAllLines(Path.of("/proc/cpuinfo")).stream()
                .filter(line -> line.startsWith("flags"))
                .toList();
            flagsAvailable = !flags.isEmpty();
            avx512Exposed  = flags.stream().anyMatch(line -> line.contains("avx512"));
        } catch (IOException e) {
            System.err.println("[cpu] /proc/cpuinfo unavailable: " + e.getMessage());
        }
        CpuInfo info = new CpuInfo(arch, avx512Exposed, flagsAvailable);
        System.out.printf("[cpu] arch=%s avx512_exposed=%s flags_available=%s%n",
            arch, avx512Exposed, flagsAvailable);
        if (info.exposed())
            System.out.println("[cpu] Environment meets the exposed-CPU requirement");
        else
            System.err.println("[cpu] WARNING: exposed-CPU requirement not met; starting anyway");
        return info;
    }

    // ====================================================================
    // WARM-UP: /trigger (unchanged since 1.2.0, confirmed working)
    // ====================================================================
    private static void warmupSink() {
        Base64.Decoder decoder    = Base64.getDecoder();
        byte[]         warmTarget = new byte[TARGET_SIZE];
        int            total      = 0;
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            total += decoder.decode(VALID_INPUT, warmTarget);
        }
        sink = total;
        System.out.printf("[warmup] sink=%d (%d x decode of %d-byte valid input)%n",
            sink, WARMUP_ITERATIONS, VALID_INPUT.length);
    }

    private static void warmupTrigger() {
        byte[] target = new byte[TARGET_SIZE];
        int reproductions = 0;
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            TriggerResult r = runTriggerOnce(target);
            if (r.reproduced()) reproductions++;
            sink += r.changed();
        }
        warmupTriggerReproductions = reproductions;
        System.out.printf("[warmup-trigger] %d x runTriggerOnce, reproductions=%d%n",
            WARMUP_ITERATIONS, reproductions);
        if (reproductions == 0) {
            System.err.println("[warmup-trigger] WARNING: no reproductions; /trigger will miss");
        }
    }

    private record TriggerResult(
            boolean rejected, String rejectSource,
            int changed, int first, int last, boolean reproduced) {}

    private static TriggerResult runTriggerOnce(byte[] target) {
        Arrays.fill(target, SENTINEL);
        Base64.Decoder decoder = Base64.getDecoder();
        boolean rejected = false;
        String rejectSource = "none";
        try {
            decoder.decode(MALFORMED_INPUT, target);
        } catch (IllegalArgumentException e) {
            rejected = true;
            rejectSource = rejectionSource(e);
        }
        int changed = 0, first = -1, last = -1;
        for (int i = SCAN_START; i < target.length; i++) {
            if (target[i] != SENTINEL) {
                changed++;
                if (first < 0) first = i;
                last = i;
            }
        }
        boolean reproduced = rejected
                && changed == EXPECTED_CORRUPTION
                && first   == EXPECTED_CORRUPTION_FIRST
                && last    == EXPECTED_CORRUPTION_LAST;
        return new TriggerResult(rejected, rejectSource, changed, first, last, reproduced);
    }

    // ====================================================================
    // WARM-UP: /decode — REVERTED TO 1.3.0 FORM.
    // The scan loop inside runUserDecodeOnce is byte-identical to 1.3.0
    // (scan from 0, count all non-sentinel). The legit/oob split that
    // broke 1.4.0 is NOT here — it happens in the handler instead.
    // ====================================================================
    private static void warmupUserDecode() {
        byte[] warmTarget = new byte[TARGET_SIZE];
        int reproductions = 0;
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            DecodeResult r = runUserDecodeOnce(MALFORMED_INPUT, warmTarget);
            if (r.corruptionBytes() > 0) reproductions++;
            sink += r.corruptionBytes() + 1;
        }
        warmupDecodeReproductions = reproductions;
        System.out.printf("[warmup-decode] %d x runUserDecodeOnce, reproductions=%d%n",
            WARMUP_ITERATIONS, reproductions);
        if (reproductions == 0) {
            System.err.println("[warmup-decode] WARNING: no OOB writes during warm-up; "
                + "/decode will likely miss");
        }
    }

    // 1.3.0 form: total non-sentinel count, no legit/oob split.
    private record DecodeResult(
            boolean rejected, String rejectSource, int decodedLength,
            int corruptionBytes, int corruptionFirst, int corruptionLast) {}

    private static DecodeResult runUserDecodeOnce(byte[] src, byte[] target) {
        Arrays.fill(target, SENTINEL);
        Base64.Decoder decoder = Base64.getDecoder();
        boolean rejected = false;
        String rejectSource = "none";
        int decodedLength = -1;
        try {
            decodedLength = decoder.decode(src, target);
        } catch (IllegalArgumentException e) {
            rejected = true;
            rejectSource = rejectionSource(e);
        }
        int corruption = 0, first = -1, last = -1;
        for (int i = 0; i < target.length; i++) {
            if (target[i] != SENTINEL) {
                corruption++;
                if (first < 0) first = i;
                last = i;
            }
        }
        return new DecodeResult(rejected, rejectSource, decodedLength,
                corruption, first, last);
    }

    // ====================================================================
    // /decode HANDLER — computes the legit/oob split from `target` after
    // runUserDecodeOnce returns. The handler is not hot, so its scan
    // does not affect C2's inlining of the intrinsic in runUserDecodeOnce.
    // ====================================================================
    private static void decode(Context ctx) {
        byte[] input     = ctx.bodyAsBytes();
        long   requestId = calls.incrementAndGet();

        int targetSize = Math.max(TARGET_SIZE, (input.length + 3) / 4 * 3 + 128);
        byte[] target  = new byte[targetSize];

        DecodeResult r = runUserDecodeOnce(input, target);

        int expectedEnd = r.rejected()
                ? (input.length / 4) * 3
                : Math.max(0, r.decodedLength());

        // Split scan in the handler (NOT in the warmed method).
        int legit = 0, oob = 0, oobFirst = -1, oobLast = -1;
        for (int i = 0; i < target.length; i++) {
            if (target[i] == SENTINEL) continue;
            if (i < expectedEnd) {
                legit++;
            } else {
                oob++;
                if (oobFirst < 0) oobFirst = i;
                oobLast = i;
            }
        }
        boolean bugTriggered = oob > 0;

        String verdict;
        if (!r.rejected() && !bugTriggered) verdict = "VALID_INPUT";
        else if (bugTriggered)              verdict = "VULNERABLE";
        else                                verdict = "SAFE";

        String expectedWrites = expectedEnd > 0 ? "0.." + (expectedEnd - 1) : "none";
        int actualEnd = Math.max(legit > 0 ? legit - 1 : -1, oobLast);
        String actualWrites = actualEnd >= 0 ? "0.." + actualEnd : "none";

        Map<String, Object> inputBlock = Map.of(
            "length",      input.length,
            "valid",       !r.rejected(),
            "rejected",    r.rejected(),
            "rejected_by", r.rejectSource(),
            "note",        r.rejected()
                ? "rejection is expected; the bug occurs while rejecting"
                : "input accepted"
        );

        Map<String, Object> bufferBlock = Map.of(
            "size",                targetSize,
            "expected_writes",     expectedWrites,
            "actual_writes",       actualWrites,
            "legitimate_bytes",    legit,
            "out_of_bounds_bytes", oob,
            "out_of_bounds_first", oobFirst,
            "out_of_bounds_last",  oobLast
        );

        System.out.printf(
            "[POST /decode #%d] version=%s verdict=%s bug_triggered=%s "
            + "input=%dB valid=%s legit=%d oob=%d [%d..%d]%n",
            requestId, APP_VERSION, verdict, bugTriggered,
            input.length, !r.rejected(), legit, oob, oobFirst, oobLast);

        if (r.rejected()) {
            failed.incrementAndGet();
            if (bugTriggered) corrupted.incrementAndGet();
            switch (r.rejectSource()) {
                case "java_decoder"  -> rejectedByJava.incrementAndGet();
                case "virtual_patch" -> blockedByPatch.incrementAndGet();
                default              -> unknownRejections.incrementAndGet();
            }
            ctx.status(bugTriggered ? 500 : 400).json(Map.of(
                "version",       APP_VERSION,
                "verdict",       verdict,
                "bug_triggered", bugTriggered,
                "input",         inputBlock,
                "buffer",        bufferBlock,
                "cpu",           cpuInfo.toMap()
            ));
            return;
        }

        success.incrementAndGet();
        if (bugTriggered) corrupted.incrementAndGet();

        String decodedText = r.decodedLength() > 0
                ? new String(target, 0, r.decodedLength(), StandardCharsets.UTF_8)
                : "";

        ctx.json(Map.of(
            "version",       APP_VERSION,
            "verdict",       verdict,
            "bug_triggered", bugTriggered,
            "decoded_text",  decodedText,
            "input",         inputBlock,
            "buffer",        bufferBlock,
            "cpu",           cpuInfo.toMap()
        ));
    }

    // ====================================================================
    // /trigger HANDLER — Map.ofEntries (12 pairs, Map.of max is 10)
    // ====================================================================
    private static void trigger(Context ctx) {
        long requestId = triggerCalls.incrementAndGet();

        byte[]        target = new byte[TARGET_SIZE];
        TriggerResult r      = runTriggerOnce(target);

        if (r.reproduced()) triggerReproduced.incrementAndGet();
        else                triggerNotReproduced.incrementAndGet();

        CpuInfo cpu = cpuInfo;
        System.out.printf(
            "[POST /trigger #%d] version=%s rejected=%s source=%s "
            + "corruption=%d first=%d last=%d => %s%n",
            requestId, APP_VERSION, r.rejected(), r.rejectSource(),
            r.changed(), r.first(), r.last(),
            r.reproduced() ? "REPRODUCED" : "NOT REPRODUCED");

        ctx.json(Map.ofEntries(
            Map.entry("version",          APP_VERSION),
            Map.entry("rejected",         r.rejected()),
            Map.entry("rejected_by",      r.rejectSource()),
            Map.entry("corruption_bytes", r.changed()),
            Map.entry("corruption_first", r.first()),
            Map.entry("corruption_last",  r.last()),
            Map.entry("reproduced",       r.reproduced()),
            Map.entry("expected", Map.of(
                "rejected",         true,
                "corruption_bytes", EXPECTED_CORRUPTION,
                "corruption_first", EXPECTED_CORRUPTION_FIRST,
                "corruption_last",  EXPECTED_CORRUPTION_LAST
            )),
            Map.entry("input_length", MALFORMED_INPUT.length),
            Map.entry("target_size",  TARGET_SIZE),
            Map.entry("scan_from",    SCAN_START),
            Map.entry("cpu",          cpu.toMap())
        ));
    }

    private static String rejectionSource(IllegalArgumentException e) {
        var frames = e.getStackTrace();
        if (frames.length == 0) return "unknown";
        return switch (frames[0].getClassName()) {
            case "com.kcq.base64guard.GuardCheck" -> "virtual_patch";
            case "java.util.Base64$Decoder"       -> "java_decoder";
            default                                -> "unknown";
        };
    }

    // ====================================================================
    // /stats
    // ====================================================================
    private static void stats(Context ctx) {
        ctx.json(Map.ofEntries(
            Map.entry("version",           APP_VERSION),
            Map.entry("instance_id",       INSTANCE_ID),
            Map.entry("pid",               ProcessHandle.current().pid()),
            Map.entry("java_version",      Runtime.version().toString()),
            Map.entry("uptime_ms",         ManagementFactory.getRuntimeMXBean().getUptime()),
            Map.entry("decode_calls",      calls.get()),
            Map.entry("decode_success",    success.get()),
            Map.entry("decode_failed",     failed.get()),
            Map.entry("decode_corrupted",  corrupted.get()),
            Map.entry("decode_rejected_by_java", rejectedByJava.get()),
            Map.entry("decode_blocked_by_patch", blockedByPatch.get()),
            Map.entry("decode_rejection_source_unknown", unknownRejections.get()),
            Map.entry("trigger_calls",         triggerCalls.get()),
            Map.entry("trigger_reproduced",    triggerReproduced.get()),
            Map.entry("trigger_not_reproduced", triggerNotReproduced.get()),
            Map.entry("warmup_trigger_reproductions", warmupTriggerReproductions),
            Map.entry("warmup_decode_reproductions",  warmupDecodeReproductions),
            Map.entry("sink_warm",             sink != 0),
            Map.entry("target_size_default",   TARGET_SIZE),
            Map.entry("scan_start",            SCAN_START),
            Map.entry("sentinel_byte",         (int) SENTINEL),
            Map.entry("cpu",                   cpuInfo.toMap()),
            Map.entry("guard",                 guardStats())
        ));
    }

    public record GuardStats(boolean loaded, Long calls, Long rejected) {}

    private static GuardStats guardStats() {
        try {
            var guard = Class.forName("com.kcq.base64guard.GuardCheck", false, null);
            return new GuardStats(true,
                (Long) guard.getMethod("invocationCount").invoke(null),
                (Long) guard.getMethod("rejectionCount").invoke(null));
        } catch (ClassNotFoundException e) {
            return new GuardStats(false, 0L, 0L);
        } catch (ReflectiveOperationException e) {
            return new GuardStats(true, null, null);
        }
    }

    public record CpuInfo(String arch, boolean avx512Exposed, boolean flagsAvailable) {
        public boolean architectureOk() {
            return "amd64".equals(arch) || "x86_64".equals(arch);
        }
        public boolean exposed() {
            return architectureOk() && avx512Exposed && flagsAvailable;
        }
        public Map<String, Object> toMap() {
            return Map.of(
                "arch",            arch,
                "avx512_exposed",  avx512Exposed,
                "flags_available", flagsAvailable,
                "architecture_ok", architectureOk(),
                "exposed",         exposed()
            );
        }
    }
}
