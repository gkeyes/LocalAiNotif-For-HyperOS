#!/usr/bin/env python3
"""Appearance-only IPC contracts. Run: python3 tests/test_visual_settings.py (JDK 17).

Source checks guard the cold dispatch/consumer boundaries. The JVM test runs the actual
preference projection and delta code; its framework doubles are not an Android IPC test.
"""
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

SRC = Path(__file__).resolve().parents[1] / 'src/io/github/internetbugs/localainotif'
PROVIDER = (SRC / 'InferenceProvider.java').read_text(encoding='utf-8')
MAIN = (SRC / 'MainActivity.java').read_text(encoding='utf-8')
GLOW = (SRC / 'GlowStyle.java').read_text(encoding='utf-8')


def method(text, name):
    # These Java methods are top-level class members; ignore call sites and inner blocks.
    header = re.search(r'^    (?:\w+\s+)+' + re.escape(name) + r'\([^)]*\)\s*\{', text, re.M)
    if not header:
        raise AssertionError('Missing method: ' + name)
    return text[header.end():text.index('\n    }', header.end())]


def visual_branch(which):
    call = method(PROVIDER, 'call')
    start = call.index('if (VisualSettings.METHOD_' + which)
    return call[start:call.index('\n        }', start)]


class VisualPathTest(unittest.TestCase):
    def test_cold_provider_and_both_early_returns(self):
        call = method(PROVIDER, 'call')
        get, save = visual_branch('GET'), visual_branch('SET')
        for branch in (get, save):
            self.assertLess(call.index(branch), call.index('MiMoProtocol.isWorkerMethod('))
            self.assertLess(call.index(branch), call.index('switch (method)'))
        self.assertIn('return out;', get)
        self.assertIn('return commitVisualSettings(', save)
        self.assertLess(get.index('requireConfigReader(caller)'), get.index('configPrefs()'))
        self.assertLess(save.index('requireModuleCaller('), save.index('VisualSettings.validDelta('))
        self.assertLess(save.index('VisualSettings.validDelta('), save.index('configPrefs()'))
        # Include class/instance field initializers, not just onCreate.
        paths = [PROVIDER[:PROVIDER.index('public boolean onCreate(')], method(PROVIDER, 'onCreate'),
                 get, save, *(method(PROVIDER, n) for n in ('readVisualInto', 'commitVisualSettings',
                 'configPrefs', 'requireConfigReader', 'requireModuleCaller', 'canRunInference',
                 'isSystemConfigReader', 'error'))]
        for path in paths:
            for heavy in ('new MiMoBroker(', 'getOrCreateMiMoBroker(', 'wakeMiMoWorker(',
                          'bindService(', 'startInferenceRuntime(', 'schedulePreloadAsync(',
                          'getConfig()', 'setConfig(', 'LlmEngine.', 'ModelCatalog.',
                          'ACTION_CONFIG_CHANGED', 'DiagnosticLog.enableFileSink('):
                self.assertNotIn(heavy, path)
        self.assertIn('getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)',
                      method(PROVIDER, 'configPrefs'))

    def test_same_writer_and_full_compatibility(self):
        write = method(PROVIDER, 'commitVisualSettings')
        for name in ('commitVisualSettings', 'readVisualInto'):
            self.assertIn('synchronized (mVisualLock)', method(PROVIDER, name))
        stages = ['VisualSettings.stage(prefs, editor, input)', 'if (!editor.commit()) return error(',
                  'VisualSettings.readInto(prefs, out)', 'context.sendBroadcast(',
                  'out.putString(OUT_STATUS, STATUS_OK)']
        self.assertEqual(sorted(write.index(s) for s in stages), [write.index(s) for s in stages])
        self.assertIn('.setPackage("com.android.systemui")', write)
        full_write = method(PROVIDER, 'setConfig')
        self.assertIn('commitVisualSettings(prefs, editor, input)', full_write)
        self.assertIn('Bundle out = getConfig()', full_write)
        full_read = method(PROVIDER, 'getConfig')
        self.assertIn('readVisualInto(prefs, out)', full_read)
        for key in ('KEY_MODEL_PATH', 'KEY_NOTIFICATION_THRESHOLD', 'KEY_ENGINE_LOADED', 'KEY_MODEL_READY'):
            self.assertIn(key, full_read)

    def test_clients_do_not_fallback_or_apply_a_partial_reply_as_full(self):
        seed = method(GLOW, 'initInSystemUi')
        self.assertIn('VisualSettings.METHOD_GET', seed)
        self.assertNotIn('"get_config"', seed)
        self.assertIn('users.isUserUnlocked()', seed)
        self.assertIn('seed.finish(fields)', seed)
        save = method(MAIN, 'saveVisualConfig')
        self.assertIn('OPTION_IO.execute(', save)
        self.assertIn('VisualSettings.METHOD_SET', save)
        self.assertIn('isFinishing() || isDestroyed()', save)
        self.assertIn('applyVisualRows(saved)', save)
        for name in ('showInkMenu', 'saveGlowStyle'):
            self.assertIn('saveVisualConfig(', method(MAIN, name))
        paths = '\n'.join(method(MAIN, n) for n in ('showInkMenu', 'showGlowStyleMenu',
                         'saveGlowStyle', 'saveVisualConfig', 'applyVisualRows', 'setGlowStyleVisual'))
        for full in ('saveConfigAsync(', 'applyConfigBundle(', 'refreshConfigFromProvider(',
                     'renderModelEntry(', 'ModelCatalog.', 'getSharedPreferences('):
            self.assertNotIn(full, paths)
        self.assertNotRegex(paths, r'mLastConfig\s*=(?!=)')

    def test_explicit_keepalive_and_cold_worker_acl(self):
        self.assertIn('startInferenceRuntime(true)', method(PROVIDER, 'triggerPreloadIfEnabled'))
        runtime = method(PROVIDER, 'startInferenceRuntime')
        self.assertLess(runtime.index('Config.KEY_ALWAYS_LOAD_MODEL'),
                        runtime.index('if (mAlwaysLoadModel && isMnnBackend()) schedulePreloadAsync()'))
        self.assertNotIn('getOrCreateMiMoBroker(', runtime)
        worker = method(PROVIDER, 'call').split('if (MiMoProtocol.isWorkerMethod(method))', 1)[1]
        self.assertLess(worker.index('requireAiServiceUid(caller)'), worker.index('getOrCreateMiMoBroker()'))
        self.assertIn('broker.handleWorkerCall(method, arg, extras)', worker)

    def test_real_preference_projection_on_jvm(self):
        # The helper compiles against only the two tiny framework APIs it may use. No engine,
        # context, SQLite, app-side SharedPreferences or system_server mock is linked here.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, source in {'SharedPreferences.java': PREFS_API, 'Bundle.java': BUNDLE_API,
                                 'ProjectionTest.java': JVM_TEST}.items():
                (root / name).write_text(source, encoding='utf-8')
            subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', str(root),
                            str(SRC / 'Config.java'), str(SRC / 'VisualSettings.java'),
                            *map(str, root.glob('*.java'))], check=True)
            subprocess.run(['java', '-ea', '-cp', str(root),
                            'io.github.internetbugs.localainotif.ProjectionTest'], check=True)


PREFS_API = '''package android.content;
public interface SharedPreferences {
    String getString(String key, String def); boolean getBoolean(String key, boolean def);
    boolean contains(String key);
    interface Editor {
        Editor putString(String key, String value); Editor putBoolean(String key, boolean value);
    }
}'''

BUNDLE_API = '''package android.os;
public final class Bundle {
    private final java.util.Map<String,Object> data = new java.util.HashMap<>();
    public boolean isEmpty() { return data.isEmpty(); }
    public boolean containsKey(String k) { return data.containsKey(k); }
    public java.util.Set<String> keySet() { return data.keySet(); }
    public Object get(String k) { return data.get(k); }
    public String getString(String k) { return (String) data.get(k); }
    public boolean getBoolean(String k) { return (boolean) data.get(k); }
    public void putString(String k, String v) { data.put(k, v); }
    public void putBoolean(String k, boolean v) { data.put(k, v); }
}'''

JVM_TEST = '''package io.github.internetbugs.localainotif;
import android.content.SharedPreferences;
import android.os.Bundle;
import java.util.*;
public class ProjectionTest {
    static final String G = Config.KEY_GLOW_STYLE, I = Config.KEY_INK_SHIMMER;
    static class Store implements SharedPreferences {
        final Map<String, Object> values = new HashMap<>();
        public boolean contains(String k) { return values.containsKey(k); }
        public boolean getBoolean(String k, boolean def) { return (boolean) values.getOrDefault(k, def); }
        public String getString(String k, String def) { return (String) values.getOrDefault(k, def); }
        class Tx implements SharedPreferences.Editor {
            final Map<String,Object> staged = new HashMap<>();
            public Tx putString(String k, String v) { staged.put(k,v); return this; }
            public Tx putBoolean(String k, boolean v) { staged.put(k,v); return this; }
            void commit() { values.putAll(staged); }
        }
    }
    static void check(Store prefs, String colour, boolean ink) {
        Bundle b = new Bundle(); VisualSettings.readInto(prefs, b);
        assert b.keySet().equals(Set.of(I, G));
        assert colour.equals(b.getString(G)) && b.getBoolean(I) == ink;
    }
    public static void main(String[] args) {
        Store s = new Store(); check(s, "xiaoai", false);
        s.values.put(G, "ink_shimmer"); check(s, "xiaoai", true);
        s.values.put(I, false); check(s, "xiaoai", false); s.values.remove(I);
        Bundle d = new Bundle(); assert !VisualSettings.validDelta(null) && !VisualSettings.validDelta(d);
        d.putString(G, "nebula"); assert VisualSettings.validDelta(d);
        Store.Tx tx = s.new Tx(); tx.putBoolean("unrelated", true); // mixed old set_config
        VisualSettings.stage(s, tx, d); check(s, "xiaoai", true); // only staged
        tx.commit(); check(s, "nebula", true); assert s.getBoolean("unrelated", false);
        Bundle ink = new Bundle(); ink.putBoolean(I, false); assert VisualSettings.validDelta(ink);
        Store.Tx off = s.new Tx(); VisualSettings.stage(s, off, ink); off.commit(); check(s, "nebula", false);
        d.putString(G, "unsupported"); d.putBoolean(I, true); assert VisualSettings.validDelta(d);
        Store.Tx both = s.new Tx(); VisualSettings.stage(s, both, d); both.commit(); check(s, "xiaoai", true);
        d.putString("model_path", "not visual"); assert !VisualSettings.validDelta(d);
        d = new Bundle(); d.putString(I, "true"); assert !VisualSettings.validDelta(d);
        d = new Bundle(); d.putBoolean(G, true); assert !VisualSettings.validDelta(d);
        assert s.getBoolean("unrelated", false);
    }
}'''

if __name__ == '__main__':
    unittest.main()
