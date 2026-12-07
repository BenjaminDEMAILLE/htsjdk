package htsjdk.samtools.cram.compression;

import htsjdk.samtools.cram.compression.nametokenisation.NameTokenisationDecode;
import htsjdk.samtools.cram.compression.nametokenisation.NameTokenisationEncode;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Throughput of {@link NameTokenisationDecode}: the time to decode one block of read names, as a CRAM 3.1 slice
 * stores them, compressed once with {@link NameTokenisationEncode} before timing.
 *
 * <pre>
 * ./gradlew benchesJar
 * java -jar build/libs/htsjdk-*-benches.jar NameTokenisation
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(value = 2, jvmArgsAppend = "-Xmx4g")
public class NameTokenisationBenchmark {

    /** The names in a block. */
    public enum Names {
        /** Paired Illumina names in coordinate order: each mate's name repeats an earlier one. */
        ILLUMINA,
        /** PacBio CCS names: a fixed movie name, a hole number and a constant suffix. */
        PACBIO
    }

    @State(Scope.Benchmark)
    public static class Input {
        @Param({"ILLUMINA", "PACBIO"})
        public Names names;

        @Param({"false", "true"})
        public boolean useArith;

        /** The number of names in the block, as in a CRAM slice of 10,000 records. */
        @Param({"10000"})
        public int count;

        byte[] compressed;
        /** One decoder for every call, as a CRAM reader keeps one per codec. */
        final NameTokenisationDecode decoder = new NameTokenisationDecode();

        @Setup
        public void compress() {
            final Random random = new Random(42);
            final ByteArrayOutputStream joined = new ByteArrayOutputStream();
            for (int i = 0; i < count; i++) {
                final String name;
                if (names == Names.ILLUMINA) {
                    // most names repeat one up to 50 names back, as a mate's does in coordinate order
                    final int read = i / 2 + (i % 2 == 1 ? -random.nextInt(25) : 0);
                    name = "A00123:45:HXXXXXXXX:1:" + (1101 + read / 4000) + ":" + (1000 + (read * 7) % 30000) + ":"
                            + (1000 + (read * 13) % 36000);
                } else {
                    name = "m64020_190210_035026/" + (4_000_000 + 37 * i + random.nextInt(30)) + "/ccs";
                }
                joined.writeBytes(name.getBytes(StandardCharsets.ISO_8859_1));
                joined.write(NameTokenisationDecode.NAME_SEPARATOR);
            }
            final ByteBuffer out = new NameTokenisationEncode()
                    .compress(ByteBuffer.wrap(joined.toByteArray()), useArith, NameTokenisationDecode.NAME_SEPARATOR);
            compressed = new byte[out.remaining()];
            out.get(compressed);
        }
    }

    @Benchmark
    public byte[] decode(final Input input) {
        return input.decoder.uncompress(ByteBuffer.wrap(input.compressed), NameTokenisationDecode.NAME_SEPARATOR);
    }
}
