"""Deterministic regression tests. No elapsed-time assertions."""
import tempfile
import unittest
from pathlib import Path

from analyze import tail_status
from check_workload import check_seed, read_matrix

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

    def test_tail_limits(self):
        self.assertEqual('max_only', tail_status(48, ('', ''), [-1, -1]))
        self.assertEqual('low_sample', tail_status(200, ('', ''), [-1, -1]))
        self.assertEqual('few_blocks', tail_status(2000, ('', ''), [-1, -1]))
        self.assertEqual('single_round', tail_status(2000, (-4, -1), [-1]))
        self.assertEqual('inconclusive', tail_status(2000, (-4, 2), [-1, -1]))
        self.assertEqual('inconsistent', tail_status(2000, (-4, -1), [-1, 1]))
        self.assertEqual('lower', tail_status(2000, (-4, -1), [-1, -1]))
        self.assertEqual('higher', tail_status(2000, (1, 4), [1, 1]))
