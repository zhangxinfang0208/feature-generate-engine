"""Insert counters only into the separate diagnostic build, never into timed code."""
from pathlib import Path
import re
import sys

source = Path(sys.argv[1]).read_text()


def insert(anchor, line, after=False, prefix=False):
    """A unique statement, independent of the indentation of the containing method."""
    global source
    suffix = r'.*$' if prefix else r'[ \t]*$'
    matches = list(re.finditer(r'^([ \t]*)' + re.escape(anchor) + suffix, source, re.M))
    if len(matches) != 1:
        raise ValueError('Unexpected source layout: ' + anchor)
    match = matches[0]
    code = match[1] + line
    block = [match[0], code] if after else [code, match[0]]
    source = source[:match.start()] + '\n'.join(block) + source[match.end():]


pair_fast = 'private static String joinDouble(' in source
multi_fast = 'private static void appendDouble(' in source
positions = 'BatchPositionReuse.forNative(' in source
pair_prefix = 'canReadList(left) && canReadList(right)' in source
insert('public ZipConcatOperator() {',
       'public static final long[] diagnosticCounts = new long[15];\n'
       f'    public static final int diagnosticIntegerPath = {int(pair_fast)};\n'
       f'    public static final int diagnosticMultiPath = {int(multi_fast)};\n'
       f'    public static final int diagnosticPairPrefix = {int(pair_prefix)};\n'
       f'    public static final int diagnosticPositionPath = {int(positions)};')
insert('int size = left.size();', 'diagnosticCounts[0]++; diagnosticCounts[1] += size;', after=True)
# A provisional short-table projection may also be stored in the map. Count only actual lookups.
if positions:
    insert('boolean cached = value != null;', 'if (cached) diagnosticCounts[5]++;', after=True)
    insert('result.addValue(projected);', 'diagnosticCounts[10]++;')
    insert('appendDouble(joined, SequenceList.doubleAt(source, row));',
           'diagnosticCounts[2]++; diagnosticCounts[9]++;')
    finish = 'return BatchPositionReuse.finish(result, reuse);'
    insert(finish, 'BatchOperatorResult measured = BatchPositionReuse.finish(result, reuse);')
    source = source.replace(finish, '''if (measured.positionReuseStats() != null) {
            diagnosticCounts[11] += measured.positionReuseStats().hits();
            diagnosticCounts[12] += measured.positionReuseStats().lookups() - measured.positionReuseStats().hits();
            diagnosticCounts[13] += measured.positionReuseStats().rowHits();
        }
        return measured;''')
else:
    insert('if (value == null) {', 'if (value != null) diagnosticCounts[5]++;')
insert('values.put(key, value);', 'diagnosticCounts[6]++;')
insert('return zipSequences(arguments, sequenceCount, delimiter);', 'diagnosticCounts[7]++;')
insert('List<?>[] columns = new List<?>[sequenceCount];',
       'diagnosticCounts[4]++; if (sequenceCount == 3) diagnosticCounts[8]++;')
# Both the previous native formatter and the canonical formatter use this branch.
insert('if (value instanceof Double) joined.append(',
       'if (value instanceof Double) { diagnosticCounts[2]++; diagnosticCounts[14]++; }', prefix=True)
if pair_fast:
    insert('return prefix + delimiter + whole + ".0";', 'diagnosticCounts[3]++;')
    insert('private static String joinDouble(String prefix, String delimiter, double value) {',
           '    diagnosticCounts[2]++;', after=True)
else:
    insert('result.add((String) a + delimiter +', 'diagnosticCounts[2]++;', prefix=True)
if multi_fast:
    insert('appendDouble(joined, ((DoubleSequence) source).doubleAt(row));',
           'diagnosticCounts[2]++; diagnosticCounts[9]++;')
    insert('joined.append(whole).append(".0");', 'diagnosticCounts[3]++;')
Path(sys.argv[2]).write_text(source)
