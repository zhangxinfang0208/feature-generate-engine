"""Check the experiment design and actual work outside the timed JVM."""
import argparse
import csv
import re
from pathlib import Path

COLUMNS = 'scenario hits outputs distinct missing50 ceil warm n burst block grouped'.split()
# Use the execution parameters, never the human-readable scenario names.
REQUIRED = {(h, f, f, 0, 1) for h in (16, 64) for f in (1, 5, 10, 20)}
REQUIRED.update((365, f, f, 0, 1) for f in (1, 5, 20))
REQUIRED.update({(16, 20, 1, 0, 1), (16, 20, 5, 0, 1), (16, 20, 20, 1, 1),
                 (16, 20, 20, 0, 0), (-1, 20, 20, 0, 1), (0, 20, 20, 0, 1),
                 (1, 20, 20, 0, 1), (1, 1, 1, 0, 1)})


REQUIRED = {params + (0,) for params in REQUIRED} | {(16, 1, 1, 0, 1, 1)}


def parameters(case):
    return tuple(int(case[k]) for k in COLUMNS[1:6]) + (int(case.get('grouped', 0)),)


def read_matrix(path, require_full=False):
    cases = {}
    with path.open(newline='') as file:
        reader = csv.DictReader(file)
        if reader.fieldnames not in (COLUMNS, COLUMNS[:-1]):
            raise ValueError('Expected CSV header ' + ','.join(COLUMNS))
        for case in reader:
            case.setdefault('grouped', '0')
            name = case['scenario']
            if not re.fullmatch(r'[A-Za-z0-9_-]{1,80}', name) or name in cases:
                raise ValueError('Invalid or duplicate scenario ' + name)
            if None in case or None in case.values():
                raise ValueError('Wrong field count in ' + name)
            h, f, k, missing, ceil, grouped = parameters(case)
            warm, n, burst, block = (int(case[x]) for x in COLUMNS[6:10])
            if not (-1 <= h <= 365 and 1 <= k <= f and missing in (0, 1) and ceil in (0, 1) and grouped in (0, 1)):
                raise ValueError('Invalid workload in ' + name)
            if warm < 0 or min(n, burst, block) <= 0 or block % burst or n % block:
                raise ValueError('Invalid warmup, burst or block size in ' + name)
            cases[name] = case
    if not cases:
        raise ValueError('Empty matrix')
    absent = REQUIRED.difference(map(parameters, cases.values()))
    if absent and require_full:
        raise ValueError('Missing (hits, outputs, distinct, missing50, ceil, grouped) ' + str(sorted(absent)))
    return cases


def pair_counts(h, k, active, grouped, promote, fast, seed):
    # Compute per expression first. Each row runs two ZIP layers, only the outer
    # layer joins doubles. A promoted table seeds every earlier successful slice.
    if h > 0:
        keys = min(4, 365 // h)
        direct = (1 if grouped else keys) if promote else active
        projected = 2 * (active - direct)
        joins = (keys if promote else active) * h
        hits = active * h - joins
        misses = joins - direct * h
        empty_hits = 0
    elif h == -1 and promote and not grouped:
        # A cyclic 0/1/16/64 workload starts probing at the first wide slice.
        # Seeds 0 and 1 visit width one once before that, then again as a probe.
        empty = active // 4
        empty_hits = empty - 1
        early = int(seed in (0, 1))
        projected = 2 * (active - empty - 3 - early)
        joins = 1 + 16 + 64 + early
        hits = empty * (1 + 16 + 64) - joins
        misses = 0
    else:
        # Only the outer ZIP reuses an empty list. In the grouped mix the width-one
        # rows cannot start a probe. The first width-16 row seeds the table, and
        # the width-64 group adds 64 positions.
        empty = active if h == 0 else active // 4
        empty_hits = empty - 1
        projected = 2 * (2 * empty - 1) if promote else 0
        total = 0 if h == 0 else empty * (1 + 16 + 64)
        joins = empty + 16 + 64 if promote else total
        hits = total - joins
        misses = 64 if promote else 0
    calls = 2 * active - projected - empty_hits
    return dict(pair_calls=calls * k, pair_positions=2 * (joins - misses) * k,
                double_joins=joins * k, integer_fast_path=joins * k if fast else 0,
                projected_rows=projected * k, cache_hits=empty_hits * k, cache_misses=calls * k,
                position_hits=2 * hits * k, position_misses=2 * misses * k,
                single_calls=0, triple_calls=0, primitive_reads=0, general_calls=0)


def check_seed(case, row, integer_path, fusion=False, candidate=False):
    h, f, k, missing, ceil, grouped = parameters(case)
    active = 100 if missing else 200
    # Mixed inputs split the active rows evenly over 0, 1, 16 and 64 matches.
    matched = active * h if h != -1 else active // 4 * (0 + 1 + 16 + 64)
    joins = matched * k
    expected = dict(output_positions=matched * f, pair_positions=0 if fusion else joins,
                    double_joins=joins, integer_fast_path=joins if integer_path and ceil else 0)
    modern = 'projected_rows' in row
    if candidate and not fusion:
        if not modern:
            raise ValueError('Candidate is missing projected_rows')
        if int(row.get('has_pair_prefix', 0)) != 1:
            raise ValueError('Candidate requires has_pair_prefix=1 for both ZIP layers')
    if modern:
        expected.update(projected_rows=0, position_hits=0, position_misses=0, row_hit_elements=0,
                        boxed_reads=0)
    if fusion:
        # Flattened ZIP executes once per active candidate, including zero matches.
        # No inner result, zipPair or batch identity cache is involved.
        expected.update(pair_calls=0, general_calls=active * k, single_calls=active * k,
                        triple_calls=active * k, primitive_reads=joins if integer_path else 0,
                        cache_hits=0, cache_misses=0)
        if modern:
            # A fused element-wise selection provides boxed doubles. Other plans can use
            # the primitive delta column. Every actual read must take exactly one path.
            primitive = int(row['primitive_reads'])
            if not 0 <= primitive <= joins:
                raise ValueError('Invalid primitive_reads')
            expected.update(primitive_reads=primitive, boxed_reads=joins - primitive,
                            integer_fast_path=primitive if integer_path and ceil else 0)
    elif modern and int(row.get('has_pair_prefix', 1)):
        # Both layers use two columns. Candidate expectations come from the inputs,
        # independent of the observed counters. Older baselines may lack promotion.
        promote = h == -1 or active * h > 365
        if not candidate:
            promote = promote and int(row['projected_rows']) > 0
        expected.update(pair_counts(h, k, active, grouped, promote, integer_path and ceil, int(row['seed'])))
    else:
        # Historical logs only counted the outer ZIP as a pair.
        # Empty inputs can share identity and can also change the inner zip route.
        if h > 0:
            expected.update(pair_calls=active * k, general_calls=active * k)
        if 'single_calls' in row:
            expected.update(single_calls=0, triple_calls=0, primitive_reads=0)
        expected['cache_misses'] = int(row['pair_calls']) + int(row['general_calls'])
        expected['cache_hits'] = 2 * active * k - expected['cache_misses']
    for field, value in expected.items():
        if int(row[field]) != value or value < 0:
            raise ValueError(f"{row['scenario']} seed={row['seed']} {field}={row[field]}, expected {value}")


def fusion_mode(root):
    marker = root / 'fusion.txt'
    # Historical data predates the switch and only ran with fusion disabled.
    if not marker.exists():
        return False
    mode = marker.read_text().strip()
    if mode not in ('true', 'false'):
        raise ValueError('Invalid fusion mode')
    return mode == 'true'


def check_counts(root, cases, *, allow_historical=False):
    fusion = fusion_mode(root)
    counts = {}
    for version in ('base', 'patch'):
        candidate = version == 'patch'
        with (root / ('counts-' + version + '.csv')).open(newline='') as file:
            reader = csv.DictReader(file)
            fields = set(reader.fieldnames or ())
            data = list(reader)
        if len(data) != 4 * len(cases):
            raise ValueError('Unexpected probe count for ' + version)
        # Only re-analysis may read files that predate the capability marker.
        historical = allow_historical and 'has_position_path' not in fields
        legacy = historical and fields.isdisjoint({'projected_rows', 'has_pair_prefix'})
        counts[version] = {}
        for name, case in cases.items():
            group = [r for r in data if r['scenario'] == name]
            if sorted(int(r['seed']) for r in group) != list(range(4)):
                raise ValueError('Expected four different inputs for ' + name)
            for row in group:
                # Older logs predate the marker, when only the candidate had this branch.
                fast = int(row.get('has_integer_path', candidate))
                if candidate and not fast:
                    raise ValueError('Candidate is missing the integer join path')
                multi = int(row.get('has_multi_path', 0))
                if fusion and candidate and not multi:
                    raise ValueError('Candidate is missing the multi-column delta path')
                # Even a zero-hit or narrow-only matrix must use a capable build.
                if candidate and not historical and int(row.get('has_position_path', 0)) != 1:
                    raise ValueError('Candidate requires has_position_path=1')
                check_seed(case, row, multi if fusion else fast, fusion, candidate and not legacy)
            counts[version][name] = {key: sum(int(r[key]) for r in group) / len(group)
                                     for key in group[0] if key not in ('scenario', 'seed')}
    return counts


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('matrix', type=Path)
    parser.add_argument('--full', action='store_true')
    parser.add_argument('--smoke', action='store_true')
    parser.add_argument('--write', type=Path)
    parser.add_argument('--probe', type=Path)
    args = parser.parse_args()
    cases = read_matrix(args.matrix, args.full)
    absent = REQUIRED.difference(map(parameters, cases.values()))
    print(f'{len(cases)} cases, {len(absent)} missing default contrasts'
          + (' (custom subset)' if absent else ''))
    if args.write:
        with args.write.open('w', newline='') as file:
            writer = csv.DictWriter(file, fieldnames=COLUMNS, lineterminator='\n')
            writer.writeheader()
            for case in cases.values():
                # Canonicalize numeric fields for the Java reader.
                for key in COLUMNS[1:]:
                    case[key] = int(case[key])
                if args.smoke:
                    case.update(warm=1, n=4, burst=1, block=1)
                writer.writerow(case)
    if args.probe:
        check_counts(args.probe, cases)
        print(f'Verified both engines, four inputs per case, fusion={fusion_mode(args.probe)}')


if __name__ == '__main__':
    main()
