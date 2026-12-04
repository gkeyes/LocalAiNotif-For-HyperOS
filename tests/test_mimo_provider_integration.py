"""Integration guardrails for cold snapshots and the ONE pending-work wake callback."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'src/io/github/internetbugs/localainotif'
P = (SRC / 'InferenceProvider.java').read_text('utf-8')
N = (SRC / 'NotificationSummaries.java').read_text('utf-8')


def block(text, start, end):
    return text.split(start, 1)[1].split(end, 1)[0]


class MiMoIntegration(unittest.TestCase):
    def test_full_snapshot_separates_eligibility_and_connection(self):
        read = block(P, 'private Bundle getConfig() {', 'private synchronized Bundle setConfig(')
        for symptom in ('getOrCreateMiMoBroker()', 'wakeMiMoWorker()', 'bindService('):
            self.assertNotIn(symptom, read)
        self.assertIn('KEY_CAN_ENQUEUE, mimoBackend && (mimoReady || hasMiMoHost(context))', read)
        self.assertIn('KEY_CONNECTED, mimoReady', read)
        self.assertIn('broker.isGenerationVerified()', read)
        capable = block(N, 'boolean canAttemptInference(Bundle settings)', 'private static boolean shouldKeepModelAlive(')
        for k in ('KEY_CAN_ENQUEUE', 'KEY_MODEL_READY', 'KEY_CONNECTED'):
            self.assertIn(k, capable)

    def test_only_pending_broker_callback_can_bind(self):
        # No unconditional call to wakeMiMoWorker() on boot, reads, reset or generation setup.
        self.assertEqual(1, P.count('wakeMiMoWorker()'))  # declaration, not a call site
        self.assertEqual(1, P.count('this::wakeMiMoWorker'))
        self.assertIn('new MiMoBroker(context, this::wakeMiMoWorker, this::notifyMiMoConnectionChanged)', P)
        self.assertIn('releaseMiMoWakeBinding(epoch), 15L, TimeUnit.SECONDS', P)
        self.assertIn('epoch != 0L && epoch != mMiMoWakeEpoch', P)
        method = block(P, 'private void reconfigureMiMo(boolean enabled) {', 'private static ComponentName miMoService()')
        self.assertLess(method.index('getOrCreateMiMoBroker()'), method.index('broker.configure(enabled)'))
        self.assertIn('if (!enabled) releaseMiMoWakeBinding(0L)', method)
        self.assertIn('KEY_PREVIOUS_REVISION, previous', method)
        self.assertIn('setShareIdentityEnabled(true)', method)

    def test_no_mimo_directory_walk_in_either_ui(self):
        size = block((SRC / 'ModelCatalog.java').read_text('utf-8'), 'static ActiveSize read(', 'static boolean deleteRecursively(')
        self.assertLess(size.index('INFERENCE_BACKEND_MIMO.equals(config.getString(Config.KEY_INFERENCE_BACKEND))'), size.index('directorySizeBytes('))
        self.assertLess(size.index('INFERENCE_BACKEND_MIMO.equals(path)'), size.index('directorySizeBytes('))
