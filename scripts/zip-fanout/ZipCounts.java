import com.example.featuredag.performance.ZipFanoutWorkload;
import com.example.featuredag.operator.builtin.ZipConcatOperator;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/** Only loaded together with an instrumented operator in the diagnostic JVM. */
public final class ZipCounts {
    public static void main(String[] args) throws Exception {
        long[] counts = (long[]) ZipConcatOperator.class.getField("diagnosticCounts").get(null);
        int fast = ZipConcatOperator.class.getField("diagnosticIntegerPath").getInt(null);
        int multi = ZipConcatOperator.class.getField("diagnosticMultiPath").getInt(null);
        int prefix = ZipConcatOperator.class.getField("diagnosticPairPrefix").getInt(null);
        int positions = ZipConcatOperator.class.getField("diagnosticPositionPath").getInt(null);
        System.out.println("scenario,seed,output_positions,pair_calls,pair_positions,double_joins,"
                + "integer_fast_path,general_calls,cache_hits,cache_misses,single_calls,triple_calls,"
                + "primitive_reads,projected_rows,position_hits,position_misses,row_hit_elements,boxed_reads,"
                + "has_integer_path,has_multi_path,has_pair_prefix,has_position_path");
        for (String line : Files.readAllLines(Paths.get(args[0]))) {
            if (line.startsWith("scenario,")) continue;
            String[] s = line.split(",");
            ZipFanoutWorkload job = ZipFanoutWorkload.fromRow(s);
            for (int seed = 0; seed < 4; seed++) {
                Arrays.fill(counts, 0L);
                long outputs = job.verify(seed);
                StringBuilder result = new StringBuilder(s[0] + "," + seed + "," + outputs);
                for (long value : counts) result.append(',').append(value);
                System.out.println(result.append(',').append(fast).append(',').append(multi)
                        .append(',').append(prefix).append(',').append(positions));
            }
        }
    }
}
