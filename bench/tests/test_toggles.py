import json, unittest

import _paths  # noqa: F401
import run


class ToggleParsingTest(unittest.TestCase):
    def test_parse(self):
        self.assertEqual(run.parse_toggles('npu=off+swarm=on+mesh'), {'npu': False, 'swarm': True, 'mesh': True})
        self.assertEqual(run.parse_toggles('NPU=false;wheel=0,cascade=yes'), {'npu': False, 'wheel': False, 'cascade': True})
        self.assertEqual(run.parse_toggles(''), {})

    def test_bad_input(self):
        with self.assertRaises(ValueError):
            run.parse_toggles('npu=maybe')
        with self.assertRaises(ValueError):
            run.parse_toggles('9lives=on')

    def test_agent_token_and_label(self):
        name, tog = run.parse_agent_token('tessera@swarm=on+npu=off')
        self.assertEqual(name, 'tessera')
        self.assertEqual(run.config_label(name, tog), 'tessera[npu=off,swarm=on]')
        self.assertEqual(run.config_label('tessera', {}), 'tessera')
        self.assertEqual(run.normalize_toggles({'npu': False, 'mesh': 'on'}), {'npu': False, 'mesh': True})

    def test_ablation_expansion(self):
        cfgs = run.expand_ablation([('tessera', {}), ('claude-code', {})], ['npu', 'mesh'], run.DEFAULT_AGENTS)
        labels = [run.config_label(n, t) for n, t in cfgs]
        self.assertEqual(labels, ['tessera', 'tessera[npu=off]', 'tessera[mesh=off]', 'claude-code'])

    def test_payload_and_env(self):
        body, unmapped = run.feature_payload({'npu': False, 'swarm': True, 'critic': False})
        self.assertEqual(body['features'], {'critic': False, 'npu': False, 'swarm': True})
        self.assertIs(body['parallelSwarmEnabled'], True)
        self.assertIs(body['enableCriticReview'], False)
        self.assertEqual(unmapped, ['npu'])
        self.assertEqual(body['evolvableConfig']['values'], {'router.cheapFirst': True})
        # No toggles: the shipped defaults (cheap-first cascade on), nothing else.
        self.assertEqual(run.feature_payload({}), ({'evolvableConfig': {'id': 'bench', 'values': {'router.cheapFirst': True}}}, []))
        off, unmapped = run.feature_payload({'cascade': False, 'spin': True})
        self.assertEqual(unmapped, [])
        self.assertEqual(off['evolvableConfig']['values'], {'router.cheapFirst': False, 'tools.spinBreakerEnforce': True})
        self.assertIs(off['spinBreakerEnforce'], True)
        env = run.feature_env({'npu': False, 'cascade': True})
        self.assertEqual(env['TESSERA_FEATURE_NPU'], '0')
        self.assertEqual(env['TESSERA_FEATURE_CASCADE'], '1')
        self.assertEqual(json.loads(env['BENCH_TOGGLES']), {'cascade': True, 'npu': False})

    def test_bindings_summary_drops_secrets(self):
        raw = json.dumps([{'role': 'worker', 'provider': 'gemini', 'model': 'm1', 'apiKey': 'SECRET', 'baseUrl': 'https://x'}])
        self.assertEqual(run.model_bindings_summary(raw), [{'role': 'worker', 'provider': 'gemini', 'model': 'm1'}])
        self.assertNotIn('SECRET', json.dumps(run.model_bindings_summary(raw)))


if __name__ == '__main__':
    unittest.main()
