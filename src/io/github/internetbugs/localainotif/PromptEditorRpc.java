package io.github.internetbugs.localainotif;

import android.os.Bundle;

import java.io.IOException;
import java.util.ArrayList;

/** Module-UID-only DTOs. Task inputs, inference outputs and external model config never enter this API. */
final class PromptEditorRpc {
    static final String PROFILE = "profile";

    static boolean handles(String method) {
        return "prompt_live_list".equals(method) || "prompt_live_save".equals(method)
                || "prompt_live_reset".equals(method) || "prompt_live_reset_all".equals(method);
    }
    static Bundle call(PromptRepository repo, String method, String id, Bundle input, Runnable changed) {
        Bundle result = new Bundle();
        LivePrompts.Profile profile = null;
        try {
            profile = LivePrompts.Profile.parse(input == null ? null : input.getString(PROFILE));
            result.putString(PROFILE, profile.wire);
            if ("prompt_live_list".equals(method)) {
                LivePrompts.Templates s = repo.read(profile);
                ArrayList<Bundle> items = new ArrayList<>();
                for (LivePrompts.Entry entry : LivePrompts.entries()) {
                    Bundle item = new Bundle();
                    item.putString("id",entry.id); item.putString("group",entry.group);
                    item.putString("title",entry.title); String hint=entry.hint;
                    if (!entry.slots.isEmpty()) {
                        StringBuilder required=new StringBuilder();
                        for(String slot:entry.slots) required.append(" {{").append(slot).append("}}");
                        hint += "\n必须保留：" + required.toString().trim();
                    }
                    item.putString("hint",hint); item.putString("builtin",entry.builtin(profile));
                    item.putString("value",s.text(entry.id)); item.putBoolean("custom",s.custom(entry.id));
                    items.add(item);
                }
                result.putParcelableArrayList("items",items); result.putLong("revision",s.revision);
            } else {
                long rev = input == null ? -1L : input.getLong("revision",-1L);
                LivePrompts.Templates after = repo.change(profile, method, id,
                        input == null ? null : input.getString("text"), rev);
                // Do not report an already-committed save as failed merely because a wakeup failed.
                result.putLong("revision",after.revision);
                if (after.revision != rev) changed.run();
            }
            result.putBoolean("ok",true);
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.putBoolean("ok",false); result.putString("error",e.getMessage());
            if (profile != null) {
                try { result.putLong("revision",repo.read(profile).revision); }
                catch (IOException | SecurityException ignored) { }
            }
        } catch (IOException | SecurityException e) {
            result.putBoolean("ok",false); result.putString("error","无法读写此标签的提示词文件；没有保存新版本");
        }
        return result;
    }
    private PromptEditorRpc() { }
}
