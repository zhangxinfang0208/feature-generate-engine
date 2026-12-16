"""Add counters to a scratch copy only. Abort if any insertion point changes."""
from pathlib import Path
import sys
path=Path(sys.argv[1])
s=path.read_text()
def replace(before,after):
    global s
    if s.count(before)!=1: raise ValueError('Unexpected source layout: '+before)
    s=s.replace(before,after)
def insert(before,line):replace(before,line+'\n'+before)
fast = 'private static String joinDouble(' in s
insert('    public ZipConcatOperator() {', '    public static final long[] diagnosticCounts = new long[7];\n'
       + '    public static final int diagnosticIntegerPath = ' + ('1;' if fast else '0;'))
insert('        int size = left.size();','        diagnosticCounts[0]++; diagnosticCounts[1] += left.size();')
insert('        List<?>[] columns =','        diagnosticCounts[4]++;')
insert('                result.addValue(value);','                else { diagnosticCounts[5]++; }')
insert('                    values.put(key, value);','                    diagnosticCounts[6]++;')
if fast:
    insert('        int whole = (int) value;', '        diagnosticCounts[2]++;')
    insert('            return prefix + delimiter + whole + ".0";','            diagnosticCounts[3]++;')
else:
    insert('                result.add((String) a + delimiter +','                diagnosticCounts[2]++;')
Path(sys.argv[2]).write_text(s)
