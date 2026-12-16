"""Insert counters only into the separate diagnostic build, never into timed code."""
from pathlib import Path
import sys

source = Path(sys.argv[1]).read_text()


def insert(anchor, line):
    global source
    if source.count(anchor) != 1:
        raise ValueError('Unexpected source layout: ' + anchor)
    source = source.replace(anchor, line + '\n' + anchor)


# Support main, the original two-column PR and the multi-column implementation.
pair_fast = 'private static String joinDouble(' in source
multi_fast = 'private static void appendDouble(' in source
insert('    public ZipConcatOperator() {',
       '    public static final long[] diagnosticCounts = new long[10];\n'
       f'    public static final int diagnosticIntegerPath = {int(pair_fast)};\n'
       f'    public static final int diagnosticMultiPath = {int(multi_fast)};')
insert('        int size = left.size();', '        diagnosticCounts[0]++; diagnosticCounts[1] += left.size();')
insert('                result.addValue(value);', '                else { diagnosticCounts[5]++; }')
insert('                    values.put(key, value);', '                    diagnosticCounts[6]++;')
insert('        return zipSequences(arguments, sequenceCount, delimiter);', '        diagnosticCounts[7]++;')
# Count empty triples as calls too. Their zero elements must not increment joins.
insert('        List<?>[] columns =',
       '        diagnosticCounts[4]++; if (sequenceCount == 3) diagnosticCounts[8]++;')
insert('                if (value instanceof Double) joined.append(value.toString());',
       '                if (value instanceof Double) diagnosticCounts[2]++;')
if pair_fast:
    insert('            return prefix + delimiter + whole + ".0";', '            diagnosticCounts[3]++;')
    # Both the primitive delta and ordinary Double branch call this method.
    signature = 'private static String joinDouble(String prefix, String delimiter, double value) {'
    if source.count(signature) != 1:
        raise ValueError('Missing pair formatter')
    source = source.replace(signature, signature + '\n        diagnosticCounts[2]++;')
else:
    insert('                result.add((String) a + delimiter +', '                diagnosticCounts[2]++;')
if multi_fast:
    insert('                    appendDouble(joined, ((DoubleSequence) source).doubleAt(row));',
           '                    diagnosticCounts[2]++; diagnosticCounts[9]++;')
    insert('            joined.append(whole).append(".0");', '            diagnosticCounts[3]++;')
Path(sys.argv[2]).write_text(source)
