package io.github.internetbugs.localainotif;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

import io.github.internetbugs.localainotif.LivePrompts.Profile;
import io.github.internetbugs.localainotif.LivePrompts.Templates;

/** One instance / single owning :inference process. Publish only after durable replacement. */
final class PromptRepository {
    private static final int MAGIC = 0x50524d31; // PRM1; modified UTF-8, bounded fields
    private final Path directory;
    private final Map<Profile, Templates> cache = new EnumMap<>(Profile.class);
    PromptRepository(Path privateDir) { directory = privateDir; }

    private Path file(Profile profile) {
        // Keep old edits in place. Never seed outbound messages with private local edits.
        return directory.resolve(switch (profile) {
            case LOCAL -> "notification-prompts-v1.bin";
            case ONLINE -> "notification-prompts-online-v1.bin";
        });
    }

    synchronized LivePrompts.Snapshot snapshot() {
        return new LivePrompts.Snapshot(available(Profile.LOCAL), available(Profile.ONLINE));
    }

    private Templates available(Profile profile) {
        try { return read(profile); }
        catch (IOException | SecurityException unavailable) {
            // Do not discard a healthy profile or cache a failure as successful editor state.
            return LivePrompts.defaults().forProfile(profile);
        }
    }

    synchronized Templates read(Profile profile) throws IOException {
        Templates state = cache.get(profile);
        if (state != null) return state;
        Path file = file(profile);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) throw new IOException("未知的提示词存储格式");
            long revision = in.readLong(); int n = in.readInt(), total = 0;
            if (revision < 0 || revision > Templates.MAX_REVISION || n < 0 || n > 256)
                throw new IOException("提示词存储无效");
            Map<String,String> values = new HashMap<>();
            for (int i=0; i<n; i++) {
                String id = in.readUTF(), text = in.readUTF();
                if (id.length() > 128 || (total+=text.length()) > LivePrompts.MAX_TOTAL) throw new IOException("提示词存储超限");
                // App upgrades may retire fields or change their required template slots.
                // Keep valid known overrides; an obsolete field must not break all inference.
                try {
                    LivePrompts.validate(id,text);
                    if (!text.equals(LivePrompts.entry(id).builtin(profile))) values.put(id,text);
                } catch (IllegalArgumentException obsolete) { /* only this entry reverts */ }
            }
            if (in.read() != -1) throw new IOException("提示词存储包含多余数据");
            state = new Templates(profile, revision, values);
        } catch (NoSuchFileException fresh) {
            // Never cache a false first-install state while credential-protected storage is offline.
            if (!Files.isDirectory(file.getParent())) throw fresh;
            state = LivePrompts.defaults().forProfile(profile);
        }
        cache.put(profile, state);
        return state;
    }

    /** save/reset/reset_all; stale writers cannot silently overwrite a newer editor. */
    synchronized Templates change(Profile profile, String action, String id, String text, long expected) throws IOException {
        Templates old = read(profile);
        if (expected < 0 || old.revision != expected) throw new IllegalStateException("其他编辑已保存，请刷新后再操作");
        HashMap<String,String> values = new HashMap<>(old.overrides);
        switch (action) {
            case "prompt_live_save" -> {
                LivePrompts.validate(id,text);
                if (LivePrompts.entry(id).builtin(profile).equals(text)) values.remove(id); else values.put(id,text);
            }
            case "prompt_live_reset" -> { LivePrompts.entry(id); values.remove(id); }
            case "prompt_live_reset_all" -> values.clear();
            default -> throw new IllegalArgumentException("未知的提示词操作");
        }
        if (old.overrides.equals(values)) return old;
        if (values.values().stream().mapToInt(String::length).sum() > LivePrompts.MAX_TOTAL)
            throw new IllegalArgumentException("自定义提示词总长度超限，请缩短文本");
        if (old.revision == Templates.MAX_REVISION) throw new IllegalStateException("提示词版本已达到上限");
        Templates next = new Templates(profile, old.revision + 1, values);
        Path file = file(profile);
        // Located in the app's private no-backup dir, not external storage or device logs.
        Path temp = Files.createTempFile(file.getParent(),".prompt-", ".writing");
        try {
            try (FileOutputStream fos = new FileOutputStream(temp.toFile());
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(fos))) {
                out.writeInt(MAGIC); out.writeLong(next.revision); out.writeInt(values.size());
                for (Map.Entry<String,String> v : values.entrySet()) { out.writeUTF(v.getKey()); out.writeUTF(v.getValue()); }
                out.flush(); fos.getFD().sync();
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
        cache.put(profile, next);
        return next;
    }
}
