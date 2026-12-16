package io.github.internetbugs.localainotif;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

/** Owned by :inference, under getNoBackupFilesDir(). No credentials in shared preferences. */
final class OnlineStore {
    private static final int MAGIC = 0x4e415031; // NAP1
    private final Path file;
    final Secrets secrets;

    interface Secrets {
        String seal(String url, String key) throws Exception;
        String open(String url, String sealed) throws Exception;
    }

    record Settings(long revision, long since, boolean enabled, boolean sensitiveLocal,
                    String url, String model, String sealed) {
        static final Settings OFF = new Settings(0, 0, false, true, "", "", "");
        boolean configured() { return !url.isEmpty() && !model.isEmpty() && !sealed.isEmpty(); }
        long routeVersion() { return enabled ? revision : 0L; }
        @Override public String toString() { return "OnlineSettings(revision=" + revision + ")"; }
    }

    OnlineStore(Path directory, Secrets secrets) {
        file = directory.resolve("online-api-v1.bin");
        this.secrets = secrets;
    }

    Settings read() throws IOException {
        // Reject damaged consent bits, not just a truncated URL or ciphertext.
        CRC32 crc = new CRC32();
        try (DataInputStream in = new DataInputStream(new CheckedInputStream(
                new BufferedInputStream(Files.newInputStream(file)), crc))) {
            if (in.readInt() != MAGIC) throw new IOException("invalid settings");
            Settings s = new Settings(in.readLong(), in.readLong(), in.readBoolean(), in.readBoolean(),
                    in.readUTF(), in.readUTF(), in.readUTF());
            if (crc.getValue() != in.readLong() || in.read() != -1 || s.revision <= 0 || s.since < 0 || s.model.length() > 256
                    || (!s.url.isEmpty() && !OnlineClient.validateUrl(s.url).equals(s.url))
                    || (s.enabled && (s.since == 0 || !s.configured()))) throw new IOException("invalid settings");
            return s;
        } catch (NoSuchFileException fresh) {
            if (!Files.isDirectory(file.getParent())) throw fresh;
            return Settings.OFF;
        }
    }

    /** Null means omitted, empty means clear. Caller serializes the comparison, commit and publication. */
    Settings save(Settings old, long expected, Boolean enabled, Boolean sensitiveLocal, boolean confirmed,
                  String url, String model, String key, long now) throws IOException {
        if (expected != old.revision || expected == Long.MAX_VALUE)
            throw new IllegalArgumentException("配置已变更，请刷新重试");
        boolean protect = sensitiveLocal == null ? old.sensitiveLocal : sensitiveLocal;
        boolean on = enabled == null ? old.enabled : enabled;
        if (((on && !old.enabled) || (!protect && old.sensitiveLocal)) && !confirmed)
            throw new IllegalArgumentException("请先确认通知外发范围");

        url = url == null ? old.url : url.trim();
        if (!url.isEmpty()) {
            try { url = OnlineClient.validateUrl(url); }
            catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("请填写有效的 HTTPS 地址"); }
        }
        model = model == null ? old.model : model.trim();
        if (model.length() > 256 || model.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("模型名称格式不正确");
        boolean originChange = !old.url.isEmpty() && (url.isEmpty() || !OnlineClient.sameOrigin(old.url, url));
        String sealed = originChange ? "" : old.sealed;
        if (originChange) on = false;
        if (key != null && !originChange) {
            if (key.isEmpty()) {
                sealed = "";
            } else {
                if (url.isEmpty()) throw new IllegalArgumentException("请先保存 HTTPS 地址");
                if (key.length() > 4096 || !key.chars().allMatch(c -> c >= 33 && c <= 126))
                    throw new IllegalArgumentException("密钥格式不正确");
                try { sealed = secrets.seal(url, key); }
                catch (Exception e) { throw new IllegalArgumentException("密钥加密失败，未保存"); }
            }
        }
        if (url.isEmpty() || model.isEmpty() || sealed.isEmpty()) {
            if (Boolean.TRUE.equals(enabled)) throw new IllegalArgumentException("请先填写地址、模型名称和密钥");
            on = false;
        }
        if (on && !old.enabled) {
            try {
                if (secrets.open(url, sealed).isBlank()) throw new IllegalStateException();
            } catch (Exception e) { throw new IllegalArgumentException("密钥不可用，请重新填写"); }
        }
        if (on == old.enabled && protect == old.sensitiveLocal && url.equals(old.url)
                && model.equals(old.model) && Objects.equals(sealed, old.sealed)) return old;
        // A new authorization never covers the historical notifications already on the device.
        Settings next = new Settings(old.revision + 1, on ? now : 0, on, protect, url, model, sealed);
        Path temp = Files.createTempFile(file.getParent(), ".online-", ".writing");
        CRC32 crc = new CRC32();
        try {
            try (FileOutputStream stream = new FileOutputStream(temp.toFile());
                 DataOutputStream out = new DataOutputStream(new CheckedOutputStream(stream, crc))) {
                out.writeInt(MAGIC);
                out.writeLong(next.revision); out.writeLong(next.since);
                out.writeBoolean(on); out.writeBoolean(protect);
                out.writeUTF(url); out.writeUTF(model); out.writeUTF(sealed);
                out.writeLong(crc.getValue());
                out.flush(); stream.getFD().sync();
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
        return next;
    }
}
