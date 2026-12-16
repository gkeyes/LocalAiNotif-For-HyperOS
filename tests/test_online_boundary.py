"""Guard the Android IPC and storage boundary that cannot run on the SDK's stub JVM."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'src/io/github/internetbugs/localainotif'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def source(name):
    return (SRC / (name + '.java')).read_text(encoding='utf-8')


class OnlineBoundaryTest(unittest.TestCase):
    def test_settings_require_owner_before_initialization(self):
        provider = source('InferenceProvider')
        dispatch = provider.split('if (OnlineApi.GET.equals(method)', 1)[1].split('if (PromptEditorRpc.', 1)[0]
        self.assertIn('OnlineApi.SET.equals(method)', dispatch)
        self.assertIn('OnlineApi.TEST.equals(method)', dispatch)
        self.assertLess(dispatch.index('requireModuleCaller('), dispatch.index('online()'))
        self.assertNotIn('startInferenceRuntime', dispatch)
        self.assertNotIn('getOrCreateMiMoBroker', dispatch)
        self.assertIn('Binder.getCallingUid() == Process.SHELL_UID ? null : online()', provider)
        manifest = ET.parse(ROOT / 'AndroidManifest.xml')
        exported = [a.get(ANDROID + 'exported') for a in manifest.iter('activity')
                    if a.get(ANDROID + 'name') == '.OnlineApiActivity']
        self.assertEqual(['false'], exported)

    def test_projection_and_key_isolation(self):
        api = source('OnlineApi')
        public = api.split('void project(Bundle out)', 1)[1].split('\n    }', 1)[0]
        self.assertEqual({'ENABLED', 'AVAILABLE', 'REVISION'}, set(re.findall(r'out\.put\w+\((\w+),', public)))
        self.assertNotRegex(api, r'putString\(KEY\s*,')
        self.assertNotIn('putString(SEALED', api)
        self.assertIn('getNoBackupFilesDir()', source('InferenceProvider').split('private OnlineApi online()', 1)[1].split('\n    }', 1)[0])
        secrets = source('OnlineSecrets')
        self.assertIn('AndroidKeyStore', secrets)
        self.assertIn('AES/GCM/NoPadding', secrets)
        self.assertEqual(2, secrets.count('cipher.updateAAD(origin(url))'))
        for path in SRC.glob('Online*.java'):
            text = path.read_text(encoding='utf-8')
            for marker in ('Log.', 'printStackTrace(', 'ClipboardManager', 'getSharedPreferences(', 'System.out.'):
                self.assertNotIn(marker, text, path.name)
        for name in ('NotificationSummaries', 'ModuleMain', 'MiMoWorker', 'AboutActivity', 'MainActivity'):
            self.assertNotRegex(source(name), r'OnlineApi\.(?:KEY|URL|MODEL)\b|OnlineSecrets|OnlineClient\(')

    def test_private_editor_and_explicit_test(self):
        ui = source('OnlineApiActivity')
        for marker in ('敏感通知仅本地处理', '允许敏感通知外发', 'FLAG_SECURE', 'TYPE_TEXT_VARIATION_PASSWORD',
                       'input.setSaveEnabled(false)', 'IME_FLAG_NO_PERSONALIZED_LEARNING', 'IMPORTANT_FOR_AUTOFILL_NO'):
            self.assertIn(marker, ui)
        self.assertEqual(1, ui.count('request(OnlineApi.TEST,'))
        test = ui.split('private void startTest()', 1)[1].split('\n    }', 1)[0]
        self.assertIn('request(OnlineApi.TEST, input)', test)
        self.assertEqual(['REVISION'], re.findall(r'input\.put\w+\(OnlineApi\.(\w+),', test))

    def test_editor_uses_the_dialog_ime_and_same_save_action(self):
        ui = source('OnlineApiActivity')
        sheet = source('HyperSettingsUi').split('private static void fitEditorToIme(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('attachBottomSheetContent(this, dialog, card, input)', ui)
        for marker in ('setDecorFitsSystemWindows(false)', 'SOFT_INPUT_ADJUST_NOTHING',
                       'WindowInsets.Type.systemBars()', 'WindowInsets.Type.displayCutout()',
                       'WindowInsets.Type.ime()', 'insets.getInsets(safeTypes)', 'safe.bottom + padB',
                       'setWindowInsetsAnimationCallback', 'editor.requestFocus()'):
            self.assertIn(marker, sheet)
        self.assertNotIn('SOFT_INPUT_ADJUST_RESIZE', ui)
        action = ui.split('input.setOnEditorActionListener(', 1)[1].split('\n        });', 1)[0]
        self.assertIn('IME_ACTION_DONE', action)
        self.assertIn('commit.performClick()', action)
        self.assertNotIn('save(', action)
        self.assertIn('scroll.addOnLayoutChangeListener', ui)
        self.assertIn('input.getText().clear();', ui)

    def test_long_consent_scrolls_separately_from_buttons(self):
        confirm = source('HyperSettingsUi').split('static Dialog showConfirmDialog(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('scroll.addView(body', confirm)
        self.assertIn('body.addView(msg', confirm)
        self.assertIn('sheet.addView(btnRow', confirm)
        self.assertNotIn('body.addView(btnRow', confirm)

    def test_only_first_ipc_attempt_can_go_online(self):
        hook = source('ModuleMain').split('static Bundle callProvider(Context ctx, String method, Bundle input, BooleanSupplier allowed)', 1)[1]
        self.assertIn('attempt > 0 || restarts > 0', hook)
        self.assertLess(hook.index('request.remove(OnlineApi.POSTED)'), hook.index('callProviderOnceTimed('))
        scheduler = source('NotificationSummaries')
        self.assertIn('Config.KEY_INCLUDE_ITEM_SUMMARIES, false', scheduler)
        self.assertIn('OnlineApi.AVAILABLE', scheduler)
        self.assertIn('reply.getLong(OnlineApi.REVISION, 0L) == started.onlineRevision', scheduler)
        self.assertNotRegex(scheduler, r'extras\.put\w+\(OnlineApi\.')
