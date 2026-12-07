package htsjdk.samtools.util;

import htsjdk.samtools.BAMRecordCodec;
import htsjdk.samtools.SAMFileHeader;
import htsjdk.samtools.SAMRecord;
import htsjdk.samtools.SAMRecordCoordinateComparator;
import htsjdk.samtools.SAMRecordSetBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Throughput of the merge in {@link SortingCollection}: the time to iterate, in coordinate order, over records that
 * were spilled to disk as BAM records in a given number of sorted temporary files. Adding and spilling the records
 * happens before timing.
 *
 * <pre>
 * ./gradlew benchesJar
 * java -jar build/libs/htsjdk-*-benches.jar SortingCollection
 * java -jar build/libs/htsjdk-*-benches.jar SortingCollection -p files=256
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
@Fork(value = 2, jvmArgsAppend = "-Xmx4g")
public class SortingCollectionBenchmark {

    private static final int RECORDS = 400_000;

    /** Unsorted 100 bp reads at random positions on a few contigs, built once. */
    @State(Scope.Benchmark)
    public static class Records {
        SAMFileHeader header;
        List<SAMRecord> records;

        @Setup
        public void build() {
            final SAMRecordSetBuilder builder = new SAMRecordSetBuilder(false, SAMFileHeader.SortOrder.unsorted);
            final Random random = new Random(42);
            for (int i = 0; i < RECORDS; i++) {
                builder.addFrag("r" + i, random.nextInt(4), 1 + random.nextInt(10_000_000), random.nextBoolean());
            }
            header = builder.getHeader();
            records = new ArrayList<>(builder.getRecords());
        }
    }

    /** The records, added to a collection and spilled to {@code files} temporary files. */
    @State(Scope.Thread)
    public static class Spilled {
        @Param({"8", "256"})
        public int files;

        Path tmpDir;
        SortingCollection<SAMRecord> collection;

        @Setup(Level.Invocation)
        public void spill(final Records records) throws IOException {
            tmpDir = Files.createTempDirectory("SortingCollectionBenchmark");
            collection = SortingCollection.newInstance(
                    SAMRecord.class,
                    new BAMRecordCodec(records.header),
                    new SAMRecordCoordinateComparator(),
                    RECORDS / files,
                    tmpDir);
            records.records.forEach(collection::add);
            collection.doneAdding();
        }

        @TearDown(Level.Invocation)
        public void cleanup() throws IOException {
            collection.cleanup();
            IOUtil.recursiveDelete(tmpDir);
        }
    }

    /** Merges the temporary files back into one sorted stream of records. */
    @Benchmark
    public long merge(final Spilled spilled) {
        long n = 0;
        try (CloseableIterator<SAMRecord> it = spilled.collection.iterator()) {
            while (it.hasNext()) {
                n += it.next().getAlignmentStart();
            }
        }
        return n;
    }
}
