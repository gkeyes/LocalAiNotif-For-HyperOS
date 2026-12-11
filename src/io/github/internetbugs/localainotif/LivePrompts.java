package io.github.internetbugs.localainotif;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/** Application-owned natural-language templates only. No eval, layout changes, or file references. */
final class LivePrompts {
    static final int MAX_CHARS = 4096; // per edited field, UTF-16 units
    static final int MAX_TOTAL = 48 * 1024; // keeps a list reply far below the Binder limit
    private static final ThreadLocal<Snapshot> REQUEST = new ThreadLocal<>();

    static final class Entry {
        final String id, group, title, hint, builtin;
        final List<String> slots;
        Entry(String id, String group, String title, String hint, String builtin, String... requiredSlots) {
            this.id = Objects.requireNonNull(id); this.group = Objects.requireNonNull(group);
            this.title = Objects.requireNonNull(title); this.hint = Objects.requireNonNull(hint);
            this.builtin = Objects.requireNonNull(builtin);
            this.slots = List.copyOf(Arrays.asList(requiredSlots));
            if (this.slots.size() != new HashSet<>(this.slots).size()) throw new IllegalArgumentException("重复的参数声明");
        }
    }
    private static final class Catalog {
        static final Map<String, Entry> BY_ID = build();
        static final Snapshot DEFAULT = new Snapshot(0L, Map.of());
        static Map<String, Entry> build() {
            ArrayList<Entry> entries = new ArrayList<>();
            // One catalog for both backends. Transport framing (MNN's marker, MiMo's single-message
            // envelope) lives in code and is deliberately not editable per backend.
            TaskPromptDefaults.addTo(entries);
            LinkedHashMap<String, Entry> byId = new LinkedHashMap<>();
            for (Entry e : entries) {
                if (byId.put(e.id, e) != null) throw new IllegalStateException("重复的提示词 ID: " + e.id);
                checkSlots(e,e.builtin);
            }
            return Collections.unmodifiableMap(byId);
        }
    }
    static Iterable<Entry> entries() { return Catalog.BY_ID.values(); }
    static Entry entry(String id) {
        Entry e = Catalog.BY_ID.get(id);
        if (e == null) throw new IllegalArgumentException("未知的提示词项目");
        return e;
    }
    static Snapshot defaults() { return Catalog.DEFAULT; }
    static Snapshot current() { Snapshot s = REQUEST.get(); return s == null ? defaults() : s; }
    static <T> T with(Snapshot s, Supplier<T> work) {
        Snapshot prev = REQUEST.get();
        REQUEST.set(Objects.requireNonNull(s));
        try { return work.get(); }
        finally { if (prev == null) REQUEST.remove(); else REQUEST.set(prev); }
    }
    static final class Snapshot {
        final long revision;
        final Map<String,String> overrides;
        Snapshot(long revision, Map<String,String> values) {
            if (revision < 0) throw new IllegalArgumentException("版本无效");
            this.revision = revision;
            this.overrides = Map.copyOf(values);
        }
        boolean custom(String id) { return overrides.containsKey(id); }
        String text(String id) { String v = overrides.get(id); return v == null ? entry(id).builtin : v; }
        String render(String id, String... args) {
            Entry e = entry(id);
            if ((args.length & 1) != 0) throw new IllegalArgumentException("模板参数必须成对");
            HashMap<String,String> argsMap = new HashMap<>();
            for (int i=0; i<args.length; i+=2) {
                if (!e.slots.contains(args[i]) || argsMap.put(args[i], Objects.requireNonNull(args[i+1])) != null)
                    throw new IllegalArgumentException("无效的模板参数");
            }
            if (argsMap.size() != e.slots.size()) throw new IllegalArgumentException("缺少模板参数");
            String body = text(id);
            if (argsMap.isEmpty()) return body;
            // Never scan an inserted notification, title, label or example for another variable.
            final int maxRendered = 65536; // also applies when templates are nested; never truncate notification data
            StringBuilder out = new StringBuilder(body.length()+64);
            int p = 0, start;
            while ((start=body.indexOf("{{", p)) >= 0) {
                int end = body.indexOf("}}", start+2);
                if (end < 0) throw new IllegalArgumentException("占位符没有闭合");
                String v = argsMap.get(body.substring(start+2, end));
                if(v == null) throw new IllegalArgumentException("未声明的占位符");
                if ((long)out.length() + (start-p) + v.length() > maxRendered)
                    throw new IllegalArgumentException("模板展开后过长，请减少重复占位符");
                out.append(body,p,start).append(v); p=end+2;
            }
            if ((long)out.length() + body.length()-p > maxRendered) throw new IllegalArgumentException("模板展开后过长");
            return out.append(body,p,body.length()).toString();
        }
    }
    static void validate(String id, String value) {
        Entry e = entry(id);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("提示词不能为空");
        if (value.length() > MAX_CHARS) throw new IllegalArgumentException("单条提示词最多 " + MAX_CHARS + " 个字符");
        for (int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if (Character.isHighSurrogate(c) && i+1<value.length() && Character.isLowSurrogate(value.charAt(i+1))) { ++i; continue; }
            if (Character.isSurrogate(c) || (Character.isISOControl(c) && c!='\n' && c!='\t' && c!='\r'))
                throw new IllegalArgumentException("文本含有不支持的控制字符");
        }
        checkSlots(e,value);
    }
    private static void checkSlots(Entry e, String text) {
        Set<String> found = new HashSet<>();
        int p = 0, start;
        while ((start=text.indexOf("{{",p)) >= 0) {
            int end=text.indexOf("}}",start+2);
            if(end<0) throw new IllegalArgumentException("占位符没有闭合");
            String slot=text.substring(start+2,end);
            if(!e.slots.contains(slot)) throw new IllegalArgumentException("含有本项不支持的占位符");
            found.add(slot); p=end+2;
        }
        for(String slot:e.slots) if(!found.contains(slot)) throw new IllegalArgumentException("必须保留 {{"+slot+"}}");
    }
    private LivePrompts() { }
}
