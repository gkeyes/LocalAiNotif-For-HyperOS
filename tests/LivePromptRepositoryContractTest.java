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

/** No Android APIs or private notifications: exercise the actual on-disk/CAS/snapshot implementation. */
public final class LivePromptRepositoryContractTest {
    private static int checks;
    static void check(boolean condition) { if (!condition) throw new AssertionError("check " + (checks+1)); ++checks; }
    interface Checked {void run() throws Exception;}
    static void fails(Class<? extends Throwable> type, Checked action) throws Exception {
        try { action.run(); } catch (Throwable e) { check(type.isInstance(e)); return; }
        throw new AssertionError("expected " + type.getSimpleName());
    }
    public static void main(String[] args) throws Exception {
        // The existing test runner creates and owns this scratch directory under its own mktemp.
        Path temp = Path.of(args[0]); Files.createDirectory(temp);
        PromptRepository repo = new PromptRepository(temp);
        LivePrompts.Snapshot original = repo.snapshot(); int count=0;
        for (LivePrompts.Entry e: LivePrompts.entries()) { LivePrompts.validate(e.id,e.builtin); ++count; }
        check(count == 6 && original.revision==0 && original.overrides.isEmpty());
        String recap=TaskPromptDefaults.RECAP_FIRST, data=TaskPromptDefaults.RECAP_RETRY;
        String baseline=original.text(recap), save="prompt_live_save", reset="prompt_live_reset";
        String edit="核对每笔状态\n应用={{app}}\n标题={{title}}\n正文={{body}} 保留金额 🔎";
        LivePrompts.Snapshot one=repo.change(save,recap,edit,0);
        check(one.revision==1 && one.text(recap).equals(edit) && one.custom(recap));
        check(original.text(recap).equals(baseline) && !original.custom(recap));
        check(new PromptRepository(temp).snapshot().text(recap).equals(edit));
        check(new PromptRepository(temp).snapshot().revision==1);
        check(repo.change(save,recap,edit,1)==one); // no-op never broadcasts or invalidates jobs
        fails(IllegalStateException.class, () -> repo.change(save,recap,"另一个编辑器 {{app}}{{title}}{{body}}",0));
        fails(IllegalArgumentException.class, () -> repo.change(save,data,"删掉了原文",1));
        fails(IllegalArgumentException.class, () -> repo.change(save,data,"{{title}}{{body}}{{invalid}}",1));
        fails(IllegalArgumentException.class, () -> repo.change(save,data,"{{title}}{{body}} {{",1));
        fails(IllegalArgumentException.class, () -> repo.change(save,recap,"x".repeat(4097),1));
        fails(IllegalArgumentException.class, () -> repo.change(save,recap,"\n  \t",1));
        fails(IllegalArgumentException.class, () -> repo.change(save,recap,"x\0bad",1));
        fails(IllegalArgumentException.class, () -> repo.change(save,"not.in.catalog","x",1));
        check(repo.snapshot()==one);
        LivePrompts.Snapshot two=repo.change(save,data,"正文={{body}}\n标题={{title}}\n应用={{app}}",1);
        check(two.render(data,"body","{{title}} + $1","title","原题","app","应用")
                .equals("正文={{title}} + $1\n标题=原题\n应用=应用"));
        fails(IllegalArgumentException.class, () -> two.render(data,"body","abc"));
        fails(IllegalArgumentException.class, () -> two.render(data,"body","abc","title","t","title","t"));
        LivePrompts.Snapshot amplification=new LivePrompts.Snapshot(2,Map.of(data,"{{title}}"+"{{body}}".repeat(16)));
        fails(IllegalArgumentException.class, () -> amplification.render(data,"app","a","body","x".repeat(8192),"title","t"));
        check(LivePrompts.with(one, () -> {
            boolean nested=LivePrompts.with(two, () -> LivePrompts.current().revision==2);
            return nested && LivePrompts.current()==one;
        }));
        fails(IllegalStateException.class, () -> LivePrompts.with(one, () -> {throw new IllegalStateException();}));
        check(LivePrompts.current()==LivePrompts.defaults());
        CountDownLatch started=new CountDownLatch(1), done=new CountDownLatch(1);
        AtomicReference<String> inFlight=new AtomicReference<>();
        Thread job=new Thread(() -> LivePrompts.with(two, () -> {
            started.countDown(); try {done.await();} catch(InterruptedException e){throw new RuntimeException(e);}
            inFlight.set(LivePrompts.current().text(recap)); return null; }));
        job.start(); started.await(); LivePrompts.Snapshot three=repo.change(reset,recap,null,2); done.countDown(); job.join();
        check(edit.equals(inFlight.get()) && three.revision==3 && three.text(recap).equals(baseline));
        check(three.custom(data) && !three.custom(recap));
        check(repo.change("prompt_live_reset_all",null,null,3).overrides.isEmpty());
        check(repo.change("prompt_live_reset_all",null,null,4).revision==4);
        check(new PromptRepository(temp).snapshot().revision==4);
        CountDownLatch go=new CountDownLatch(1); AtomicInteger won=new AtomicInteger(), stale=new AtomicInteger();
        List<Throwable> unexpected=Collections.synchronizedList(new ArrayList<>());
        Runnable writer=()->{try { go.await(); repo.change(save,recap,Thread.currentThread().getName()+" {{app}}{{title}}{{body}}",4); won.incrementAndGet(); }
            catch(IllegalStateException conflict){ stale.incrementAndGet(); } catch(Throwable e){ unexpected.add(e); }};
        Thread a=new Thread(writer,"editor-1"), b=new Thread(writer,"editor-2"); a.start(); b.start(); go.countDown(); a.join(); b.join();
        check(unexpected.isEmpty() && won.get()==1 && stale.get()==1 && repo.snapshot().revision==5);
        // Locked/unavailable storage must not get cached as a successful empty read.
        Path missing=temp.resolve("missing-parent"); PromptRepository unavailable=new PromptRepository(missing);
        fails(IOException.class,unavailable::snapshot);
        Files.createDirectory(missing); check(unavailable.snapshot().revision==0);
        // This is the empty private test directory just created, never an input/user directory.
        check(missing.equals(temp.resolve("missing-parent")) && Files.isDirectory(missing)); Files.delete(missing);
        fails(IOException.class, () -> unavailable.change(save,recap,edit,0));
        check(unavailable.snapshot().revision==0);
        System.out.println("PASS live catalog="+count+", storage/snapshot assertions="+checks);
    }
}
