package io.github.internetbugs.localainotif;

import java.io.IOException;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/** No Android service or JSON implementation required. Only synthetic settings under the test's temp dir. */
public final class OnlinePolicyContractTest {
    private static int checks;
    private static final String URL = "https://fixture.invalid";
    private static final String KEY = "not-a-real-key";
    private static final OnlineStore.Secrets FAKE = new OnlineStore.Secrets() {
        @Override public String seal(String url, String key) { return "opaque"; }
        @Override public String open(String url, String sealed) { return KEY; }
    };

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private interface Attempt { void run() throws Exception; }
    private static void rejected(Attempt attempt) throws Exception {
        try { attempt.run(); throw new AssertionError("unconfirmed or inconsistent save"); }
        catch (IllegalArgumentException expected) { check(!expected.getMessage().contains(KEY), "fixed error"); }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createDirectory(Path.of(args[0]));
        OnlineStore store = new OnlineStore(dir, FAKE);
        var fresh = store.read();
        check(!fresh.enabled() && fresh.sensitiveLocal() && fresh.routeVersion() == 0, "new install or upgrade");
        rejected(() -> store.save(fresh, 0, true, null, true, null, null, null, null, 100));
        rejected(() -> store.save(fresh, 0, null, false, false, null, null, null, null, 100));
        rejected(() -> store.save(fresh, 0, null, null, false, "http://fixture.invalid", null, KEY, null, 100));
        rejected(() -> store.save(fresh, 0, null, null, false, URL, null, KEY + "\n", null, 100));
        var configured = store.save(fresh, 0, null, null, false, URL, "model-a", KEY, null, 100);
        check(!configured.enabled() && configured.configured() && configured.routeVersion() == 0, "save is not opt-in");
        Path file = dir.resolve("online-api-v1.bin");
        check(!Files.readString(file, StandardCharsets.ISO_8859_1).contains(KEY), "only sealed credential stored");
        check(!configured.toString().contains(URL) && !configured.toString().contains("opaque"), "no settings dump");
        rejected(() -> store.save(configured, 1, true, null, false, null, null, null, null, 200));
        rejected(() -> store.save(configured, 0, true, null, true, null, null, null, null, 200));
        var enabled = store.save(configured, 1, true, null, true, null, null, null, null, 200);
        check(enabled.equals(new OnlineStore(dir, FAKE).read()) && enabled.routeVersion() == 2
                && enabled.since() == 200 && enabled.sensitiveLocal(), "durable restart and consent timestamp");
        var relaxed = store.save(enabled, 2, null, false, true, null, null, null, null, 300);
        check(relaxed.enabled() && !relaxed.sensitiveLocal() && relaxed.since() == 300, "second opt-in independent");
        var off = store.save(relaxed, 3, false, null, false, null, null, null, null, 400);
        check(off.configured() && !off.sensitiveLocal() && off.routeVersion() == 0, "off preserves other settings");
        var back = store.save(off, 4, true, null, true, URL + ":443/other", null, null, null, 500);
        check(back.enabled() && !back.sensitiveLocal() && back.since() == 500, "same HTTPS origin keeps credential");
        var safer = store.save(back, 5, null, true, false, null, null, null, null, 600);
        check(safer.enabled() && safer.sensitiveLocal(), "protection can be restored without disabling API");
        var moved = store.save(safer, 6, null, null, false, URL + ":8443", null, null, null, 700);
        check(!moved.enabled() && moved.sealed().isEmpty() && store.read().equals(moved), "port change clears atomically");
        var next = store.save(moved, 7, true, null, true, null, null, KEY, null, 800);
        var changed = store.save(next, 8, null, null, false, "https://other.invalid", null, null, null, 900);
        check(!changed.enabled() && !changed.configured(), "host change clears");
        var reset = store.save(changed, 9, true, null, true, null, null, KEY, null, 1000);
        var removed = store.save(reset, 10, null, null, false, null, null, "", null, 1100);
        check(!removed.enabled() && removed.sealed().isEmpty() && !removed.url().isEmpty(), "explicit delete");
        check(removed.effort() == OnlineStore.Effort.OFF, "legacy setting keeps the model's own effort");
        var effort = store.save(removed, 11, null, null, false, null, null, null, OnlineStore.Effort.HIGH, 1200);
        check(effort.effort() == OnlineStore.Effort.HIGH && store.read().equals(effort), "effort persists");
        check(store.save(effort, 12, null, null, false, null, null, null, null, 1300) == effort,
                "omitting effort keeps it");

        Path legacy = Files.createDirectory(dir.resolve("legacy"));
        CRC32 crc = new CRC32();
        try (DataOutputStream out = new DataOutputStream(new CheckedOutputStream(
                new BufferedOutputStream(Files.newOutputStream(legacy.resolve("online-api-v1.bin"))), crc))) {
            out.writeInt(0x4e415031);
            out.writeLong(3); out.writeLong(100);
            out.writeBoolean(false); out.writeBoolean(true);
            out.writeUTF(OnlineClient.validateUrl(URL)); out.writeUTF("model-a"); out.writeUTF("opaque");
            out.writeLong(crc.getValue());
        }
        var upgraded = new OnlineStore(legacy, FAKE).read();
        check(upgraded.revision() == 3 && upgraded.configured()
                && upgraded.effort() == OnlineStore.Effort.OFF, "NAP1 upgrade defaults to model effort");

        byte[] damaged = Files.readAllBytes(file);
        damaged[21] ^= 1; // toggle just the sensitive-local bit
        Files.write(file, damaged);
        try { store.read(); throw new AssertionError("accepted corrupted consent"); }
        catch (IOException expected) { check(true, "damaged settings fail closed"); }

        AtomicInteger opened = new AtomicInteger();
        OnlineRouter router = new OnlineRouter(configured, FAKE, () -> 0, () -> {
            opened.incrementAndGet(); throw new AssertionError("unexpected request");
        });
        var disabled = router.new Session(1, new long[]{321}, false, false);
        check(!disabled.eligible(0, "普通通知") && disabled.generator(0).generate("", "mock", 12).isEmpty(), "off");
        router.replace(enabled);
        for (String value : List.of("取件码 8888", "核销码", "验证码", "动态口令", "付款成功 34.50 元", "银行提醒",
                "银行卡尾号", "支付通知", "已到账", "Your OTP is 0000", "Verification  code", "security code", "pick-up code")) {
            check(SensitiveNotification.matches(null, value), "sensitive fixture not detected");
        }
        var protectedRoute = router.new Session(2, new long[]{200, 201}, false, false);
        check(!protectedRoute.eligible(0, "ordinary") && protectedRoute.eligible(1, "普通会议")
                && !protectedRoute.eligible(2, "ordinary"), "strict post-time boundary");
        check(!protectedRoute.eligible(1, "取件码", "1234"), "sensitive title");
        check(!protectedRoute.group("日历", List.of("一", "二"), List.of("旧", "新")), "historical group local only");
        var group = router.new Session(2, new long[]{201, 202}, false, false);
        check(!group.group("日历", List.of("一", "二"), List.of("安排", "动态码 1234")), "mixed protected group");
        check(group.group("日历", List.of("一", "二"), List.of("安排", "下班")), "ordinary group");
        check(!router.new Session(2, new long[]{201}, false, true).eligible(0, "short"), "before clipping / channel hint");
        check(!router.new Session(1, new long[]{201}, false, false).eligible(0, "ordinary"), "stale request");
        check(!router.new Session(2, null, false, false).eligible(0, "ordinary"), "legacy or IPC retry");
        router.replace(relaxed);
        var allow = router.new Session(3, new long[]{301, 302}, false, true);
        check(allow.eligible(0, "验证码") && allow.group("支付", List.of("一", "二"), List.of("取件码", "a")), "allow all");
        check(!group.eligible(0, "ordinary") && group.receipt() < 0 && opened.get() == 0, "revoked session, zero requests");

        var original = new NotificationSummaries.PromptVersion(1, 1);
        var version = original.observe(1, 2);
        var delivered = version.delivery(null, false, 211);
        check(version != original && version.observe(1, 2) == version, "online policy advances delivery epoch once");
        check(delivered.offerItem(version, true) == 211 && delivered.offerItem(version, true) == 0, "classification once");
        check(delivered.offerItem(version, false) == 211 && delivered.offerItem(version, false) == 0, "recap separately once");
        check(delivered.offerGroup(version, "a") && !delivered.offerGroup(version, "a")
                && delivered.offerGroup(version, "b"), "only new group inputs");
        var previous = version.delivery(null, false, 212);
        check(previous.offerItem(version.observe(1, 3), false) == 0, "no historical invitation after change");
        check(!version.observe(1, 0).accepts(version, true, 1), "drop replies after turn-off");
        System.out.println("PASS online privacy, storage, delivery and revision checks=" + checks);
    }
}
