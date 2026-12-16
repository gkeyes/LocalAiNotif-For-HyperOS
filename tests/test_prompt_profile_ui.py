"""Prompt profile UI contracts; fake Binder and dispatch queues test the actual page Session.

Run: python3 -B tests/test_prompt_profile_ui.py (JDK 17; no Android device needed).
"""
from pathlib import Path
import subprocess
import tempfile
import unittest


SRC = Path(__file__).resolve().parents[1] / 'src/io/github/internetbugs/localainotif'
PAGE = (SRC / 'PromptEditorPage.java').read_text(encoding='utf-8')


def member(signature):
    start = PAGE.index('\n    ' + signature)
    end = PAGE.index('\n    }', start)
    return PAGE[start:end]


class PromptProfileUiTest(unittest.TestCase):
    def test_tabs_are_selected_in_place_and_allow_recovery(self):
        self.assertIn('PromptEditorPage.open(this, "")', (SRC / 'AboutActivity.java').read_text(encoding='utf-8'))
        layout = member('private void buildList()')
        for profile in ('LOCAL', 'ONLINE'):
            self.assertIn(f'profileTab(Profile.{profile})', layout)
        self.assertIn('HyperSettingsUi.createPillDrawable', layout)
        self.assertIn('info.setSelected(host.isSelected())', member('private TextView profileTab('))
        self.assertNotIn('setSingleLine', member('private TextView profileTab('))
        switch = member('private void selectProfile(')
        self.assertLess(switch.index('session.observer = null'), switch.index('session = inactive'))
        self.assertIn('resume()', switch)
        for token in ('startActivity', 'open(', 'writable()', 'session.pending'):
            self.assertNotIn(token, switch)

    def test_rows_and_reset_confirmations_are_scoped_to_the_rendered_profile(self):
        listing = member('private void renderList()')
        self.assertIn('shown.writable() ? shown.items : null', listing)
        self.assertLess(listing.index('groups.removeAllViews()'), listing.index('if (visible == null) return'))
        self.assertIn('session == shown && shown.writable() && shown.items == visible', listing)
        self.assertIn('open(activity, item.id(), shown.profile)', listing)
        self.assertIn('shown.revision', listing)
        self.assertIn('.putExtra(EXTRA_PROFILE, profile.wire)', member('private static void open('))
        self.assertIn('profileLabel(session.profile)', member('private void buildEditor()'))
        layout = member('private void buildList()')
        self.assertIn('tabLabel(session.profile)', layout)
        self.assertIn('session.revision', layout)
        self.assertIn('session == target && target.writable() && seen == target.revision',
                      member('private void confirmWrite('))

    def test_actual_session_keeps_rpc_revisions_and_drafts_separate(self):
        # Compile the page's actual non-View code. Android DTOs and thread dispatch are small doubles;
        # no service, installation, Android UI or IPC timing is exercised by this test.
        model = PAGE[PAGE.index('    private record Item('):PAGE.index('    private record Retained(')]
        constants = PAGE[PAGE.index('    private static final String LIST'):PAGE.index('    private static final String TAB_HELP')]
        bounds = '\n'.join(line for line in PAGE.splitlines()
                           if line.startswith(('    private static final int ITEM_COUNT',
                                               '    private static final int MAX_STATE_CHARS')))
        with tempfile.TemporaryDirectory() as tmp:
            java = Path(tmp) / 'PromptProfileUiContract.java'
            java.write_text(JVM_HEAD + constants + bounds + '\n' + model + JVM_TEST, encoding='utf-8')
            subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', tmp, str(java)], check=True)
            subprocess.run(['java', '-ea', '-cp', tmp, 'PromptProfileUiContract'], check=True)


JVM_HEAD = '''import java.util.*;
public class PromptProfileUiContract {
    enum Profile {
        LOCAL("local"), ONLINE("online");
        final String wire;
        Profile(String wire) { this.wire = wire; }
    }
    static class PromptEditorRpc { static final String PROFILE = "profile"; }
    static class HyperSettingsUi { static final String PROVIDER = "stub"; }
    static class LivePrompts { static final int MAX_CHARS = 4096; }
    static class TextUtils {
        static boolean isEmpty(String s) { return s == null || s.isEmpty(); }
        static boolean equals(CharSequence a, CharSequence b) { return Objects.equals(a, b); }
    }
    static class Bundle extends HashMap<String,Object> {
        void putString(String k, String v) { put(k, v); }
        void putInt(String k, int v) { put(k, v); }
        void putLong(String k, long v) { put(k, v); }
        void putBoolean(String k, boolean v) { put(k, v); }
        String getString(String k) { return (String)get(k); }
        String getString(String k, String d) { return (String)getOrDefault(k, d); }
        int getInt(String k) { return (int)getOrDefault(k, 0); }
        long getLong(String k, long d) { return (long)getOrDefault(k, d); }
        boolean getBoolean(String k) { return (boolean)getOrDefault(k, false); }
        @SuppressWarnings("unchecked") <T> ArrayList<T> getParcelableArrayList(String k, Class<T> c) {
            return (ArrayList<T>)get(k);
        }
    }
    static class Queue extends ArrayDeque<Runnable> {
        void execute(Runnable r) { add(r); }
        void post(Runnable r) { add(r); }
        void run() { while (!isEmpty()) remove().run(); }
    }
    static final Queue IO = new Queue(), MAIN = new Queue();
    static void drain() { IO.run(); MAIN.run(); }
    static String join(String left, String right) { return left + right; }
'''

JVM_TEST = '''
    static class ContentResolver {
        final Map<String, Long> versions = new HashMap<>(Map.of("local", 7L, "online", 2L));
        final Map<String, String> values = new HashMap<>(Map.of("local", "local edit", "online", "online default"));
        final List<String> calls = new ArrayList<>();
        boolean loseWrite, wrongReply;

        Bundle call(String uri, String method, String id, Bundle input) {
            String profile = input.getString("profile");
            assert versions.containsKey(profile);
            long rev = versions.get(profile);
            calls.add(profile + ":" + method);
            Bundle out = new Bundle();
            out.putString("profile", wrongReply ? "local" : profile);
            out.putBoolean("ok", true);
            if (LIST.equals(method)) {
                ArrayList<Bundle> rows = new ArrayList<>();
                for (int n = 0; n < 6; n++) {
                    Bundle row = new Bundle();
                    row.putString("id", "item" + n);
                    row.putString("builtin", profile + " default");
                    row.putString("value", n == 0 ? values.get(profile) : profile + " default");
                    rows.add(row);
                }
                out.put("items", rows);
            } else if (input.getLong("revision", -1) != rev) {
                out.putBoolean("ok", false);
                out.putString("error", "conflict");
            } else {
                if (SAVE.equals(method)) {
                    assert id.equals("item0");
                    values.put(profile, input.getString("text"));
                } else {
                    assert RESET_ALL.equals(method) && id == null;
                    values.put(profile, profile + " default");
                }
                versions.put(profile, ++rev);
                if (loseWrite) { loseWrite = false; throw new IllegalStateException("lost after commit"); }
            }
            out.putLong("revision", rev);
            return out;
        }
    }

    public static void main(String[] args) {
        var provider = new ContentResolver();
        var local = new Session(provider, "", Profile.LOCAL, null);
        var online = new Session(provider, "item0", Profile.ONLINE, null);
        local.request(LIST);
        online.request(LIST);
        assert !local.writable() && !online.writable();
        drain();
        assert local.revision == 7 && online.revision == 2;
        online.edit("synthetic draft");
        var state = online.state();
        assert new Session(provider, "item0", Profile.LOCAL, state).draft == null;
        assert new Session(provider, "item1", Profile.ONLINE, state).draft == null;
        assert new Session(provider, "item0", Profile.ONLINE, state).draft.equals("synthetic draft");

        provider.loseWrite = true;
        online.request(SAVE);
        online.request(SAVE); // no re-entry even before the first Binder result arrives
        drain();
        assert provider.calls.subList(2, 4).equals(List.of("online:" + SAVE, "online:" + LIST));
        assert provider.calls.size() == 4 && online.writeFailed && online.writable();
        assert online.draft == null && online.revision == 3; // read-back verified the committed edit
        assert provider.values.get("local").equals("local edit");

        online.edit("conflicting draft");
        provider.versions.put("online", 4L);
        online.request(SAVE);
        drain();
        assert online.conflict() && online.draft.equals("conflicting draft") && online.revision == 4;

        provider.wrongReply = true;
        online.request(LIST);
        drain();
        assert !online.writable() && online.revision == 4 && online.draft.equals("conflicting draft");
        online.request(SAVE);
        assert IO.isEmpty(); // wrong-profile read response cannot authorize a write
        provider.wrongReply = false;
        local.request(RESET_ALL);
        drain();
        assert local.revision == 8 && provider.versions.get("online") == 4;
        assert provider.values.get("local").equals("local default");
        assert provider.values.get("online").equals("synthetic draft");
    }
}'''


if __name__ == '__main__':
    unittest.main()
