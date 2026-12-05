"""Exercise the private editor -> store -> final MiMo message path, without a model or Android device."""
from pathlib import Path
import subprocess
import tempfile
import unittest

SRC = Path(__file__).resolve().parents[1] / 'src/io/github/internetbugs/localainotif'


class LivePromptRpcTest(unittest.TestCase):
    def test_owner_gate_is_before_file_or_runtime_access(self):
        provider = (SRC/'InferenceProvider.java').read_text()
        dispatch = provider.split('if (PromptEditorRpc.handles(method)) {',1)[1].split('\n        }',1)[0]
        self.assertLess(dispatch.index('requireModuleCaller('),dispatch.index('promptRepository()'))
        gate = provider.split('private void requireModuleCaller(String message)',1)[1].split('\n    }',1)[0]
        self.assertIn('Binder.getCallingUid() != Process.myUid()',gate)
        self.assertNotIn('canRunInference',dispatch)
        self.assertNotIn('startInferenceRuntime',dispatch)
        self.assertIn('getNoBackupFilesDir()',provider)
        read = provider.split('private Bundle getConfig() {',1)[1].split('private synchronized Bundle setConfig',1)[0]
        self.assertIn('KEY_PROMPT_LIVE_REVISION',read)
        for token in ['.overrides','LivePrompts.entries()', 'PromptEditorRpc.call']:
            self.assertNotIn(token,read)
        page = (SRC/'PromptEditorPage.java').read_text()
        self.assertNotIn('getSharedPreferences(',page)
        self.assertNotIn('android.util.Log',page)
        self.assertNotIn('ClipboardManager',page)

    def test_read_save_reread_new_request_restore(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)
            (path/'Bundle.java').write_text(BUNDLE)
            (path/'RpcContract.java').write_text(CONTRACT)
            sources=[str(SRC/(f+'.java')) for f in ('PromptEditorRpc','PromptRepository','LivePrompts','TaskPromptDefaults','MiMoPromptDefaults')]
            subprocess.run(['javac','--release','17','-encoding','UTF-8','-d',tmp,*sources,str(path/'Bundle.java'),str(path/'RpcContract.java')],check=True)
            subprocess.run(['java','-ea','-Xverify:all','-cp',tmp,'io.github.internetbugs.localainotif.RpcContract',tmp],check=True)


BUNDLE='''package android.os;
import java.util.*;
public class Bundle {
    private final Map<String,Object> m=new HashMap<>();
    public String getString(String k){return (String)m.get(k);} public void putString(String k,String v){m.put(k,v);}
    public boolean getBoolean(String k){return (boolean)m.getOrDefault(k,false);} public void putBoolean(String k,boolean v){m.put(k,v);}
    public long getLong(String k,long d){return (long)m.getOrDefault(k,d);} public void putLong(String k,long v){m.put(k,v);}
    public void putParcelableArrayList(String k,ArrayList<Bundle> v){m.put(k,v);}
    @SuppressWarnings("unchecked") public ArrayList<Bundle> rows(){return (ArrayList<Bundle>)m.get("items");}
}'''
CONTRACT='''package io.github.internetbugs.localainotif;
import android.os.Bundle; import java.nio.file.Path; import java.util.*; import java.util.concurrent.atomic.AtomicInteger;
public class RpcContract {
    public static void main(String[] args) throws Exception {
        var path=Path.of(args[0]); var store=new PromptRepository(path); var changes=new AtomicInteger();
        var opt="mimo.recap"; String marker="仅供测试的金额提示", input="合成通知";
        var before=store.snapshot(); var list=PromptEditorRpc.call(store,"prompt_live_list",null,null,changes::incrementAndGet);
        assert list.getBoolean("ok") && list.rows().size()==30;
        assert list.rows().stream().allMatch(b->b.getString("builtin").equals(b.getString("value")) && !b.getBoolean("custom"));
        var in=new Bundle(); in.putLong("revision",0L); in.putString("text",marker);
        var saved=PromptEditorRpc.call(store,"prompt_live_save",opt,in,changes::incrementAndGet);
        assert saved.getBoolean("ok") && saved.getLong("revision",-1)==1 && changes.get()==1;
        var reloaded=new PromptRepository(path); var after=reloaded.snapshot();
        var v=PromptEditorRpc.call(reloaded,"prompt_live_list",null,null,changes::incrementAndGet).rows().stream().filter(b->opt.equals(b.getString("id"))).findFirst().get();
        assert v.getBoolean("custom") && v.getString("value").equals(marker) && !v.getString("builtin").equals(marker);
        assert MiMoPromptDefaults.render(after,"recap","规则",input).contains(marker);
        assert !MiMoPromptDefaults.render(before,"recap","规则",input).contains(marker);
        assert !MiMoPromptDefaults.render(after,"summary","规则",input).contains(marker);
        Bundle conflict=PromptEditorRpc.call(store,"prompt_live_reset",opt,in,changes::incrementAndGet);
        assert !conflict.getBoolean("ok") && conflict.getLong("revision",-1)==1 && changes.get()==1;
        in.putLong("revision",1); in.putString("text"," ");
        assert !PromptEditorRpc.call(store,"prompt_live_save",opt,in,changes::incrementAndGet).getBoolean("ok");
        assert PromptEditorRpc.call(store,"prompt_live_reset_all",null,in,changes::incrementAndGet).getBoolean("ok");
        assert changes.get()==2 && MiMoPromptDefaults.render(store.snapshot(),"recap","规则",input)
                .equals(MiMoPromptDefaults.render(before,"recap","规则",input));
        in.putLong("revision",2); assert PromptEditorRpc.call(store,"prompt_live_reset_all",null,in,changes::incrementAndGet).getBoolean("ok");
        assert changes.get()==2; System.out.println("OK owner-editor RPC / persistence / final message / restore");
    }
}'''
