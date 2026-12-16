package io.github.internetbugs.localainotif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.internetbugs.localainotif.LivePrompts.Profile;
import io.github.internetbugs.localainotif.LivePrompts.Templates;
import static io.github.internetbugs.localainotif.LivePrompts.Profile.LOCAL;
import static io.github.internetbugs.localainotif.LivePrompts.Profile.ONLINE;

/** Actual on-disk content, CAS and request snapshots; no device or private notification data. */
public final class LivePromptRepositoryContractTest {
    private static int checks;
    private static final String RECAP = TaskPromptDefaults.RECAP_FIRST, RETRY = TaskPromptDefaults.RECAP_RETRY;
    private static final String SAVE = "prompt_live_save", RESET = "prompt_live_reset", ALL = "prompt_live_reset_all";
    private static final String EDIT = "核对每笔状态\n应用={{app}}\n标题={{title}}\n正文={{body}} 保留金额 🔎";

    static void check(boolean condition) { if (!condition) throw new AssertionError("check " + (checks+1)); ++checks; }
    interface Checked { void run() throws Exception; }
    static void fails(Class<? extends Throwable> type, Checked action) throws Exception {
        try { action.run(); } catch (Throwable e) { check(type.isInstance(e)); return; }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createDirectory(Path.of(args[0]));
        for (Profile profile : Profile.values()) exercise(Files.createDirectory(temp.resolve(profile.wire)), profile);
        isolation(temp);
        System.out.println("PASS local/online repository, persistence, CAS and snapshot assertions=" + checks);
    }

    private static void exercise(Path temp, Profile profile) throws Exception {
        PromptRepository repo = new PromptRepository(temp);
        Templates original = repo.read(profile);
        check(original.revision == 0 && original.overrides.isEmpty());
        String baseline = original.text(RECAP);
        Templates one = repo.change(profile, SAVE, RECAP, EDIT, 0);
        check(one.revision == 1 && one.text(RECAP).equals(EDIT) && one.custom(RECAP));
        check(original.text(RECAP).equals(baseline) && !original.custom(RECAP));
        check(new PromptRepository(temp).read(profile).text(RECAP).equals(EDIT));
        check(new PromptRepository(temp).snapshot().revision == 1);
        check(repo.change(profile, SAVE, RECAP, EDIT, 1) == one);
        fails(IllegalStateException.class, () -> repo.change(profile, SAVE, RECAP, "另一个编辑器" + EDIT, 0));
        for (String invalid : List.of("删掉了原文", "{{title}}{{body}}{{invalid}}", "{{title}}{{body}} {{",
                "x".repeat(4097), "\n  \t", "x\0bad")) {
            fails(IllegalArgumentException.class, () -> repo.change(profile, SAVE, RETRY, invalid, 1));
        }
        fails(IllegalArgumentException.class, () -> repo.change(profile, SAVE, "not.in.catalog", "x", 1));
        check(repo.read(profile) == one);
        Templates two = repo.change(profile, SAVE, RETRY, "正文={{body}}\n标题={{title}}\n应用={{app}}", 1);
        check(two.render(RETRY, "body", "{{title}} + $1", "title", "原题", "app", "应用")
                .equals("正文={{title}} + $1\n标题=原题\n应用=应用"));
        fails(IllegalArgumentException.class, () -> two.render(RETRY, "body", "abc"));
        fails(IllegalArgumentException.class, () -> two.render(RETRY, "body", "abc", "title", "t", "title", "t"));
        var amplification = new Templates(profile, 2, Map.of(RETRY, "{{title}}{{app}}" + "{{body}}".repeat(16)));
        fails(IllegalArgumentException.class, () -> amplification.render(RETRY, "app", "a", "body", "x".repeat(8192), "title", "t"));
        Templates three = repo.change(profile, RESET, RECAP, null, 2);
        check(three.revision == 3 && three.text(RECAP).equals(baseline));
        check(three.custom(RETRY) && !three.custom(RECAP));
        check(repo.change(profile, ALL, null, null, 3).overrides.isEmpty());
        check(repo.change(profile, ALL, null, null, 4).revision == 4);
        check(new PromptRepository(temp).snapshot().revision == 4);

        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger(), stale = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
        Runnable writer = () -> {
            try {
                go.await();
                repo.change(profile, SAVE, RECAP, Thread.currentThread().getName() + EDIT, 4);
                won.incrementAndGet();
            } catch (IllegalStateException conflict) { stale.incrementAndGet(); }
            catch (Throwable e) { unexpected.add(e); }
        };
        Thread a = new Thread(writer, "editor-1"), b = new Thread(writer, "editor-2");
        a.start(); b.start(); go.countDown(); a.join(); b.join();
        check(unexpected.isEmpty() && won.get() == 1 && stale.get() == 1 && repo.snapshot().revision == 5);

        // Unavailable storage must not be cached as a successful empty read, or publish failed edits.
        Path missing = temp.resolve("missing-parent");
        PromptRepository unavailable = new PromptRepository(missing);
        fails(IOException.class, () -> unavailable.read(profile));
        Files.createDirectory(missing);
        check(unavailable.read(profile).revision == 0);
        check(missing.equals(temp.resolve("missing-parent")) && Files.isDirectory(missing));
        Files.delete(missing);
        fails(IOException.class, () -> unavailable.change(profile, SAVE, RECAP, EDIT, 0));
        check(unavailable.snapshot().revision == 0);
    }

    private static void isolation(Path temp) throws Exception {
        PromptRepository repo = new PromptRepository(temp);
        var initial = repo.snapshot();
        repo.change(LOCAL, SAVE, RECAP, "本地" + EDIT, 0);
        // Editing the other tab is not a stale write. Both trigger a fresh scheduler revision.
        repo.change(ONLINE, SAVE, RECAP, "在线" + EDIT, 0);
        var both = new PromptRepository(temp).snapshot();
        check(both.revision == 2 && both.local.revision == 1 && both.online.revision == 1);
        check(both.local.text(RECAP).equals("本地" + EDIT) && both.online.text(RECAP).equals("在线" + EDIT));
        check(LivePrompts.with(initial, () -> LivePrompts.with(both, () -> LivePrompts.current() == both)
                && LivePrompts.current() == initial));
        fails(IllegalStateException.class, () -> LivePrompts.with(both, () -> { throw new IllegalStateException(); }));
        check(LivePrompts.current() == LivePrompts.defaults());
        fails(IllegalArgumentException.class, () -> new LivePrompts.Snapshot(both.online, both.local));

        CountDownLatch started = new CountDownLatch(1), done = new CountDownLatch(1);
        AtomicReference<String> inFlight = new AtomicReference<>();
        Thread job = new Thread(() -> LivePrompts.with(both, () -> {
            String first = LivePrompts.current().online.text(RECAP);
            started.countDown();
            try { done.await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
            inFlight.set(first + LivePrompts.current().local.text(RECAP));
            return null;
        }));
        job.start(); started.await();
        try {
            repo.change(ONLINE, ALL, null, null, 1);
            check(repo.snapshot().online.text(RECAP).equals(initial.online.text(RECAP)));
            check(repo.snapshot().local.text(RECAP).equals("本地" + EDIT));
            repo.change(LOCAL, SAVE, RECAP, initial.local.text(RECAP), 1);
        } finally { done.countDown(); job.join(); }
        check(inFlight.get().equals("在线" + EDIT + "本地" + EDIT));
        check(repo.snapshot().revision == 4 && !repo.snapshot().local.custom(RECAP));
        repo.change(ONLINE, SAVE, RECAP, "在线" + EDIT, 2);
        Files.write(temp.resolve("notification-prompts-v1.bin"), new byte[]{1, 2, 3});
        var damaged = new PromptRepository(temp);
        check(damaged.snapshot().local.text(RECAP).equals(initial.local.text(RECAP)));
        check(damaged.snapshot().online.text(RECAP).equals("在线" + EDIT));
        fails(IOException.class, () -> damaged.change(LOCAL, ALL, null, null, 0));
    }
}
