"""Deterministic regression tests. No elapsed-time assertions."""
import csv
import tempfile
import unittest
from pathlib import Path

from analyze import tail_status
from check_workload import check_counts, check_seed, read_matrix

MATRIX = Path(__file__).with_name('matrix.csv')


class CoverageTest(unittest.TestCase):
    def test_default_includes_contrasts(self):
        read_matrix(MATRIX, require_full=True)

    def test_losing_a_contrast_fails_even_with_the_same_scenario_names(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'matrix.csv'
            path.write_text(MATRIX.read_text().replace('h16_f20,16,20,20,', 'h16_f20,16,20,1,'))
            with self.assertRaisesRegex(ValueError, 'Missing'):
                read_matrix(path, require_full=True)
            # Custom subsets are allowed, but malformed rows are never allowed.
            read_matrix(path)
            first = path.read_text().splitlines()[1]
            with path.open('a') as file:
                file.write(first + '\n')
            with self.assertRaisesRegex(ValueError, 'duplicate'):
                read_matrix(path)

    def test_full_outputs_do_not_prove_execution_of_twenty_chains(self):
        cases = read_matrix(MATRIX)
        row = dict(scenario='shared', seed=0, output_positions=64000, pair_calls=200,
                   pair_positions=3200, double_joins=3200, integer_fast_path=3200,
                   general_calls=200, cache_hits=0, cache_misses=400)
        check_seed(cases['h16_share1'], row, True)
        with self.assertRaisesRegex(ValueError, 'pair_positions'):
            check_seed(cases['h16_f20'], row, True)
        for field in ('integer_fast_path', 'double_joins', 'pair_calls', 'cache_hits'):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, field):
                check_seed(cases['h16_share1'], dict(row, **{field: row[field] + 1}), True)

    def test_fusion_requires_three_columns_and_unboxed_deltas(self):
        cases = read_matrix(MATRIX)
        row = dict(scenario='h16_f20', seed=0, output_positions=64000, pair_calls=0,
                   pair_positions=0, double_joins=64000, integer_fast_path=64000,
                   general_calls=4000, cache_hits=0, cache_misses=0, single_calls=4000,
                   triple_calls=4000, primitive_reads=64000)
        check_seed(cases['h16_f20'], row, True, fusion=True)
        for field in ('triple_calls', 'primitive_reads', 'integer_fast_path', 'single_calls'):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, field):
                check_seed(cases['h16_f20'], dict(row, **{field: 0}), True, fusion=True)
        with self.assertRaisesRegex(ValueError, 'pair_positions'):
            check_seed(cases['h16_f20'], row, True, fusion=False)
        # The original branch boxes every delta. Fractional values still use primitive reads.
        check_seed(cases['h16_f20'], dict(row, primitive_reads=0, integer_fast_path=0),
                   False, fusion=True)
        check_seed(cases['h16_frac'], dict(row, integer_fast_path=0), True, fusion=True)

    def test_legacy_pair_route_is_only_valid_as_a_baseline(self):
        case = read_matrix(MATRIX)['h16_f1']
        # Measured on 214c1cd: only the outer ZIP runs zipPair, with no position reuse.
        row = dict(scenario='h16_f1', seed=0, output_positions=3200, pair_calls=200,
                   pair_positions=3200, double_joins=3200, integer_fast_path=3200,
                   general_calls=200, cache_hits=0, cache_misses=400, single_calls=0,
                   triple_calls=0, primitive_reads=0, projected_rows=0, position_hits=0,
                   position_misses=0, row_hit_elements=0, boxed_reads=0, has_pair_prefix=0)
        check_seed(case, row, True)
        with self.assertRaisesRegex(ValueError, 'has_pair_prefix'):
            check_seed(case, row, True, candidate=True)
        del row['has_pair_prefix']
        with self.assertRaisesRegex(ValueError, 'has_pair_prefix'):
            check_seed(case, row, True, candidate=True)
        del row['projected_rows']
        with self.assertRaisesRegex(ValueError, 'projected_rows'):
            check_seed(case, row, True, candidate=True)

    def test_narrow_subset_still_requires_a_position_capable_candidate(self):
        case = read_matrix(MATRIX)['h1_f1']
        cases = {'h1_f1': case}
        # One match per row cannot trigger promotion on a 365-element history.
        row = dict(scenario='h1_f1', seed=0, output_positions=200, pair_calls=400,
                   pair_positions=400, double_joins=200, integer_fast_path=200, general_calls=0,
                   cache_hits=0, cache_misses=400, single_calls=0, triple_calls=0, primitive_reads=0,
                   projected_rows=0, position_hits=0, position_misses=0, row_hit_elements=0,
                   boxed_reads=0, has_pair_prefix=1, has_integer_path=1)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def write(version, **markers):
                values = dict(row, **markers)
                with (root / ('counts-' + version + '.csv')).open('w', newline='') as file:
                    writer = csv.DictWriter(file, fieldnames=list(values))
                    writer.writeheader()
                    for seed in range(4):
                        writer.writerow(dict(values, seed=seed))

            write('base', has_position_path=0)
            write('patch')
            check_counts(root, cases, allow_historical=True)
            with self.assertRaisesRegex(ValueError, 'has_position_path'):
                check_counts(root, cases)
            write('patch', has_position_path=0)
            for historical in (False, True):
                with self.assertRaisesRegex(ValueError, 'has_position_path'):
                    check_counts(root, cases, allow_historical=historical)
            write('patch', has_position_path=1)
            check_counts(root, cases)

    def test_position_counts_distinguish_grouped_and_cyclic_work(self):
        cases = read_matrix(MATRIX)
        row = dict(scenario='h16_f1', seed=0, output_positions=3200, pair_calls=8,
                   pair_positions=128, double_joins=64, integer_fast_path=64, general_calls=0,
                   cache_hits=0, cache_misses=8, single_calls=0, triple_calls=0, primitive_reads=0,
                   projected_rows=392, position_hits=6272, position_misses=0, row_hit_elements=0,
                   boxed_reads=0, has_pair_prefix=1)
        check_seed(cases['h16_f1'], row, True, candidate=True)
        grouped = dict(row, pair_calls=2, pair_positions=32, cache_misses=2,
                       projected_rows=398, position_misses=96)
        check_seed(cases['h16_grouped'], grouped, True, candidate=True)
        with self.assertRaises(ValueError):
            check_seed(cases['h16_grouped'], row, True, candidate=True)
        direct = dict(row, pair_calls=400, cache_misses=400, pair_positions=6400,
                      double_joins=3200, integer_fast_path=3200, projected_rows=0, position_hits=0)
        check_seed(cases['h16_f1'], direct, True)
        with self.assertRaises(ValueError):
            check_seed(cases['h16_f1'], direct, True, candidate=True)
        for field in ('position_hits', 'position_misses', 'projected_rows', 'row_hit_elements'):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, field):
                check_seed(cases['h16_f1'], dict(row, **{field: row[field] + 1}), True, candidate=True)

    def test_narrow_rows_preserve_mixed_probes(self):
        case = read_matrix(MATRIX)['mix_f20']
        row = dict(scenario='mix_f20', seed=0, output_positions=81000, pair_calls=1180,
                   pair_positions=3280, double_joins=1640, integer_fast_path=1640, general_calls=0,
                   cache_hits=980, cache_misses=1180, single_calls=0, triple_calls=0, primitive_reads=0,
                   projected_rows=5840, position_hits=158720, position_misses=0, row_hit_elements=0,
                   boxed_reads=0, has_pair_prefix=1)
        check_seed(case, row, True, candidate=True)
        with self.assertRaisesRegex(ValueError, 'pair_positions'):
            check_seed(case, dict(row, seed=2), True, candidate=True)
        check_seed(case, dict(row, seed=2, pair_calls=1140, cache_misses=1140, pair_positions=3240,
                              double_joins=1620, integer_fast_path=1620, projected_rows=5880,
                              position_hits=158760), True, candidate=True)

    def test_fused_reads_must_account_for_every_delta(self):
        case = read_matrix(MATRIX)['h16_f1']
        row = dict(scenario='h16_f1', seed=0, output_positions=3200, pair_calls=0, pair_positions=0,
                   double_joins=3200, integer_fast_path=0, general_calls=200, cache_hits=0,
                   cache_misses=0, single_calls=200, triple_calls=200, primitive_reads=0,
                   projected_rows=0, position_hits=0, position_misses=0, row_hit_elements=0,
                   boxed_reads=3200)
        check_seed(case, row, True, fusion=True)
        with self.assertRaisesRegex(ValueError, 'boxed_reads'):
            check_seed(case, dict(row, boxed_reads=3199), True, fusion=True)
        with self.assertRaisesRegex(ValueError, 'integer_fast_path'):
            check_seed(case, dict(row, integer_fast_path=3200), True, fusion=True)

    def test_tail_limits(self):
        self.assertEqual('max_only', tail_status(48, ('', ''), [-1, -1]))
        self.assertEqual('low_sample', tail_status(200, ('', ''), [-1, -1]))
        self.assertEqual('few_blocks', tail_status(2000, ('', ''), [-1, -1]))
        self.assertEqual('single_round', tail_status(2000, (-4, -1), [-1]))
        self.assertEqual('inconclusive', tail_status(2000, (-4, 2), [-1, -1]))
        self.assertEqual('inconsistent', tail_status(2000, (-4, -1), [-1, 1]))
        self.assertEqual('lower', tail_status(2000, (-4, -1), [-1, -1]))
        self.assertEqual('higher', tail_status(2000, (1, 4), [1, 1]))
