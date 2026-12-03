package io.github.internetbugs.localainotif;

import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

final class ReleaseUpdate {
    static final String REPOSITORY = "gkeyes/LocalAiNotif-For-HyperOS";
    static final String REPO_URL = "https://github.com/" + REPOSITORY;
    private static final String LATEST_URL = "https://api.github.com/repos/" + REPOSITORY + "/releases/latest";
    // Four-part personal releases sort after legacy -mimo/-mimo-fixN of the same base version.
    // Do not accept the author's unsuffixed three-part versions.
    private static final Pattern VERSION = Pattern.compile(
            "v?([0-9]{1,9})\\.([0-9]{1,9})\\.([0-9]{1,9})"
                    + "(?:\\.([1-9][0-9]{0,8})|-mimo(?:-fix([1-9][0-9]{0,8}))?)");
    private static final Pattern HTML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern INSTALL_SECTION_HEADING =
            Pattern.compile("^#{1,3}[ \\t]+选择安装包[ \\t]*$");
    private static final Pattern ANY_HEADING = Pattern.compile("^(#{1,6})[ \\t]+(.+?)(?:[ \\t]+#+)?$");
    private static final Pattern LIST_ITEM = Pattern.compile("^([ \\t]*)(?:([-*+])|(\\d+)\\.)[ \\t]+(.+)$");
    private static final Pattern BLOCKQUOTE = Pattern.compile("^>[ \\t]?(.*)$");
    private static final Pattern GITHUB_ALERT =
            Pattern.compile("^\\[!(IMPORTANT|NOTE|TIP|WARNING|CAUTION)\\]$");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile("^(?:-[ \\t]*){3,}$|^(?:\\*[ \\t]*){3,}$|^(?:_[ \\t]*){3,}$");
    private static final String INSTALL_SECTION_FOOTER =
            "两者功能、包名和正式签名相同，选择一个安装即可。";
    private static final int MAX_NOTES_LENGTH = 16_384;

    enum NoteBlockType { HEADING, BULLET, QUOTE, PARAGRAPH, DIVIDER }

    enum InlineStyle { PLAIN, BOLD, CODE }

    record InlineSpan(InlineStyle style, String text) {}

    record NoteBlock(NoteBlockType type, int level, String marker, List<InlineSpan> spans) {}

    final String tag;
    final String apkName;
    final String downloadUrl;
    final long size;
    final String notes;

    private ReleaseUpdate(String tag, String apkName, String downloadUrl, long size, String notes) {
        this.tag = tag;
        this.apkName = apkName;
        this.downloadUrl = downloadUrl;
        this.size = size;
        this.notes = notes != null ? notes : "";
    }

    static ReleaseUpdate check(String installedVersion) throws IOException, JSONException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(LATEST_URL).openConnection();
        try {
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "LocalAiNotif/" + installedVersion);
            try (InputStream input = connection.getInputStream()) {
                String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                return fromRelease(new JSONObject(json), installedVersion);
            }
        } finally {
            connection.disconnect();
        }
    }

    static ReleaseUpdate fromRelease(JSONObject release, String installedVersion) throws JSONException {
        String tag = release.getString("tag_name");
        if (release.getBoolean("draft") || release.getBoolean("prerelease")) {
            throw new JSONException("Expected a published stable release");
        }
        // A release on another channel must not be offered as an update for a personal signer.
        if (!isNewerOnThisChannel(tag, installedVersion)) return null;

        String rawBody = release.isNull("body") ? "" : release.optString("body", "");
        String notes = cleanNotes(rawBody);
        String version = tag.startsWith("v") ? tag.substring(1) : tag;
        String apkName = "LocalAiNotif-v" + version + ".apk";
        String expectedUrl = REPO_URL + "/releases/download/" + tag + "/" + apkName;
        JSONArray assets = release.getJSONArray("assets");
        for (int index = 0; index < assets.length(); index++) {
            JSONObject asset = assets.getJSONObject(index);
            if (apkName.equals(asset.optString("name")) && "uploaded".equals(asset.optString("state"))
                    && expectedUrl.equals(asset.optString("browser_download_url")) && asset.optLong("size") > 0) {
                return new ReleaseUpdate(tag, apkName, expectedUrl, asset.getLong("size"), notes);
            }
        }
        return new ReleaseUpdate(tag, apkName, null, 0, notes);
    }

    static String cleanNotes(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) return "";
        String normalized = rawBody.replace("\r\n", "\n").replace('\r', '\n');
        normalized = HTML_COMMENT.matcher(normalized).replaceAll("");
        String[] lines = normalized.split("\n", -1);
        List<String> kept = new ArrayList<>(lines.length);
        boolean skippingInstallSection = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (skippingInstallSection) {
                if (INSTALL_SECTION_FOOTER.equals(trimmed)) {
                    skippingInstallSection = false;
                    continue;
                }
                if (ANY_HEADING.matcher(trimmed).matches()) {
                    skippingInstallSection = false;
                } else {
                    continue;
                }
            }
            if (INSTALL_SECTION_HEADING.matcher(trimmed).matches()) {
                skippingInstallSection = true;
                continue;
            }
            kept.add(line);
        }
        int start = 0;
        while (start < kept.size() && kept.get(start).trim().isEmpty()) {
            start++;
        }
        int end = kept.size();
        while (end > start && kept.get(end - 1).trim().isEmpty()) {
            end--;
        }
        if (start >= end) return "";
        StringBuilder out = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (i > start) out.append('\n');
            out.append(kept.get(i));
        }
        if (out.length() > MAX_NOTES_LENGTH) {
            int cut = out.lastIndexOf("\n", MAX_NOTES_LENGTH);
            out.setLength(cut > MAX_NOTES_LENGTH / 2 ? cut : MAX_NOTES_LENGTH);
            out.append("\n…");
        }
        return out.toString();
    }

    static List<NoteBlock> parseNotes(String notes) {
        if (notes == null || notes.isEmpty()) return List.of();
        String[] lines = notes.split("\n", -1);
        List<NoteBlock> blocks = new ArrayList<>();
        StringBuilder paragraph = new StringBuilder();
        boolean inCodeFence = false;
        int firstNestedIndent = -1;

        for (int i = 0; i < lines.length; i++) {
            String rawLine = lines[i];
            String trimmed = rawLine.trim();
            if (trimmed.startsWith("```")) {
                flushParagraph(paragraph, blocks);
                inCodeFence = !inCodeFence;
                firstNestedIndent = -1;
                continue;
            }
            if (inCodeFence) {
                if (!trimmed.isEmpty()) {
                    blocks.add(new NoteBlock(NoteBlockType.PARAGRAPH, 1, null,
                            List.of(new InlineSpan(InlineStyle.CODE, trimmed))));
                }
                continue;
            }
            if (trimmed.isEmpty()) {
                flushParagraph(paragraph, blocks);
                continue;
            }
            if (HORIZONTAL_RULE.matcher(trimmed).matches()) {
                flushParagraph(paragraph, blocks);
                firstNestedIndent = -1;
                if (!blocks.isEmpty() && blocks.get(blocks.size() - 1).type() != NoteBlockType.DIVIDER) {
                    blocks.add(new NoteBlock(NoteBlockType.DIVIDER, 0, null, List.of()));
                }
                continue;
            }
            Matcher heading = ANY_HEADING.matcher(trimmed);
            if (heading.matches()) {
                flushParagraph(paragraph, blocks);
                firstNestedIndent = -1;
                int level = heading.group(1).length();
                blocks.add(new NoteBlock(NoteBlockType.HEADING, level, null,
                        parseInline(heading.group(2).trim())));
                continue;
            }
            Matcher quote = BLOCKQUOTE.matcher(trimmed);
            if (quote.matches()) {
                flushParagraph(paragraph, blocks);
                firstNestedIndent = -1;
                String quoteText = quote.group(1).trim();
                if (quoteText.isEmpty()) continue;
                Matcher alert = GITHUB_ALERT.matcher(quoteText);
                if (alert.matches()) {
                    String label = alertLabel(alert.group(1));
                    List<InlineSpan> spans = new ArrayList<>();
                    spans.add(new InlineSpan(InlineStyle.BOLD, label));
                    if (i + 1 < lines.length) {
                        Matcher nextQuote = BLOCKQUOTE.matcher(lines[i + 1].trim());
                        if (nextQuote.matches()) {
                            String nextBody = nextQuote.group(1).trim();
                            if (!nextBody.isEmpty() && !GITHUB_ALERT.matcher(nextBody).matches()
                                    && !LIST_ITEM.matcher(nextBody).matches()) {
                                spans.add(new InlineSpan(InlineStyle.PLAIN, "："));
                                spans.addAll(parseInline(nextBody));
                                i++;
                            }
                        }
                    }
                    blocks.add(new NoteBlock(NoteBlockType.QUOTE, 0, null, mergeAdjacentSpans(spans)));
                } else {
                    if (quoteText.startsWith("- ") || quoteText.startsWith("* ")) {
                        quoteText = "• " + quoteText.substring(2).trim();
                    }
                    blocks.add(new NoteBlock(NoteBlockType.QUOTE, 0, null, parseInline(quoteText)));
                }
                continue;
            }
            Matcher listItem = LIST_ITEM.matcher(rawLine);
            if (listItem.matches()) {
                flushParagraph(paragraph, blocks);
                int indent = countIndentSpaces(listItem.group(1));
                int level;
                if (indent == 0) {
                    level = 0;
                    firstNestedIndent = -1;
                } else {
                    if (firstNestedIndent < 0 || indent <= firstNestedIndent) {
                        firstNestedIndent = indent;
                        level = 1;
                    } else {
                        level = 2;
                    }
                }
                String ordered = listItem.group(3);
                String marker = ordered != null ? ordered + "." : null;
                blocks.add(new NoteBlock(NoteBlockType.BULLET, level, marker,
                        parseInline(listItem.group(4).trim())));
                continue;
            }
            firstNestedIndent = -1;
            if (paragraph.length() > 0) paragraph.append('\n');
            paragraph.append(trimmed);
        }
        flushParagraph(paragraph, blocks);
        while (!blocks.isEmpty() && blocks.get(blocks.size() - 1).type() == NoteBlockType.DIVIDER) {
            blocks.remove(blocks.size() - 1);
        }
        return List.copyOf(blocks);
    }

    private static void flushParagraph(StringBuilder paragraph, List<NoteBlock> blocks) {
        if (paragraph.length() == 0) return;
        blocks.add(new NoteBlock(NoteBlockType.PARAGRAPH, 0, null, parseInline(paragraph.toString())));
        paragraph.setLength(0);
    }

    private static int countIndentSpaces(String indent) {
        int spaces = 0;
        for (int i = 0; i < indent.length(); i++) {
            spaces += indent.charAt(i) == '\t' ? 2 : 1;
        }
        return spaces;
    }

    private static String alertLabel(String kind) {
        return switch (kind) {
            case "IMPORTANT" -> "重要提示";
            case "NOTE" -> "说明";
            case "TIP" -> "提示";
            case "WARNING" -> "注意";
            case "CAUTION" -> "警告";
            default -> kind;
        };
    }

    static List<InlineSpan> parseInline(String text) {
        if (text == null || text.isEmpty()) return List.of();
        List<InlineSpan> spans = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        int n = text.length();
        int i = 0;
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '\\' && i + 1 < n && isMarkdownEscapable(text.charAt(i + 1))) {
                plain.append(text.charAt(i + 1));
                i += 2;
                continue;
            }
            if (ch == '`') {
                int end = text.indexOf('`', i + 1);
                if (end > i + 1) {
                    flushPlain(plain, spans);
                    spans.add(new InlineSpan(InlineStyle.CODE, text.substring(i + 1, end)));
                    i = end + 1;
                    continue;
                }
            }
            if (ch == '!' && i + 1 < n && text.charAt(i + 1) == '[') {
                int[] linkBounds = findMarkdownLink(text, i + 1);
                if (linkBounds != null) {
                    String alt = text.substring(i + 2, linkBounds[0]);
                    if (!alt.isEmpty()) {
                        flushPlain(plain, spans);
                        spans.addAll(parseInline(alt));
                    }
                    i = linkBounds[1] + 1;
                    continue;
                }
            }
            if (ch == '[') {
                int[] linkBounds = findMarkdownLink(text, i);
                if (linkBounds != null) {
                    String label = text.substring(i + 1, linkBounds[0]);
                    if (!label.isEmpty()) {
                        flushPlain(plain, spans);
                        spans.addAll(parseInline(label));
                    }
                    i = linkBounds[1] + 1;
                    continue;
                }
            }
            if (ch == '*' && i + 1 < n && text.charAt(i + 1) == '*') {
                int end = findClosingDoubleDelimiter(text, i + 2, '*');
                if (end > i + 2) {
                    flushPlain(plain, spans);
                    appendBoldSpans(text.substring(i + 2, end), spans);
                    i = end + 2;
                    continue;
                }
            }
            if (ch == '_' && i + 1 < n && text.charAt(i + 1) == '_'
                    && (i == 0 || !isWordChar(text.charAt(i - 1)))) {
                int end = findClosingDoubleDelimiter(text, i + 2, '_');
                if (end > i + 2 && (end + 2 >= n || !isWordChar(text.charAt(end + 2)))) {
                    flushPlain(plain, spans);
                    appendBoldSpans(text.substring(i + 2, end), spans);
                    i = end + 2;
                    continue;
                }
            }
            if (ch == '~' && i + 1 < n && text.charAt(i + 1) == '~') {
                int end = findClosingDoubleDelimiter(text, i + 2, '~');
                if (end > i + 2) {
                    flushPlain(plain, spans);
                    spans.addAll(parseInline(text.substring(i + 2, end)));
                    i = end + 2;
                    continue;
                }
            }
            plain.append(ch);
            i++;
        }
        flushPlain(plain, spans);
        return mergeAdjacentSpans(spans);
    }

    private static void appendBoldSpans(String inner, List<InlineSpan> out) {
        for (InlineSpan span : parseInline(inner)) {
            if (span.style() == InlineStyle.PLAIN) {
                out.add(new InlineSpan(InlineStyle.BOLD, span.text()));
            } else {
                out.add(span);
            }
        }
    }

    private static void flushPlain(StringBuilder plain, List<InlineSpan> spans) {
        if (plain.length() == 0) return;
        spans.add(new InlineSpan(InlineStyle.PLAIN, plain.toString()));
        plain.setLength(0);
    }

    private static List<InlineSpan> mergeAdjacentSpans(List<InlineSpan> raw) {
        if (raw.size() <= 1) return List.copyOf(raw);
        List<InlineSpan> merged = new ArrayList<>(raw.size());
        for (InlineSpan span : raw) {
            if (span.text().isEmpty()) continue;
            if (!merged.isEmpty()) {
                InlineSpan last = merged.get(merged.size() - 1);
                if (last.style() == span.style() && span.style() != InlineStyle.CODE) {
                    merged.set(merged.size() - 1, new InlineSpan(last.style(), last.text() + span.text()));
                    continue;
                }
            }
            merged.add(span);
        }
        return List.copyOf(merged);
    }

    private static int findClosingDoubleDelimiter(String text, int from, char delim) {
        int n = text.length();
        boolean inCode = false;
        for (int i = from; i + 1 < n; i++) {
            char ch = text.charAt(i);
            if (ch == '\\') {
                i++;
                continue;
            }
            if (ch == '`') {
                inCode = !inCode;
                continue;
            }
            if (!inCode && ch == delim && text.charAt(i + 1) == delim) {
                return i;
            }
        }
        return -1;
    }

    private static int[] findMarkdownLink(String text, int openBracket) {
        int n = text.length();
        int closeBracket = -1;
        int depth = 0;
        for (int i = openBracket; i < n; i++) {
            char ch = text.charAt(i);
            if (ch == '\\') {
                i++;
                continue;
            }
            if (ch == '[') {
                depth++;
            } else if (ch == ']') {
                depth--;
                if (depth == 0) {
                    closeBracket = i;
                    break;
                }
            }
        }
        if (closeBracket < 0 || closeBracket + 1 >= n || text.charAt(closeBracket + 1) != '(') {
            return null;
        }
        int parenDepth = 0;
        for (int i = closeBracket + 1; i < n; i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || Character.isWhitespace(ch)) {
                return null;
            }
            if (ch == '(') {
                parenDepth++;
            } else if (ch == ')') {
                parenDepth--;
                if (parenDepth == 0) {
                    return i > closeBracket + 2 ? new int[]{closeBracket, i} : null;
                }
            }
        }
        return null;
    }

    private static boolean isMarkdownEscapable(char ch) {
        return ch == '\\' || ch == '`' || ch == '*' || ch == '_'
                || ch == '[' || ch == ']' || ch == '~';
    }

    private static boolean isWordChar(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9');
    }

    static boolean isNewerOnThisChannel(String tag, String installedVersion) {
        if (tag == null || installedVersion == null) return false;
        Matcher latest = VERSION.matcher(tag);
        Matcher installed = VERSION.matcher(installedVersion);
        if (!latest.matches() || !installed.matches()) return false;
        for (int part = 1; part <= latest.groupCount(); part++) {
            int delta = Integer.compare(versionPart(latest, part), versionPart(installed, part));
            if (delta != 0) return delta > 0;
        }
        return false;
    }

    private static int versionPart(Matcher version, int part) {
        String value = version.group(part);
        return value == null ? 0 : Integer.parseInt(value);
    }

    enum DownloadState { QUEUED, IN_PROGRESS, ALREADY_DOWNLOADED }

    static synchronized DownloadState download(Context context, ReleaseUpdate update) throws IOException {
        DownloadManager manager = context.getSystemService(DownloadManager.class);
        if (manager == null) throw new IOException("Download manager unavailable");
        DownloadManager.Query query = new DownloadManager.Query().setFilterByStatus(
                DownloadManager.STATUS_PENDING | DownloadManager.STATUS_PAUSED
                        | DownloadManager.STATUS_RUNNING | DownloadManager.STATUS_SUCCESSFUL);
        try (Cursor downloads = manager.query(query)) {
            while (downloads != null && downloads.moveToNext()) {
                if (!update.downloadUrl.equals(downloads.getString(downloads.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_URI)))) continue;
                int status = downloads.getInt(downloads.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                if (status != DownloadManager.STATUS_SUCCESSFUL) return DownloadState.IN_PROGRESS;
                long id = downloads.getLong(downloads.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                try (ParcelFileDescriptor file = manager.openDownloadedFile(id)) {
                    if (file != null) return DownloadState.ALREADY_DOWNLOADED;
                } catch (FileNotFoundException ignored) {
                }
            }
        }
        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(update.downloadUrl))
                .setTitle(update.apkName)
                .setMimeType("application/vnd.android.package-archive")
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, update.apkName)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        if (manager.enqueue(request) < 0) throw new IOException("Could not enqueue APK");
        return DownloadState.QUEUED;
    }
}
